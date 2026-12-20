package jp.nano.rawgallery.camera

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.mtp.MtpObjectInfo
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import jp.nano.rawgallery.ImportedPhotoPreviews
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

/** MTP セッションを開き、写真・RAW・動画の差分取り込みを行う (仕様書 5 章の手順 3〜6) */
object MtpImporter {
    private const val TAG = "MtpImporter"
    private const val ORI_CHUNK_BYTES = 64 * 1024
    private const val PREVIEW_READBACK_TIMEOUT_MS = 5_000L

    // A blocked provider must not hold up previews from other cameras and SD cards.
    private val previewReadback = CameraImportPreviewQueue(0, 64L * 1024 * 1024)
    private val previewDeadlines =
        ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "MtpPreviewDeadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

    /** format 0 (全件) に含まれない場合がある RAW を追加で照会する */
    private val SUPPLEMENTAL_FORMATS =
        intArrayOf(
            MtpConstants.FORMAT_UNDEFINED, // 0x3000: ORF/RW2 など RAW はここに入る機種が多い
            0x3811, // DNG
            MtpConstants.FORMAT_TIFF, // 0x380D: RAW を TIFF 扱いで見せる機種向け
        )

    data class CameraIdentity(
        val model: String,
        val serial: String,
    )

    data class Progress(
        val total: Int,
        val done: Int,
    )

    data class Result(
        val imported: Int,
        val skipped: Int,
        val failed: Int,
        val elapsedMs: Long,
        val aborted: Boolean,
        /** 走査・接続そのものが失敗したとき true。「新しい写真なし」と区別する */
        val error: Boolean = false,
        /** 取り込み後にカメラ側から消せた件数 (MTP のみ) */
        val deleted: Int = 0,
        /** RAW を含む照会を省いた縮退スキャンで走ったとき true。取りこぼしの可能性の案内に使う */
        val degraded: Boolean = false,
        /** 削除成功の応答直後の再確認でカメラ側に残っていた件数 */
        val deleteRemained: Int = 0,
        /** 過去に削除したはずのファイルが今回のスキャンで見つかった件数 (E-P7 実測: 復活する) */
        val resurrected: Int = 0,
        /** 保存先を最後まで照合できず、カメラ側に残した今回の取り込み件数 */
        val deleteUnverified: Int = 0,
        /** カメラは削除成功と応答したが、再列挙で不在を確認できなかった件数 */
        val deleteUnconfirmed: Int = 0,
    )

    /**
     * 機種名とシリアルを読む (初回接続判定用)。
     * マスストレージ機は MTP を開けないので USB 属性から作る
     */
    fun readIdentity(
        context: Context,
        usbDevice: UsbDevice,
        /** 開いた接続を呼び出し側へ渡す。期限切れの後始末 (close) 用 */
        onConnection: (android.hardware.usb.UsbDeviceConnection) -> Unit = {},
    ): CameraIdentity? {
        if (UsbMassStorage.isMassStorage(usbDevice)) {
            return MassStorageImporter.identity(usbDevice)
        }
        val mtp = open(context, usbDevice, onConnection) ?: return null
        try {
            val info = mtp.deviceInfo ?: return null
            return CameraIdentity(info.model ?: "Unknown", info.serialNumber ?: "")
        } finally {
            mtp.close()
        }
    }

    fun open(
        context: Context,
        usbDevice: UsbDevice,
        /**
         * openDevice 直後に接続を渡す。MtpDevice.open (native) が無応答のまま戻らないとき、
         * 見張り側がこの接続を閉じれば呼び出しが失敗して戻り、claim も解放される。
         * 渡さないと固まったスレッドが interface を掴んだまま残る
         */
        onConnection: (android.hardware.usb.UsbDeviceConnection) -> Unit = {},
    ): MtpDevice? {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!manager.hasPermission(usbDevice)) {
            ImportLog.w(TAG, "no USB permission")
            return null
        }
        logInterfaces(usbDevice)
        // Storage モードだとシステムの MTP ホストがデバイスを先に掴むことがある。
        // openDevice が null を返す間は少し待って数回試す
        var conn: android.hardware.usb.UsbDeviceConnection? = null
        for (attempt in 1..5) {
            conn = manager.openDevice(usbDevice)
            if (conn != null) break
            ImportLog.w(TAG, "openDevice returned null (attempt $attempt)")
            try {
                Thread.sleep(400)
            } catch (e: InterruptedException) {
                break
            }
        }
        if (conn == null) {
            ImportLog.w(TAG, "openDevice failed after retries")
            return null
        }
        onConnection(conn)
        val mtp = MtpDevice(usbDevice)
        if (!mtp.open(conn)) {
            ImportLog.w(TAG, "MtpDevice.open failed (permission ok, connection ok)")
            conn.close()
            return null
        }
        // 注意: ここで deviceInfo を読まない。見切られた試行のスレッドがここへ遅れて
        // 戻ってきたとき、無応答のカメラへ余計な照会を重ねることになる
        return mtp
    }

    /**
     * PTP/MTP class の Get Device Status (bRequest 0x67) を読んで、カメラ側の言い分を返す。
     *
     * 失敗が `deviceInfo is null` としか記録されないと、カメラが「取り込み中で忙しい」と
     * 答えているのか、そもそも応答が返っていないのかを区別できない。打つ手が変わるので
     * 分けて残す。応答は先頭 2 バイトが長さ、続く 2 バイトが応答コード。
     *
     * MTP セッションを開いている最中に呼ぶと interface を奪って壊すので、
     * セッションを閉じた後にだけ呼ぶこと
     */
    fun deviceStatus(
        context: Context,
        usbDevice: UsbDevice,
    ): String {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!manager.hasPermission(usbDevice)) return "no-permission"
        val conn = manager.openDevice(usbDevice) ?: return "openDevice-failed"
        try {
            val itf =
                (0 until usbDevice.interfaceCount)
                    .map { usbDevice.getInterface(it) }
                    .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
                    ?: return "no-still-image-interface"
            if (!conn.claimInterface(itf, true)) return "claim-failed"
            try {
                val buf = ByteArray(64)
                // bmRequestType 0xA1 = class request / interface 宛て / device→host
                val n = conn.controlTransfer(0xA1, 0x67, 0, itf.id, buf, buf.size, 2000)
                if (n < 4) return "short-response($n)"
                val code = (buf[2].toInt() and 0xFF) or ((buf[3].toInt() and 0xFF) shl 8)
                return "0x%04x(%s)".format(code, statusName(code))
            } finally {
                conn.releaseInterface(itf)
            }
        } finally {
            conn.close()
        }
    }

    /** PTP の応答コードのうち、この文脈で出そうなものだけ名前を付ける */
    private fun statusName(code: Int): String =
        when (code) {
            0x2001 -> "OK"
            0x2019 -> "DeviceBusy"
            0x201F -> "TransactionCancelled"
            0x2000 -> "Undefined"
            0x2002 -> "GeneralError"
            0x2003 -> "SessionNotOpen"
            0x201E -> "InvalidTransactionID"
            else -> "unknown"
        }

    private fun logInterfaces(d: UsbDevice) {
        // USB 記述子側の識別子も残す。MTP の GetDeviceInfo は設定アプリとのセッション
        // 競合で失敗することがあり (2026-08-22 実測)、そのときここから同じカメラだと
        // 判断できるかを確かめるための観測
        val sb =
            StringBuilder(
                "device 0x%04x:0x%04x class=%d ifaces=".format(
                    d.vendorId,
                    d.productId,
                    d.deviceClass,
                ),
            )
        for (i in 0 until d.interfaceCount) {
            val itf = d.getInterface(i)
            sb.append("[cls=${itf.interfaceClass},sub=${itf.interfaceSubclass},proto=${itf.interfaceProtocol}]")
        }
        ImportLog.i(TAG, sb.toString())
    }

    /**
     * 全ストレージを走査して未取り込みの写真・RAW・動画を保存する。
     * [kinds] に含まれない種別は走査時点で無視する。
     * [deleteAfterImport] が真なら、保存と履歴記録が済んだファイルだけをカメラ側から消す。
     * [onProgress] は対象件数確定後、1 件処理するごとに呼ぶ。
     * [isCancelled] が真を返したら中断する (ケーブル抜去など)
     */
    fun importAll(
        context: Context,
        mtp: MtpDevice,
        camera: Camera,
        db: HistoryDb,
        kinds: Set<MediaTypes.Kind>,
        deleteAfterImport: Boolean,
        onProgress: (Progress) -> Unit,
        isCancelled: () -> Boolean,
        /** スキャンのオブジェクト 1 件処理ごとに呼ぶ。停止検知の心拍 */
        onScanAlive: () -> Unit = {},
        /**
         * false なら format 指定の重ね照会を省き、全件照会だけでスキャンする縮退モード。
         * 削除を挟んだ後の E-P7 は format 指定照会 (0x3811 等) で固まることがある実測への逃げ道。
         * format 0 に RAW を含めない機種では RAW を取りこぼすが、全滅よりはよい
         */
        fullScan: Boolean = true,
        volume: String =
            jp.nano.rawgallery.PhotoStorage
                .selected(context),
    ): Result {
        val start = System.currentTimeMillis()
        val known = db.importedKeys(camera.model, camera.serial)
        val existing = MediaSaver.existingFiles(context, camera) // 整合チェックは一度だけ取る
        var imported = 0
        var skipped = 0
        var failed = 0
        var deletion = DeletionConfirmation()
        val rawRequested = MediaTypes.Kind.RAW in kinds
        var degraded = !fullScan && rawRequested
        var resurrected = 0
        var aborted = false

        // 先に全ストレージを走査して対象を確定し、進捗の分母を出す。
        data class Target(
            val handle: Int,
            val storageId: Int,
            val key: ImportedKey,
            val requiresSupplemental: Boolean,
        )
        val targets = ArrayList<Target>()
        val storageIds = mtp.storageIds ?: IntArray(0)
        ImportLog.i(TAG, "storages=${storageIds.size}")
        // 照会の失敗を「0 件」と同じ顔で返さない。区別しないと再試行に乗らないまま
        // 「新しい写真・動画はありません」と表示されて終わる (issue #1 の 4)。
        // 2026-08-22 実測: GetDeviceInfo が失敗するセッションでは GetStorageIDs も
        // 応答せず storages=0 になり、1 件も取り込めないのに完了として報告された
        if (storageIds.isEmpty()) {
            ImportLog.w(TAG, "no storages returned; treating as a failed scan, not an empty camera")
            return Result(0, 0, 0, elapsed(start), false, error = true)
        }
        for (storageId in storageIds) {
            // format 0 (全件) の列挙に RAW を含めない機種がある (E-P7 実測: ORF が返らない) ので、
            // RAW が入りがちな format code を明示して重ねて照会し、handle を統合する。
            // RAW の format code は機種ごとにばらつく (DNG は 0x3811、未定義 0x3000 扱いも多い)
            val supplementalFormats = if (fullScan) SUPPLEMENTAL_FORMATS else intArrayOf()
            if (!fullScan) ImportLog.w(TAG, "degraded scan: format 0 only")
            val scan =
                scanHandles(supplementalFormats) { format ->
                    if (isCancelled()) return Result(0, skipped, failed, elapsed(start), true)
                    onScanAlive()
                    readHandles(storageId, format) { mtp.getObjectHandles(storageId, format, 0) }
                } ?: return Result(0, skipped, failed, elapsed(start), false, error = true)
            degraded = degraded || (rawRequested && scan.missingSupplemental)
            val handles = scan.handles
            // カメラが何を見せているかの記録。取りこぼし調査はここを見る
            val kindCount = HashMap<MediaTypes.Kind, Int>()
            // スキャンの内訳。応答しなくなった件数と最も遅かった 1 件を残す
            var infoNull = 0
            var slowestInfoMs = 0L
            val scanStart = System.currentTimeMillis()
            for (handle in handles) {
                if (isCancelled()) return Result(imported, skipped, failed, elapsed(start), true)
                onScanAlive()
                val infoT0 = System.currentTimeMillis()
                val info = mtp.getObjectInfo(handle)
                val infoDt = System.currentTimeMillis() - infoT0
                if (infoDt > slowestInfoMs) slowestInfoMs = infoDt
                if (info == null) {
                    infoNull++
                    continue
                }
                if (info.format == MtpConstants.FORMAT_ASSOCIATION) continue // フォルダ
                val name = info.name ?: continue
                // 指定外の種別は履歴照合より前に外す。スキップ件数にも数えない
                val kind = MediaTypes.kindOf(name) ?: continue
                kindCount.merge(kind, 1, Int::plus)
                if (kind !in kinds) continue
                val key =
                    ImportedKey(
                        fileName = name,
                        // MTP の ObjectInfo は 32bit のため 4GB 超の動画は折り返した値になるが、
                        // 照合キーとしては毎回同じ値になるので差分判定には使える
                        fileSize = info.compressedSizeLong,
                        // dateCreated が 0 の機種では dateModified で代用 (仕様書 9 の未決事項)
                        shotAt = (if (info.dateCreated != 0L) info.dateCreated else info.dateModified) / 1000,
                    )
                val wasDeleted = historyDeletion(key, known)
                if (wasDeleted != null) {
                    skipped++
                    // 削除に成功したはずのキーと完全一致のファイルがまた見えている
                    if (wasDeleted) resurrected++
                } else {
                    targets.add(Target(handle, storageId, key, kind == MediaTypes.Kind.RAW || handle !in scan.primaryHandles))
                }
            }
            if (handles.isNotEmpty() && infoNull == handles.size) {
                return Result(0, skipped, failed, elapsed(start), false, error = true)
            }
            failed += infoNull
            ImportLog.i(TAG, "storage=$storageId media_types=$kindCount")
            ImportLog.i(
                TAG,
                "storage=$storageId scan: handles=${handles.size} infoNull=$infoNull " +
                    "slowest=${slowestInfoMs}ms elapsed=${System.currentTimeMillis() - scanStart}ms",
            )
        }

        onProgress(Progress(targets.size, 0))
        val importedHandles = ArrayList<Pair<Target, SavedTransfer>>()
        val cancelledDuringProof =
            BooleanSupplier {
                onScanAlive()
                isCancelled() || Thread.currentThread().isInterrupted
            }
        var deleteUnverified = 0
        for ((i, t) in targets.withIndex()) {
            if (isCancelled()) {
                aborted = true
                break
            }
            try {
                val saved =
                    saveOne(
                        context,
                        mtp,
                        t.handle,
                        t.key,
                        if (MediaTypes.isOri(t.key.fileName)) null else existing[t.key.fileName],
                        camera,
                        volume,
                        deleteAfterImport,
                        cancelledDuringProof,
                    )
                // 保存が完了してから履歴に記録する順序 (仕様書 5.4)
                if (recordSavedTransfer(db, camera, t.key, saved)) resurrected++
                if (saved.imported) {
                    imported++
                    if (deleteAfterImport) importedHandles.add(t to saved)
                } else {
                    skipped++
                }
            } catch (e: jp.nano.rawgallery.PhotoStorage.Unavailable) {
                // Do not proceed to camera-side deletion after a storage error.
                throw e
            } catch (e: Exception) {
                if (cancelledDuringProof.getAsBoolean()) {
                    aborted = true
                    break
                }
                ImportLog.w(TAG, "import failed", e)
                failed++
            }
            onProgress(Progress(targets.size, i + 1))
        }
        // 削除は全転送が終わってからまとめて行う。転送と DeleteObject を交互に挟むと
        // カメラ側の MTP スタックが崩れることがある (E-P7 実測: 次回接続の format 指定
        // 照会が固まる)。後段に寄せれば、削除中に固まっても取り込み自体は完了している。
        // 消すのは今回転送した分だけ。スキップ済み (過去に取り込んだ分) は触らない。
        // 中断した回 (ケーブル抜去・停止) は削除もしない
        if (deleteAfterImport && !aborted) {
            val acknowledged = LinkedHashMap<DeletedObject, Pair<Target, SavedTransfer>>()
            for ((index, transfer) in importedHandles.withIndex()) {
                val (t, destination) = transfer
                if (cancelledDuringProof.getAsBoolean()) break
                val expected = destination.fingerprint
                if (expected == null || !MediaSaver.canReadSavedFile(context, destination.uri, expected, cancelledDuringProof)) {
                    if (!cancelledDuringProof.getAsBoolean()) deleteUnverified = importedHandles.size - index
                    break
                }
                if (cancelledDuringProof.getAsBoolean()) break
                if (mtp.deleteObject(t.handle)) {
                    acknowledged[DeletedObject(t.handle, t.storageId, t.requiresSupplemental)] = transfer
                } else {
                    ImportLog.w(TAG, "deleteObject refused")
                }
            }
            // 削除直後の E-P7 では追加形式の照会が固まる。全件照会から見えない RAW は未確認にする。
            deletion =
                confirmDeletion(
                    acknowledged.keys,
                    onConfirmed = { objectId ->
                        val (target, saved) = acknowledged.getValue(objectId)
                        if (MediaTypes.isOri(target.key.fileName)) {
                            db.markOriDeleted(camera.model, camera.serial, target.key, saved.uri.toString())
                        } else {
                            db.markDeleted(camera.model, camera.serial, target.key)
                        }
                    },
                ) { storageId ->
                    if (cancelledDuringProof.getAsBoolean()) {
                        null
                    } else {
                        val found = mtp.getObjectHandles(storageId, 0, 0)
                        if (cancelledDuringProof.getAsBoolean()) null else found
                    }
                }
            ImportLog.i(TAG, "delete confirmation=$deletion")
        }
        return Result(
            imported,
            skipped,
            failed,
            elapsed(start),
            aborted,
            deleted = deletion.deleted,
            degraded = degraded,
            deleteRemained = deletion.remained,
            resurrected = resurrected,
            deleteUnverified = deleteUnverified,
            deleteUnconfirmed = deletion.unconfirmed,
        )
    }

    internal data class HandleScan(
        val handles: Set<Int>,
        val primaryHandles: Set<Int>,
        val missingSupplemental: Boolean,
    )

    internal inline fun scanHandles(
        supplementalFormats: IntArray,
        read: (Int) -> IntArray?,
    ): HandleScan? {
        val primary = read(0)?.toSet() ?: return null
        val handles = LinkedHashSet(primary)
        var missingSupplemental = false
        for (format in supplementalFormats) {
            val found = read(format)
            if (found == null) {
                missingSupplemental = true
            } else {
                found.forEach { handles.add(it) }
            }
        }
        return HandleScan(handles, primary, missingSupplemental)
    }

    private fun readHandles(
        storageId: Int,
        format: Int,
        query: () -> IntArray?,
    ): IntArray? {
        val started = System.currentTimeMillis()
        val found =
            try {
                query()
            } catch (e: Exception) {
                ImportLog.w(TAG, "getObjectHandles failed for storage=$storageId format=$format", e)
                null
            }
        val detail = "storage=$storageId format=0x%04x handles=%s (%dms)".format(format, found?.size, elapsed(started))
        if (found == null) ImportLog.w(TAG, detail) else ImportLog.i(TAG, detail)
        return found
    }

    internal data class DeletedObject(
        val handle: Int,
        val storageId: Int,
        val requiresSupplemental: Boolean,
    )

    internal data class DeletionConfirmation(
        val deleted: Int = 0,
        val remained: Int = 0,
        val unconfirmed: Int = 0,
    )

    internal fun confirmDeletion(
        acknowledged: Collection<DeletedObject>,
        onConfirmed: (DeletedObject) -> Unit = {},
        read: (Int) -> IntArray?,
    ): DeletionConfirmation {
        var deleted = 0
        var remained = 0
        var unconfirmed = 0
        for ((storageId, objects) in acknowledged.groupBy { it.storageId }) {
            val found =
                try {
                    read(storageId)?.toSet()
                } catch (_: Exception) {
                    null
                }
            for (item in objects) {
                when {
                    found == null -> {
                        unconfirmed++
                    }

                    item.handle in found -> {
                        remained++
                    }

                    item.requiresSupplemental -> {
                        unconfirmed++
                    }

                    else -> {
                        onConfirmed(item)
                        deleted++
                    }
                }
            }
        }
        return DeletionConfirmation(deleted, remained, unconfirmed)
    }

    /** Compare through EOF, allowing only the EXIF repair applicable to the original photo. */
    internal fun matchesExistingCopy(
        source: File,
        bytes: Long,
        cancelled: BooleanSupplier,
        allowExifRepair: Boolean = false,
        openSaved: () -> InputStream?,
    ): Boolean {
        if (bytes <= 0 || source.length() != bytes || cancelled.asBoolean) return false
        return try {
            val saved = openSaved() ?: return false
            java.io.DataInputStream(saved).use { phone ->
                source.inputStream().use { camera ->
                    val input = java.io.DataInputStream(camera)
                    val block = minOf(bytes, 64L * 1024).toInt()
                    val left = ByteArray(block)
                    val right = ByteArray(block)
                    var remaining = bytes
                    while (remaining > 0) {
                        CameraImportStorage.checkCancellation(cancelled)
                        val count = minOf(remaining, block.toLong()).toInt()
                        input.readFully(left, 0, count)
                        phone.readFully(right, 0, count)
                        // Only the first block can use the same EXIF exception as SD imports.
                        val matches =
                            when {
                                remaining == bytes && allowExifRepair -> {
                                    PhotoImportCopy.sameHead(checkNotNull(source.parentFile), left, right)
                                }

                                count == block -> {
                                    left.contentEquals(right)
                                }

                                else -> {
                                    left.copyOf(count).contentEquals(right.copyOf(count))
                                }
                            }
                        if (!matches) return false
                        remaining -= count
                    }
                    input.read() == -1 && phone.read() == -1 && !cancelled.asBoolean
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun elapsed(start: Long) = System.currentTimeMillis() - start

    @JvmStatic
    @JvmName("historyDeletion")
    internal fun historyDeletion(
        key: ImportedKey,
        known: Map<String, Boolean>,
    ): Boolean? = if (MediaTypes.isOri(key.fileName)) null else known[key.asString()]

    internal fun interface PartialObject {
        fun read(
            offset: Long,
            length: Long,
            buffer: ByteArray,
        ): Long
    }

    internal data class SavedTransfer(
        val uri: Uri,
        val fingerprint: MediaSaver.SavedFingerprint?,
        val imported: Boolean = true,
    )

    @JvmStatic
    @JvmName("recordSavedTransfer")
    internal fun recordSavedTransfer(
        history: HistoryDb,
        camera: Camera,
        key: ImportedKey,
        saved: SavedTransfer,
    ): Boolean {
        if (MediaTypes.isOri(key.fileName)) {
            val previouslyDeleted =
                history.recordVerifiedOri(camera.model, camera.serial, key, saved.uri.toString())
            return !saved.imported && previouslyDeleted
        }
        history.recordImport(camera.model, camera.serial, key, saved.uri.toString())
        return false
    }

    private fun saveOne(
        context: Context,
        mtp: MtpDevice,
        handle: Int,
        key: ImportedKey,
        existing: MediaSaver.ExistingFile?,
        camera: Camera,
        volume: String,
        verifyBeforeDeletion: Boolean,
        cancelled: BooleanSupplier,
    ): SavedTransfer {
        if (MediaTypes.isOri(key.fileName)) {
            return saveOri(
                context,
                CameraImportLedger.get(context),
                key,
                camera,
                volume,
                verifyBeforeDeletion,
                cancelled,
            ) { offset, length, buffer -> mtp.getPartialObject(handle, offset, length, buffer) }
        }
        // MTP からいったんキャッシュへ、その後 MediaStore へ。
        // 動画では本体の空き容量をファイルサイズ分使う点に注意
        val suffix = "." + key.fileName.substringAfterLast('.', "bin")
        val tmp = File.createTempFile("camimport", suffix, context.cacheDir)
        try {
            if (!mtp.importFile(handle, tmp.absolutePath)) {
                throw IllegalStateException("MTP importFile failed")
            }
            if (key.fileSize <= 0 || tmp.length() != key.fileSize) {
                throw IllegalStateException("MTP transfer size could not be verified")
            }

            val photo = !MediaTypes.isVideo(key.fileName)
            if (existing != null && existing.size == key.fileSize &&
                matchesExistingCopy(tmp, key.fileSize, cancelled, allowExifRepair = photo) {
                    context.contentResolver.openInputStream(MediaStore.setRequireOriginal(existing.uri))
                }
            ) {
                return SavedTransfer(existing.uri, null, imported = false)
            }
            CameraImportStorage.checkCancellation(cancelled)
            if (photo) {
                val patched = ExifOffsetFix.patchIfBroken(tmp)
                if (patched > 0) ImportLog.i(TAG, "patched $patched broken offset tag(s)")
            }
            CameraImportStorage.checkCancellation(cancelled)
            val saveName =
                if (existing == null) key.fileName else MediaSaver.collisionName(key.fileName, key.shotAt)
            val bytes = tmp.length()
            val fingerprint =
                if (verifyBeforeDeletion) {
                    MediaSaver.SavedFingerprint(bytes, CameraImportCopy.sha256(tmp, cancelled))
                } else {
                    null
                }
            val uri =
                MediaSaver.save(context, saveName, key.shotAt, camera, volume, bytes) { out ->
                    tmp.inputStream().use { it.copyTo(out) }
                }
            if (photo) {
                try {
                    val app = context.applicationContext
                    previewReadback.submit(tmp, bytes) { local ->
                        prepareSavedPreview(app, uri, saveName, bytes, fingerprint, local)
                    }
                } catch (_: RuntimeException) {
                    // The saved photo and camera deletion policy do not depend on preview scheduling.
                } catch (_: OutOfMemoryError) {
                }
            }
            return SavedTransfer(uri, fingerprint)
        } finally {
            tmp.delete()
        }
    }

    private fun prepareSavedPreview(
        context: Context,
        uri: Uri,
        savedName: String,
        bytes: Long,
        fingerprint: MediaSaver.SavedFingerprint?,
        local: ParcelFileDescriptor,
    ) {
        val deadline = SystemClock.elapsedRealtime() + PREVIEW_READBACK_TIMEOUT_MS
        val cancelled =
            BooleanSupplier {
                Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() >= deadline
            }
        val signal = CancellationSignal()
        val timeout =
            previewDeadlines.schedule(
                { signal.cancel() },
                PREVIEW_READBACK_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        try {
            if (cancelled.asBoolean) return
            val before = CameraPhotoPublisher.readSavedRevision(context, uri, signal) ?: return
            if (cancelled.asBoolean || before.owner() != context.packageName || before.size() != bytes ||
                MediaTypes.kindOf(before.name()) != MediaTypes.kindOf(savedName)
            ) {
                return
            }
            // The legacy MTP publisher does not capture a readback proof. Compare the saved
            // bytes to the same local copy used for decoding while the row revision is stable.
            val expected =
                fingerprint ?: ParcelFileDescriptor.AutoCloseInputStream(local.dup()).use { input ->
                    MediaSaver.SavedFingerprint(bytes, CameraImportCopy.sha256(input, cancelled))
                }
            if (cancelled.asBoolean) return
            val matches =
                context.contentResolver
                    .openFileDescriptor(MediaStore.setRequireOriginal(uri), "r", signal)
                    ?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                    ?.use { MediaSaver.matchesSavedBytes(it, expected.bytes, expected.sha256, cancelled) } == true
            if (!matches || cancelled.asBoolean ||
                before != CameraPhotoPublisher.readSavedRevision(context, uri, signal)
            ) {
                return
            }
            ImportedPhotoPreviews.prepare(
                context,
                local,
                uri,
                before.name(),
                bytes,
                expected.sha256,
                before.epoch(),
                before.generationAdded(),
                before.generationModified(),
                false,
                cancelled,
            )
        } finally {
            timeout.cancel(false)
        }
    }

    @JvmStatic
    @JvmName("saveOri")
    @Throws(IOException::class)
    internal fun saveOri(
        context: Context,
        ledger: CameraImportLedger,
        key: ImportedKey,
        camera: Camera,
        volume: String,
        verifyBeforeDeletion: Boolean,
        cancelled: BooleanSupplier,
        reader: PartialObject,
    ): SavedTransfer {
        val source =
            CameraImportFile("mtp:${camera.model}:${camera.serial}", key.fileName, key.fileSize, key.shotAt.toString(), key.shotAt)
        CameraImportStorage.checkCancellation(cancelled)
        val temporary = File.createTempFile("camimport", ".part", context.cacheDir)
        try {
            temporary.outputStream().use { copyOri(reader, source.bytes, it, cancelled) }
            val importer = CameraPhotoImporter(context, ledger, volume)
            importer.recover(cancelled)
            val fingerprint =
                if (verifyBeforeDeletion) {
                    MediaSaver.SavedFingerprint(source.bytes, CameraImportCopy.sha256(temporary, cancelled))
                } else {
                    null
                }
            val saved =
                importer.importPhoto(
                    source,
                    { out -> temporary.inputStream().use { it.copyTo(out) } },
                    camera.folder,
                    false,
                    true,
                    cancelled,
                )
            return SavedTransfer(saved.uri, fingerprint, saved.imported)
        } finally {
            temporary.delete()
        }
    }

    private fun copyOri(
        reader: PartialObject,
        bytes: Long,
        out: OutputStream,
        cancelled: BooleanSupplier,
    ) {
        val buffer = ByteArray(minOf(ORI_CHUNK_BYTES.toLong(), bytes).toInt())
        var offset = 0L
        while (offset < bytes) {
            CameraImportStorage.checkCancellation(cancelled)
            val requested = minOf(bytes - offset, buffer.size.toLong())
            val received = reader.read(offset, requested, buffer)
            CameraImportStorage.checkCancellation(cancelled)
            if (received != requested) throw IOException("MTP ORI transfer size changed")
            out.write(buffer, 0, received.toInt())
            offset += received
        }
        CameraImportStorage.checkCancellation(cancelled)
        val trailing = reader.read(bytes, 1, buffer)
        CameraImportStorage.checkCancellation(cancelled)
        if (trailing != 0L) throw IOException("MTP ORI end could not be verified")
    }
}
