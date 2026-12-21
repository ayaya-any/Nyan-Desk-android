package com.nyandesk.android.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.nyandesk.android.core.FileListResponseMsg
import com.nyandesk.android.core.FileTransferAcceptMsg
import com.nyandesk.android.core.FileTransferCancelMsg
import com.nyandesk.android.core.FileTransferChunkMsg
import com.nyandesk.android.core.FileTransferCompleteMsg
import com.nyandesk.android.core.FileTransferOfferMsg
import com.nyandesk.android.core.MsgType
import com.nyandesk.android.core.ProtocolCodec
import com.nyandesk.android.core.ProtocolConstants
import com.nyandesk.android.core.RemoteFileEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class TransferDirection { Upload, Download }
enum class TransferState { Pending, Active, Completed, Failed, Cancelled }

data class TransferTaskUi(
    val transferId: Long,
    val direction: TransferDirection,
    val state: TransferState,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBytesPerSec: Double = 0.0,
    val message: String = "",
)

data class RemoteBrowserState(
    val loading: Boolean = false,
    val currentPath: String = "",
    val parentPath: String = "",
    val entries: List<RemoteFileEntry> = emptyList(),
    val error: String? = null,
    val tasks: List<TransferTaskUi> = emptyList(),
)

/**
 * Controller-side file browser and SHA-256 verified bidirectional file transfer manager
 * compatible with `Nyan-Desk-Core/crates/nyan-transport/src/file_transfer.rs`.
 */
class RemoteFileController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sendMessage: (MsgType, ByteArray) -> Boolean,
    private val pendingBytesProvider: () -> Long = { 0L },
) {
    private val _state = MutableStateFlow(RemoteBrowserState())
    val state: StateFlow<RemoteBrowserState> = _state.asStateFlow()

    private val nextRequestId = AtomicLong(1L)
    private val nextTransferId = AtomicLong(1L)

    private class OutgoingUpload(
        var info: TransferTaskUi,
        val inputStream: InputStream,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var startMs: Long = System.currentTimeMillis(),
        var pumpJob: Job? = null,
    )

    private class IncomingDownload(
        var info: TransferTaskUi,
        val fileName: String,
        var tempFile: File? = null,
        var outStream: OutputStream? = null,
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var startMs: Long = System.currentTimeMillis(),
    )

    private val outgoing = ConcurrentHashMap<Long, OutgoingUpload>()
    private val incoming = ConcurrentHashMap<Long, IncomingDownload>()
    private val finished = ConcurrentHashMap<Long, TransferTaskUi>()

    fun requestList(remotePath: String) {
        val reqId = nextRequestId.getAndIncrement()
        _state.value = _state.value.copy(loading = true, error = null)
        sendMessage(MsgType.FileListRequest, ProtocolCodec.serializeFileListRequest(reqId, remotePath))
    }

    fun requestMkdir(parentPath: String, folderName: String) {
        if (folderName.isBlank()) return
        val reqId = nextRequestId.getAndIncrement()
        sendMessage(MsgType.FileMkdirRequest, ProtocolCodec.serializeFileMkdirRequest(reqId, parentPath, folderName.trim()))
    }

    fun startUploadUri(uri: Uri, remoteDir: String): Long {
        val resolver = context.contentResolver
        var fileName = "upload_${System.currentTimeMillis()}"
        var fileSize = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) fileSize = c.getLong(sizeIdx)
            }
        }

        val input = resolver.openInputStream(uri) ?: return 0L
        if (fileSize <= 0L) {
            runCatching { fileSize = input.available().toLong() }
        }

        val tid = nextTransferId.getAndIncrement()
        val info = TransferTaskUi(
            transferId = tid,
            direction = TransferDirection.Upload,
            state = TransferState.Pending,
            fileName = fileName,
            totalBytes = fileSize,
            transferredBytes = 0L,
            message = "等待远端接收...",
        )
        outgoing[tid] = OutgoingUpload(info, input)
        publishTasks()

        val offer = FileTransferOfferMsg(
            transferId = tid,
            isDownloadRequest = false,
            remotePath = remoteDir,
            fileName = fileName,
            fileSize = fileSize,
        )
        sendMessage(MsgType.FileTransferOffer, ProtocolCodec.serializeFileTransferOffer(offer))
        return tid
    }

    fun startDownload(remoteEntry: RemoteFileEntry): Long {
        if (remoteEntry.isDir) return 0L
        val tid = nextTransferId.getAndIncrement()
        val info = TransferTaskUi(
            transferId = tid,
            direction = TransferDirection.Download,
            state = TransferState.Pending,
            fileName = remoteEntry.name,
            totalBytes = remoteEntry.size,
            transferredBytes = 0L,
            message = "正在请求下载...",
        )
        incoming[tid] = IncomingDownload(info = info, fileName = remoteEntry.name)
        publishTasks()

        val offer = FileTransferOfferMsg(
            transferId = tid,
            isDownloadRequest = true,
            remotePath = remoteEntry.fullPath,
            fileName = remoteEntry.name,
            fileSize = 0L,
        )
        sendMessage(MsgType.FileTransferOffer, ProtocolCodec.serializeFileTransferOffer(offer))
        return tid
    }

    fun cancelTransfer(transferId: Long) {
        var existed = false
        outgoing.remove(transferId)?.let { task ->
            task.pumpJob?.cancel()
            runCatching { task.inputStream.close() }
            finished[transferId] = task.info.copy(state = TransferState.Cancelled, message = "已取消")
            existed = true
        }
        incoming.remove(transferId)?.let { task ->
            runCatching { task.outStream?.close() }
            runCatching { task.tempFile?.delete() }
            finished[transferId] = task.info.copy(state = TransferState.Cancelled, message = "已取消")
            existed = true
        }
        if (existed) {
            sendMessage(
                MsgType.FileTransferCancel,
                ProtocolCodec.serializeFileTransferCancel(FileTransferCancelMsg(transferId, "用户取消传输")),
            )
            publishTasks()
        }
    }

    fun handleMessage(type: MsgType, payload: ByteArray) {
        when (type) {
            MsgType.FileListResponse -> {
                val resp = runCatching { ProtocolCodec.deserializeFileListResponse(payload) }.getOrNull() ?: return
                onListResponse(resp)
            }

            MsgType.FileMkdirResponse -> {
                val resp = runCatching { ProtocolCodec.deserializeFileMkdirResponse(payload) }.getOrNull() ?: return
                if (resp.ok) {
                    requestList(_state.value.currentPath)
                } else {
                    _state.value = _state.value.copy(error = resp.error.ifBlank { "创建文件夹失败" })
                }
            }

            MsgType.FileTransferOffer -> {
                // Controller-only rejects unsolicited remote FS offers cleanly
                val offer = runCatching { ProtocolCodec.deserializeFileTransferOffer(payload) }.getOrNull() ?: return
                val reject = FileTransferAcceptMsg(
                    transferId = offer.transferId,
                    accepted = false,
                    resolvedPath = "",
                    fileSize = 0L,
                    error = "Android 控制端暂不支持反向主动推送",
                )
                sendMessage(MsgType.FileTransferAccept, ProtocolCodec.serializeFileTransferAccept(reject))
            }

            MsgType.FileTransferAccept -> {
                val acc = runCatching { ProtocolCodec.deserializeFileTransferAccept(payload) }.getOrNull() ?: return
                handleAccept(acc)
            }

            MsgType.FileTransferChunk -> {
                val chunk = runCatching { ProtocolCodec.deserializeFileTransferChunk(payload) }.getOrNull() ?: return
                handleChunk(chunk)
            }

            MsgType.FileTransferComplete -> {
                val done = runCatching { ProtocolCodec.deserializeFileTransferComplete(payload) }.getOrNull() ?: return
                handleComplete(done)
            }

            MsgType.FileTransferCancel -> {
                val cancel = runCatching { ProtocolCodec.deserializeFileTransferCancel(payload) }.getOrNull() ?: return
                handleCancel(cancel)
            }

            else -> Unit
        }
    }

    fun close() {
        for (task in outgoing.values) {
            task.pumpJob?.cancel()
            runCatching { task.inputStream.close() }
        }
        outgoing.clear()
        for (task in incoming.values) {
            runCatching { task.outStream?.close() }
            runCatching { task.tempFile?.delete() }
        }
        incoming.clear()
    }

    private fun onListResponse(resp: FileListResponseMsg) {
        if (resp.ok) {
            _state.value = _state.value.copy(
                loading = false,
                currentPath = resp.currentPath,
                parentPath = resp.parentPath,
                entries = resp.entries,
                error = null,
            )
        } else {
            _state.value = _state.value.copy(
                loading = false,
                error = resp.error.ifBlank { "无法读取远端目录" },
            )
        }
    }

    private fun handleAccept(acc: FileTransferAcceptMsg) {
        outgoing[acc.transferId]?.let { up ->
            if (!acc.accepted) {
                outgoing.remove(acc.transferId)
                runCatching { up.inputStream.close() }
                finished[acc.transferId] = up.info.copy(
                    state = TransferState.Failed,
                    message = acc.error.ifBlank { "对方拒绝接收" },
                )
                publishTasks()
                return
            }
            up.startMs = System.currentTimeMillis()
            up.info = up.info.copy(state = TransferState.Active, message = "上传中...")
            publishTasks()
            up.pumpJob = scope.launch(Dispatchers.IO) { pumpUpload(acc.transferId, up) }
            return
        }

        incoming[acc.transferId]?.let { dl ->
            if (!acc.accepted) {
                incoming.remove(acc.transferId)
                finished[acc.transferId] = dl.info.copy(
                    state = TransferState.Failed,
                    message = acc.error.ifBlank { "无法下载文件" },
                )
                publishTasks()
                return
            }
            val tmp = File(context.cacheDir, "nyan_dl_${acc.transferId}.part")
            val os = runCatching { FileOutputStream(tmp) }.getOrNull()
            if (os == null) {
                incoming.remove(acc.transferId)
                finished[acc.transferId] = dl.info.copy(state = TransferState.Failed, message = "本地缓存不可写")
                publishTasks()
                return
            }
            dl.tempFile = tmp
            dl.outStream = os
            dl.startMs = System.currentTimeMillis()
            dl.info = dl.info.copy(
                state = TransferState.Active,
                totalBytes = acc.fileSize,
                message = "下载中...",
            )
            publishTasks()
        }
    }

    private suspend fun pumpUpload(tid: Long, up: OutgoingUpload) {
        val buf = ByteArray(ProtocolConstants.FILE_CHUNK_SIZE)
        var offset = 0L
        try {
            while (scope.isActive) {
                // Respect transport bulk backpressure so slow mobile/relay links never OOM JVM heap
                // or report fake 100% completion while megabytes remain unsent in SecureConnection.
                while (scope.isActive && pendingBytesProvider() >= 256L * 1024L) {
                    delay(15)
                }
                if (!scope.isActive) break
                val n = up.inputStream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                val chunkData = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                up.digest.update(chunkData)
                val msg = FileTransferChunkMsg(tid, offset, chunkData)
                if (!sendMessage(MsgType.FileTransferChunk, ProtocolCodec.serializeFileTransferChunk(msg))) {
                    throw IllegalStateException("网络发送中断")
                }
                offset += n
                val elapsed = maxOf(0.05, (System.currentTimeMillis() - up.startMs) / 1000.0)
                up.info = up.info.copy(
                    transferredBytes = offset,
                    totalBytes = maxOf(up.info.totalBytes, offset),
                    speedBytesPerSec = offset / elapsed,
                )
                publishTasks()
                delay(4) // Keep video & input responsive
            }

            runCatching { up.inputStream.close() }
            val complete = FileTransferCompleteMsg(
                transferId = tid,
                ok = true,
                sha256 = up.digest.digest(),
            )
            sendMessage(MsgType.FileTransferComplete, ProtocolCodec.serializeFileTransferComplete(complete))
            up.info = up.info.copy(
                transferredBytes = offset,
                totalBytes = maxOf(up.info.totalBytes, offset),
                message = "等待远端校验落盘...",
            )
            publishTasks()
        } catch (e: Exception) {
            runCatching { up.inputStream.close() }
            if (outgoing.remove(tid) != null) {
                finished[tid] = up.info.copy(
                    state = TransferState.Failed,
                    message = e.message ?: "上传中断",
                )
                publishTasks()
            }
        }
    }

    private fun handleChunk(chunk: FileTransferChunkMsg) {
        val dl = incoming[chunk.transferId] ?: return
        val os = dl.outStream ?: return
        try {
            os.write(chunk.data)
            dl.digest.update(chunk.data)
            val transferred = dl.info.transferredBytes + chunk.data.size
            val elapsed = maxOf(0.05, (System.currentTimeMillis() - dl.startMs) / 1000.0)
            dl.info = dl.info.copy(
                transferredBytes = transferred,
                speedBytesPerSec = transferred / elapsed,
            )
            publishTasks()
        } catch (_: Exception) {
            incoming.remove(chunk.transferId)
            runCatching { os.close() }
            runCatching { dl.tempFile?.delete() }
            finished[chunk.transferId] = dl.info.copy(state = TransferState.Failed, message = "本地写入失败")
            publishTasks()
        }
    }

    private fun handleComplete(msg: FileTransferCompleteMsg) {
        incoming.remove(msg.transferId)?.let { dl ->
            runCatching { dl.outStream?.flush() }
            runCatching { dl.outStream?.close() }
            val computed = dl.digest.digest()
            val hashOk = msg.ok && (msg.sha256.isEmpty() || msg.sha256.contentEquals(computed))
            val tmp = dl.tempFile
            val savedLabel = if (hashOk && tmp != null && tmp.exists()) {
                commitToDownloads(tmp, dl.fileName)
            } else {
                null
            }
            runCatching { tmp?.delete() }

            val ok = savedLabel != null
            val resultMsg = when {
                ok -> "已保存至 $savedLabel"
                !hashOk -> msg.error.ifBlank { "SHA-256 校验失败" }
                else -> "保存到下载目录失败"
            }

            finished[msg.transferId] = dl.info.copy(
                state = if (ok) TransferState.Completed else TransferState.Failed,
                transferredBytes = if (ok) dl.info.totalBytes else dl.info.transferredBytes,
                message = resultMsg,
            )
            publishTasks()

            sendMessage(
                MsgType.FileTransferComplete,
                ProtocolCodec.serializeFileTransferComplete(
                    FileTransferCompleteMsg(
                        transferId = msg.transferId,
                        ok = ok,
                        error = if (ok) "" else resultMsg,
                    ),
                ),
            )
            return
        }

        outgoing.remove(msg.transferId)?.let { up ->
            runCatching { up.inputStream.close() }
            finished[msg.transferId] = up.info.copy(
                state = if (msg.ok) TransferState.Completed else TransferState.Failed,
                transferredBytes = if (msg.ok) up.info.totalBytes else up.info.transferredBytes,
                message = if (msg.ok) "上传完成（SHA-256 已校验）" else msg.error.ifBlank { "远端校验失败" },
            )
            publishTasks()
            if (msg.ok) {
                requestList(_state.value.currentPath)
            }
        }
    }

    private fun handleCancel(msg: FileTransferCancelMsg) {
        outgoing.remove(msg.transferId)?.let { up ->
            up.pumpJob?.cancel()
            runCatching { up.inputStream.close() }
            finished[msg.transferId] = up.info.copy(
                state = TransferState.Cancelled,
                message = msg.reason.ifBlank { "对方已取消" },
            )
            publishTasks()
        }
        incoming.remove(msg.transferId)?.let { dl ->
            runCatching { dl.outStream?.close() }
            runCatching { dl.tempFile?.delete() }
            finished[msg.transferId] = dl.info.copy(
                state = TransferState.Cancelled,
                message = msg.reason.ifBlank { "对方已取消" },
            )
            publishTasks()
        }
    }

    private fun commitToDownloads(tempFile: File, displayName: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Nyan-Desk")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    tempFile.inputStream().use { it.copyTo(out) }
                } ?: return null
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                "Downloads/Nyan-Desk/$displayName"
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
                    "Nyan-Desk",
                )
                dir.mkdirs()
                val dest = File(dir, displayName)
                tempFile.inputStream().use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
                dest.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun publishTasks() {
        val all = buildList {
            addAll(outgoing.values.map { it.info })
            addAll(incoming.values.map { it.info })
            addAll(finished.values)
        }.sortedByDescending { it.transferId }
        _state.value = _state.value.copy(tasks = all)
    }
}
