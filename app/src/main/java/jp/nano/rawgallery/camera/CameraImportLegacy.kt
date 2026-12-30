package jp.nano.rawgallery.camera

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.util.function.BooleanSupplier

/** Read-only adoption of existing CameraSync files. Never treats a name or a prefix as content proof. */
object CameraImportLegacy {
    data class Evidence(
        val uri: String,
        val sha256: String,
        val bytes: Long,
    )

    data class Metadata(
        val model: String,
        val captureSeconds: Long,
    )

    @JvmStatic fun metadata(
        file: File,
        fallbackSeconds: Long,
    ): Metadata =
        try {
            val exif = ExifInterface(file)
            val captured =
                exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let {
                    java.time.LocalDateTime
                        .parse(
                            it,
                            java.time.format.DateTimeFormatter
                                .ofPattern("yyyy:MM:dd HH:mm:ss", java.util.Locale.ROOT),
                        ).atZone(java.time.ZoneId.systemDefault())
                        .toEpochSecond()
                } ?: fallbackSeconds
            Metadata(exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty(), if (captured > 0) captured else fallbackSeconds)
        } catch (_: Exception) {
            Metadata("", fallbackSeconds)
        }

    @JvmStatic fun existing(
        context: Context,
        source: CameraImportFile,
        raw: File,
        cancelled: BooleanSupplier,
    ): Evidence? = existing(context, source, raw, cancelled, java.util.function.LongConsumer { })

    @JvmStatic fun existing(
        context: Context,
        source: CameraImportFile,
        raw: File,
        cancelled: BooleanSupplier,
        readCounter: java.util.function.LongConsumer,
    ): Evidence? = existing(context, source, raw, null, cancelled, readCounter)

    @JvmStatic fun existing(
        context: Context,
        source: CameraImportFile,
        raw: File,
        verifiedSha: String?,
        cancelled: BooleanSupplier,
        readCounter: java.util.function.LongConsumer,
    ): Evidence? {
        val resolver = context.contentResolver
        var unreadable = false
        val rawSha by lazy { verifiedSha ?: CameraImportCopy.sha256(raw, cancelled) }
        val repairable by lazy { !MediaTypes.isOri(source.name) && ExifOffsetFix.mayNeedComparison(raw) }
        for (oriRows in listOf(false, true)) {
            val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val baseSelection =
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.SIZE}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0"
            val baseArgs = arrayOf("Pictures/CameraSync/%", source.bytes.toString())
            val selection =
                if (oriRows) "$baseSelection AND $ORI_SAVED_SELECTION" else baseSelection
            val queryArgs = if (oriRows) baseArgs + oriSavedArgs(context) else baseArgs
            resolver
                .query(
                    if (oriRows) MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL) else images,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.VOLUME_NAME),
                    selection,
                    queryArgs,
                    null,
                )?.use { cursor ->
                    if (cursor.count > 2048) throw IOException("Too many unverified existing candidates")
                    while (cursor.moveToNext()) {
                        CameraImportStorage.checkCancellation(cancelled)
                        val volume = cursor.getString(2) ?: continue
                        val id = cursor.getLong(0)
                        val uri =
                            if (oriRows) {
                                OriMediaStore.uri(volume, id)
                            } else {
                                ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(volume), id)
                            }
                        // Only a source with repairable tags needs a random-access comparison.
                        val candidate =
                            if (!oriRows && repairable) File.createTempFile("camera-existing-", ".part", context.cacheDir) else null
                        try {
                            val wanted = cursor.getLong(1)
                            val stored =
                                try {
                                    resolver.openInputStream(if (oriRows) MediaStore.setRequireOriginal(uri) else uri)?.use { input ->
                                        candidate?.outputStream().use { out ->
                                            CameraImportCopy.hashStream(input, wanted, out, cancelled, readCounter)
                                        }
                                    } ?: throw IOException("Existing photo unavailable")
                                } catch (e: IOException) {
                                    CameraImportStorage.checkCancellation(cancelled)
                                    unreadable = true
                                    continue
                                }
                            if (rawSha == stored) return Evidence(uri.toString(), stored, wanted)
                            if (candidate == null) continue
                            if (CameraImportCopy.sha256(candidate, cancelled) != stored) throw IOException("Existing copy changed")
                            val comparison = File.createTempFile("camera-compare-", ".part", context.cacheDir)
                            try {
                                raw.inputStream().use { input ->
                                    comparison.outputStream().use { out ->
                                        val copied = CameraImportCopy.hashStream(input, wanted, out, cancelled) { }
                                        if (copied != rawSha) throw IOException("Staged source changed")
                                    }
                                }
                                ExifOffsetFix.patchForComparison(comparison, candidate)
                                if (CameraImportCopy.sha256(comparison, cancelled) ==
                                    CameraImportCopy.sha256(candidate, cancelled)
                                ) {
                                    return Evidence(uri.toString(), stored, wanted)
                                }
                            } finally {
                                comparison.delete()
                            }
                        } finally {
                            candidate?.delete()
                        }
                    }
                } ?: throw IOException("Existing photo index unavailable")
        }
        if (unreadable) throw IOException("Existing photos could not be verified")
        return null
    }
}

internal const val ORI_SAVED_SELECTION =
    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE}=? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=?"

internal fun oriSavedArgs(context: Context): Array<String> = arrayOf("%.ori", OriMediaStore.PUBLISHED_MIME, context.packageName)
