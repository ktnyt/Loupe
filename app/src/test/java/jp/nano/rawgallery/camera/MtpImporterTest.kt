package jp.nano.rawgallery.camera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.function.BooleanSupplier

class MtpImporterTest {
    @Test
    fun `repaired offset matches only the full repaired copy`(
        @TempDir directory: File,
    ) {
        val transfer = File(directory, "photo.orf")
        transfer.writeBytes(syntheticOffsetHeader("   :  ") + ByteArray(70000))
        val saved = transfer.copyTo(File(directory, "saved.orf"))
        assertEquals(3, ExifOffsetFix.patchIfBroken(saved))

        fun matches() = MtpImporter.matchesExistingCopy(transfer, transfer.length(), BooleanSupplier { false }) { saved.inputStream() }
        assertFalse(matches())
        assertEquals(3, ExifOffsetFix.patchIfBroken(transfer))
        assertTrue(matches())
        saved.writeBytes(saved.readBytes().apply { this[lastIndex] = 1 })
        assertFalse(matches())
    }

    @Test
    fun `existing copy must match beyond the old header boundary`(
        @TempDir directory: File,
    ) {
        val bytes = ByteArray(70_000) { it.toByte() }
        val source = File(directory, "transfer.jpg").apply { writeBytes(bytes) }

        fun matches(saved: ByteArray): Boolean =
            MtpImporter.matchesExistingCopy(source, bytes.size.toLong(), BooleanSupplier { false }) {
                saved.inputStream()
            }

        assertTrue(matches(bytes))
        assertFalse(matches(bytes.copyOf().apply { this[lastIndex] = 32 }))
        assertFalse(matches(bytes.copyOf(bytes.size - 1)))
        assertFalse(matches(bytes + 0.toByte()))
        assertFalse(MtpImporter.matchesExistingCopy(source, bytes.size.toLong(), BooleanSupplier { false }) { null })
        assertFalse(
            MtpImporter.matchesExistingCopy(source, bytes.size.toLong(), BooleanSupplier { false }) {
                throw IOException("saved original unavailable")
            },
        )
        assertFalse(MtpImporter.matchesExistingCopy(source, bytes.size.toLong(), BooleanSupplier { true }) { bytes.inputStream() })
    }

    @Test
    fun `failed supplemental lookup differs from empty success`() {
        val formats = intArrayOf(0x3000, 0x3811)
        val scan =
            MtpImporter.scanHandles(formats) {
                when (it) {
                    0 -> intArrayOf(1)
                    0x3000 -> intArrayOf(1, 2)
                    else -> null
                }
            }
        checkNotNull(scan)
        assertEquals(setOf(1, 2), scan.handles)
        assertEquals(setOf(1), scan.primaryHandles)
        assertTrue(scan.missingSupplemental)
        assertFalse(checkNotNull(MtpImporter.scanHandles(formats) { intArrayOf() }).missingSupplemental)
        assertNull(MtpImporter.scanHandles(formats) { null })
    }

    @Test
    fun `absent RAW and failed deletion lookups stay unconfirmed`() {
        val acknowledged =
            listOf(
                MtpImporter.DeletedObject(1, 10, requiresSupplemental = false),
                MtpImporter.DeletedObject(2, 10, requiresSupplemental = true),
                MtpImporter.DeletedObject(3, 10, requiresSupplemental = true),
                MtpImporter.DeletedObject(4, 20, requiresSupplemental = false),
                MtpImporter.DeletedObject(5, 30, requiresSupplemental = false),
            )
        val queriedStorages = mutableListOf<Int>()
        val result =
            MtpImporter.confirmDeletion(acknowledged) { storage ->
                queriedStorages += storage
                when (storage) {
                    10 -> intArrayOf(3, 3)
                    20 -> null
                    else -> throw IOException("re-enumeration failed")
                }
            }
        assertEquals(listOf(10, 20, 30), queriedStorages)
        assertEquals(MtpImporter.DeletionConfirmation(deleted = 1, remained = 1, unconfirmed = 3), result)
    }
}
