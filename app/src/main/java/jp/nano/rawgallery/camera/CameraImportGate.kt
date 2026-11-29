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
    fun tryReservePreparation(): Reservation? =
        synchronized(monitor) {
            if (preparation != null || transfers.isNotEmpty()) return@synchronized null
            if (staged == null && backgroundPreparation == null && lock.isLocked) return@synchronized null
            Reservation().also {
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
    fun tryBeginMetadataRead(): MetadataRead? =
        synchronized(monitor) {
            if (backgroundPreparation != null ||
                (!lock.isHeldByCurrentThread && (preparation != null || staged != null || lock.isLocked))
            ) {
                return@synchronized null
            }
            metadataReads++
            MetadataRead()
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
    fun hasAcceptedTransfer(): Boolean = synchronized(monitor) { transfers.isNotEmpty() || preparation != null }

    class BackgroundTransfer internal constructor() : AutoCloseable {
        @Volatile internal var yieldRequested = false

        fun shouldYield(): Boolean = yieldRequested

        override fun close() {
            synchronized(monitor) {
                if (staged !== this) return
                lock.unlock()
                staged = null
                monitor.notifyAll()
            }
        }
    }

    @JvmStatic
    fun isForegroundIoLocked(): Boolean = synchronized(monitor) { lock.isLocked && staged == null && backgroundPreparation == null }

    @JvmStatic
    fun isPreparationReserved(): Boolean = synchronized(monitor) { preparation != null }

    class Admission internal constructor() : AutoCloseable {
        fun isOpen(): Boolean = synchronized(monitor) { transfers.containsKey(this) }

        fun handoff(): Admission? =
            synchronized(monitor) {
                if (transfers.remove(this) == null) return@synchronized null
                Admission().also { transfers[it] = Unit }
            }

        /** Keep admission while a nested I/O worker can outlive the task that started it. */
        internal fun retain(): Admission =
            synchronized(monitor) {
                check(transfers.containsKey(this))
                Admission().also { transfers[it] = Unit }
            }

        override fun close() {
            synchronized(monitor) { transfers.remove(this) }
        }
    }

    class Reservation internal constructor(
        internal val background: Boolean = false,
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
            synchronized(monitor) {
                if (preparation === this) preparation = null
                if (backgroundPreparation === this) backgroundPreparation = null
                monitor.notifyAll()
            }
        }
    }
}
