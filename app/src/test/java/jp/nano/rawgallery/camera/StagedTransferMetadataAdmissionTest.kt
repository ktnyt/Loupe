package jp.nano.rawgallery.camera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

class StagedTransferMetadataAdmissionTest {
    @Test
    fun ownedSdRecoveryDrainsMetadataAndExcludesOtherWork() {
        val worker = Executors.newSingleThreadExecutor()
        val draining = CountDownLatch(1)
        val verifying = CountDownLatch(1)
        val verifiedExclusion = CountDownLatch(1)
        try {
            requireNotNull(CameraImportGate.tryBeginMetadataRead()).use { previousRead ->
                requireNotNull(CameraImportGate.tryAdmit()).use { owner ->
                    val completion =
                        worker.submit {
                            CameraImportGate.lock.withLock {
                                val held =
                                    CameraImportGate.tryReserveOwnedSdRecovery(owner) {
                                        assertNull(CameraImportGate.tryBeginMetadataRead())
                                        draining.countDown()
                                        false
                                    }
                                requireNotNull(held).use {
                                    assertTrue(it.isOpen())
                                    assertNull(it.handoffToWorker())
                                    requireNotNull(CameraImportGate.tryBeginMetadataRead()).use {
                                        verifying.countDown()
                                        assertTrue(verifiedExclusion.await(5, TimeUnit.SECONDS))
                                    }
                                }
                            }
                        }
                    assertTrue(draining.await(5, TimeUnit.SECONDS))
                    assertNull(CameraImportGate.tryAdmit())
                    assertNull(CameraImportGate.tryBeginMetadataRead())
                    previousRead.close()
                    assertTrue(verifying.await(5, TimeUnit.SECONDS))
                    assertNull(CameraImportGate.tryAdmit())
                    assertNull(CameraImportGate.tryBeginMetadataRead())
                    verifiedExclusion.countDown()
                    completion.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            verifiedExclusion.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun ownedSdRecoveryTimeoutAndCancellationReleaseReservation() {
        requireNotNull(CameraImportGate.tryBeginMetadataRead()).use {
            requireNotNull(CameraImportGate.tryAdmit()).use { owner ->
                CameraImportGate.lock.withLock {
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(owner) { false })
                    requireNotNull(CameraImportGate.tryAdmit()).close()
                    var polls = 0
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(owner) { ++polls == 2 })
                    assertEquals(2, polls)
                    requireNotNull(CameraImportGate.tryAdmit()).close()
                    try {
                        assertNull(
                            CameraImportGate.tryReserveOwnedSdRecovery(owner) {
                                Thread.currentThread().interrupt()
                                false
                            },
                        )
                        assertTrue(Thread.currentThread().isInterrupted)
                    } finally {
                        Thread.interrupted()
                    }
                    requireNotNull(CameraImportGate.tryAdmit()).close()
                }
            }
        }
        requireNotNull(CameraImportGate.tryReservePreparation()).close()
    }

    @Test
    fun ownedSdRecoveryReleasesReservationIfOwnerClosesDuringDrain() {
        requireNotNull(CameraImportGate.tryBeginMetadataRead()).use {
            requireNotNull(CameraImportGate.tryAdmit()).use { owner ->
                CameraImportGate.lock.withLock {
                    assertNull(
                        CameraImportGate.tryReserveOwnedSdRecovery(owner) {
                            owner.close()
                            false
                        },
                    )
                    requireNotNull(CameraImportGate.tryAdmit()).close()
                }
            }
        }
        requireNotNull(CameraImportGate.tryReservePreparation()).close()
    }

    @Test
    fun ownedSdRecoveryRequiresSoleActiveParentHoldingLock() {
        requireNotNull(CameraImportGate.tryAdmit()).use { owner ->
            assertNull(CameraImportGate.tryReserveOwnedSdRecovery(owner) { false })
            CameraImportGate.lock.withLock {
                owner.retain().use { retained ->
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(retained) { false })
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(owner) { false })
                    owner.close()
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(retained) { false })
                    assertNull(CameraImportGate.tryReserveOwnedSdRecovery(owner) { false })
                }
            }
        }
        requireNotNull(CameraImportGate.tryReservePreparation()).close()
    }

    @Test
    fun retainedAttemptCanReadWithParentLockWhilePassiveWorkerCannot() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            requireNotNull(CameraImportGate.tryAdmit()).use { admission ->
                CameraImportGate.lock.lock()
                try {
                    admission.retain().use { retained ->
                        worker
                            .submit {
                                assertNull(CameraImportGate.tryBeginMetadataRead())
                                retained.runRetainedIo {
                                    requireNotNull(CameraImportGate.tryBeginMetadataRead()).use {
                                        assertNull(CameraImportGate.tryReserveBackgroundPreparation())
                                    }
                                }
                                assertNull(CameraImportGate.tryBeginMetadataRead())
                            }.get(5, TimeUnit.SECONDS)
                    }
                } finally {
                    CameraImportGate.lock.unlock()
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun passiveReadBlockedByForegroundDoesNotSubscribeToBackgroundIdle() {
        var callbacks = 0
        requireNotNull(CameraImportGate.tryReservePreparation()).use {
            assertNull(CameraImportGate.tryBeginPassiveMetadataRead({ false }) { callbacks++ })
        }
        requireNotNull(CameraImportGate.tryAcquireBackgroundTransfer()).close()
        assertEquals(0, callbacks)
    }
}
