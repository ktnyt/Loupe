package jp.nano.rawgallery.camera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StagedTransferMetadataAdmissionTest {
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
