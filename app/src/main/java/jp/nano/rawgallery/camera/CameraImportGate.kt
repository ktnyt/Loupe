package jp.nano.rawgallery.camera

import java.util.WeakHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.function.BooleanSupplier

/** Tracks accepted operations separately from the thread-owned lock that serializes their I/O. */
object CameraImportGate {
    @JvmField
    val lock = ReentrantLock()

    private val monitor = Object()

    // The submitting Intent or executor owns each admission. If Android drops a pending start,
    // the process does not retain that start or its admission indefinitely.
    private val transfers = WeakHashMap<Admission, Unit>()
    private var preparation: Reservation? = null
    private var backgroundPreparation: Reservation? = null
    private var staged: BackgroundTransfer? = null
    private var metadataReads = 0
    private val backgroundIdleCallbacks = mutableSetOf<Runnable>()
    private val retainedIo = ThreadLocal<Admission>()

    @JvmStatic
    fun tryAdmit(): Admission? =
        synchronized(monitor) {
            if (preparation != null) return@synchronized null
            Admission().also {
                transfers[it] = Unit
                backgroundPreparation?.yieldRequested = true
                staged?.yieldRequested = true
            }
        }

    @JvmStatic
    fun tryReservePreparation(): Reservation? = tryReservePreparation(true)

    @JvmStatic
    fun tryReservePreparation(interruptBackground: Boolean): Reservation? =
        synchronized(monitor) {
            if (!interruptBackground && (staged != null || backgroundPreparation != null)) return@synchronized null
            if (preparation != null || transfers.isNotEmpty()) return@synchronized null
            if (staged == null && backgroundPreparation == null && lock.isLocked) return@synchronized null
            Reservation(interruptedStagedReader = backgroundPreparation != null).also {
                preparation = it
                backgroundPreparation?.yieldRequested = true
                staged?.yieldRequested = true
            }
        }

    @JvmStatic
    fun tryReserveBackgroundPreparation(): Reservation? =
        synchronized(monitor) {
            if (preparation != null || backgroundPreparation != null || staged != null ||
                transfers.isNotEmpty() || metadataReads != 0 || lock.isLocked
            ) {
                return@synchronized null
            }
            Reservation(background = true).also { backgroundPreparation = it }
        }

    /** Caller owns the lock until it closes the lease on the same worker thread. */
    @JvmStatic
    fun tryAcquireBackgroundTransfer(): BackgroundTransfer? =
        synchronized(monitor) {
            if (preparation != null || backgroundPreparation != null || staged != null ||
                transfers.isNotEmpty() || metadataReads != 0 || !lock.tryLock()
            ) {
                return@synchronized null
            }
            BackgroundTransfer().also { staged = it }
        }

    /** Accepted foreground work yields only to a staged worker that is closing its I/O. */
    @JvmStatic
    fun tryLockAfterBackground(stopped: BooleanSupplier): Boolean =
        synchronized(monitor) {
            try {
                while (staged != null || backgroundPreparation != null || metadataReads != 0) {
                    if (stopped.asBoolean) return@synchronized false
                    monitor.wait(100)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@synchronized false
            }
            !stopped.asBoolean && lock.tryLock()
        }

    /**
     * Count real provider work even when the bounded caller has already stopped waiting.
     * Acquired before scheduling the child so there is no gap as an admitted parent yields.
     */
    @JvmStatic
    fun tryBeginMetadataRead(): MetadataRead? = tryBeginMetadataRead(null, null)

    /** A passive reader subscribes only when staged I/O is actually blocking its admission. */
    @JvmStatic
    fun tryBeginPassiveMetadataRead(
        stopped: BooleanSupplier,
        whenBackgroundIdle: Runnable,
    ): MetadataRead? = tryBeginMetadataRead(stopped, whenBackgroundIdle)

    private fun tryBeginMetadataRead(
        stopped: BooleanSupplier?,
        whenBackgroundIdle: Runnable?,
    ): MetadataRead? =
        synchronized(monitor) {
            if (stopped?.asBoolean == true) return@synchronized null
            val child = retainedIo.get()
            val admitted = lock.isHeldByCurrentThread || (child != null && transfers.containsKey(child))
            val backgroundBusy = backgroundPreparation != null || staged != null
            if (backgroundPreparation != null ||
                (!admitted && (preparation != null || backgroundBusy || transfers.isNotEmpty() || lock.isLocked))
            ) {
                if (backgroundBusy && whenBackgroundIdle != null) backgroundIdleCallbacks.add(whenBackgroundIdle)
                return@synchronized null
            }
            metadataReads++
            MetadataRead()
        }

    @JvmStatic
    fun removeBackgroundIdleListener(listener: Runnable) {
        synchronized(monitor) { backgroundIdleCallbacks.remove(listener) }
    }

    private fun takeBackgroundIdleCallbacks(): List<Runnable> {
        if (staged != null || backgroundPreparation != null) return emptyList()
        return backgroundIdleCallbacks.toList().also { backgroundIdleCallbacks.clear() }
    }

    class MetadataRead internal constructor() : AutoCloseable {
        private var open = true

        override fun close() {
            synchronized(monitor) {
                if (!open) return
                open = false
                metadataReads--
                monitor.notifyAll()
            }
        }
    }

    @JvmStatic
    fun busyForDisplayRecovery(): Boolean =
        synchronized(monitor) {
            preparation != null || transfers.isNotEmpty() || staged != null ||
                backgroundPreparation != null || lock.isLocked
        }

    @JvmStatic
    fun hasAcceptedTransfer(): Boolean = synchronized(monitor) { transfers.isNotEmpty() || preparation != null }

    class BackgroundTransfer internal constructor() : AutoCloseable {
        @Volatile internal var yieldRequested = false

        fun shouldYield(): Boolean = yieldRequested

        override fun close() {
            val listeners =
                synchronized(monitor) {
                    if (staged !== this) return
                    lock.unlock()
                    staged = null
                    monitor.notifyAll()
                    takeBackgroundIdleCallbacks()
                }
            listeners.forEach(Runnable::run)
        }
    }

    @JvmStatic
    fun isForegroundIoLocked(): Boolean = synchronized(monitor) { lock.isLocked && staged == null && backgroundPreparation == null }

    @JvmStatic
    fun isPreparationReserved(): Boolean = synchronized(monitor) { preparation != null }

    class Admission internal constructor(
        private val childIo: Boolean = false,
    ) : AutoCloseable {
        fun isOpen(): Boolean = synchronized(monitor) { transfers.containsKey(this) }

        fun handoff(): Admission? =
            synchronized(monitor) {
                if (transfers.remove(this) == null) return@synchronized null
                Admission().also { transfers[it] = Unit }
            }

        /** Keep admission while a nested I/O worker can outlive the task that started it. */
        internal fun retain(): Admission =
            synchronized(monitor) {
                check(transfers.containsKey(this) && lock.isHeldByCurrentThread)
                Admission(childIo = true).also { transfers[it] = Unit }
            }

        /** Install the parent's real I/O admission only on its watchdog-managed child worker. */
        internal fun runRetainedIo(operation: () -> Unit) {
            synchronized(monitor) {
                check(childIo && transfers.containsKey(this))
            }
            check(retainedIo.get() == null)
            retainedIo.set(this)
            try {
                operation()
            } finally {
                retainedIo.remove()
            }
        }

        override fun close() {
            synchronized(monitor) { transfers.remove(this) }
        }
    }

    class Reservation internal constructor(
        internal val background: Boolean = false,
        val interruptedStagedReader: Boolean = false,
    ) : AutoCloseable {
        @Volatile internal var yieldRequested = false

        fun shouldYield(): Boolean = yieldRequested

        fun isOpen(): Boolean =
            synchronized(monitor) {
                if (background) backgroundPreparation === this else preparation === this
            }

        /** The former UI owner can no longer close the reservation after a successful handoff. */
        fun handoffToWorker(): Reservation? =
            synchronized(monitor) {
                if (preparation !== this || background) return@synchronized null
                Reservation().also { preparation = it }
            }

        override fun close() {
            val listeners =
                synchronized(monitor) {
                    if (preparation === this) preparation = null
                    if (backgroundPreparation === this) backgroundPreparation = null
                    monitor.notifyAll()
                    takeBackgroundIdleCallbacks()
                }
            listeners.forEach(Runnable::run)
        }
    }
}
