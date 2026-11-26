package com.jadec.shinuan.ecc.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

class ApkTooLargeException(val actualBytes: Long) :
    Exception("Ukuran APK (${actualBytes / (1024 * 1024)} MB) melebihi batas aman 200 MB.")

class InvalidApkException(message: String) : Exception(message)

data class ImportedApkHandle(
    val projectId: String,
    val displayName: String,
    val apkFile: File,
    val isInstalledSource: Boolean,
    val sizeBytes: Long
)

class StreamingApkImporter(private val context: Context) {

    private val workspacesDir = File(context.filesDir, "apk_workspaces").apply { mkdirs() }

    companion object {
        const val MAX_APK_BYTES: Long = 200L * 1024L * 1024L
        private const val BUFFER_SIZE = 256 * 1024
        private const val HASH_SAMPLE_BYTES = 2L * 1024L * 1024L
        private const val PROGRESS_EMIT_STEP = 512L * 1024L
    }

    suspend fun importFromUri(
        uri: Uri,
        onCopyProgress: (copiedBytes: Long, totalBytes: Long?) -> Unit
    ): ImportedApkHandle = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var fileName = "app_archive.apk"
        var reportedSize: Long? = null

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        reportedSize = cursor.getLong(sizeIdx)
                    }
                }
            }

        reportedSize?.let { size ->
            if (size > MAX_APK_BYTES) {
                throw ApkTooLargeException(size)
            }
        }

        val tempFile = File(workspacesDir, "importing_${System.currentTimeMillis()}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        md.update(fileName.toByteArray(Charsets.UTF_8))
        var hashedBytes = 0L
        var totalCopied = 0L
        var lastProgressEmit = 0L

        try {
            val input = resolver.openInputStream(uri)
                ?: throw InvalidApkException("Tidak dapat membuka aliran file APK.")

            input.use { stream ->
                FileOutputStream(tempFile).buffered(BUFFER_SIZE).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        totalCopied += read
                        if (totalCopied > MAX_APK_BYTES) {
                            throw ApkTooLargeException(totalCopied)
                        }
                        if (hashedBytes < HASH_SAMPLE_BYTES) {
                            val toHash = minOf(read.toLong(), HASH_SAMPLE_BYTES - hashedBytes).toInt()
                            md.update(buffer, 0, toHash)
                            hashedBytes += toHash
                        }
                        out.write(buffer, 0, read)
                        if (totalCopied - lastProgressEmit >= PROGRESS_EMIT_STEP) {
                            lastProgressEmit = totalCopied
                            onCopyProgress(totalCopied, reportedSize)
                        }
                    }
                    out.flush()
                }
            }
            onCopyProgress(totalCopied, reportedSize)

            if (totalCopied < 64L) {
                throw InvalidApkException("File APK terlalu kecil atau rusak.")
            }

            md.update(totalCopied.toString().toByteArray(Charsets.UTF_8))
            val projectId = md.digest().take(12).joinToString("") { "%02x".format(it) }
            val finalFile = File(workspacesDir, "$projectId.apk")
            if (finalFile.exists()) {
                tempFile.delete()
            } else if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            ImportedApkHandle(
                projectId = projectId,
                displayName = fileName.removeSuffix(".apk"),
                apkFile = finalFile,
                isInstalledSource = false,
                sizeBytes = finalFile.length()
            )
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    fun prepareInstalledApp(item: InstalledAppItem): ImportedApkHandle {
        val file = File(item.apkPath)
        if (!file.exists() || !file.canRead()) {
            throw InvalidApkException("File APK aplikasi tidak dapat diakses oleh sistem.")
        }
        if (file.length() > MAX_APK_BYTES) {
            throw ApkTooLargeException(file.length())
        }
        val projectId = "app_" + item.packageName.replace('.', '_') + "_" + item.versionCode
        return ImportedApkHandle(
            projectId = projectId,
            displayName = item.appName,
            apkFile = file,
            isInstalledSource = true,
            sizeBytes = file.length()
        )
    }

    fun deleteManagedWorkspaceFile(apkPath: String, isInstalledSource: Boolean) {
        if (isInstalledSource) return
        val file = File(apkPath)
        if (file.parentFile?.absolutePath == workspacesDir.absolutePath) {
            file.delete()
        }
    }
}
