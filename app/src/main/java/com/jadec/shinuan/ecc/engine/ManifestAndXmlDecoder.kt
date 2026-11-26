package com.jadec.shinuan.ecc.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dongliu.apk.parser.ApkFile
import java.io.File
import java.util.zip.ZipFile

class ManifestAndXmlDecoder {

    companion object {
        private const val LARGE_APK_THRESHOLD_BYTES = 25L * 1024L * 1024L
    }

    suspend fun decodeXmlEntry(apkFile: File, entryPath: String): String = withContext(Dispatchers.IO) {
        if (!apkFile.exists()) {
            throw InvalidApkException("File APK sumber tidak ditemukan.")
        }

        // For large APKs (>25 MB), skip ApkFile's eager resources.arsc parsing first so XML opens in <5 ms
        if (apkFile.length() <= LARGE_APK_THRESHOLD_BYTES) {
            val decoded = runCatching {
                ApkFile(apkFile).use { parser ->
                    if (entryPath == "AndroidManifest.xml") {
                        parser.manifestXml
                    } else {
                        parser.transBinaryXml(entryPath)
                    }
                }
            }.getOrNull()

            if (!decoded.isNullOrBlank()) {
                return@withContext decoded.trimEnd()
            }
        }

        // Fast zero-DOM AXML + lightweight ARSC reference decoder or plain-text XML
        ZipFile(apkFile).use { zip ->
            val entry = zip.getEntry(entryPath)
                ?: throw InvalidApkException("Resource $entryPath tidak ditemukan di dalam APK.")
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            if (FastBinaryXmlDecoder.isBinaryXml(bytes)) {
                val arscEntry = zip.getEntry("resources.arsc")
                val refMap = if (arscEntry != null && arscEntry.size in 1L..40L * 1024L * 1024L) {
                    runCatching {
                        val arscBytes = zip.getInputStream(arscEntry).use { it.readBytes() }
                        FastArscDecoder.parse(arscBytes)?.idToRef ?: emptyMap()
                    }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                FastBinaryXmlDecoder.decodeToXml(bytes, refMap)?.let { return@withContext it }
                return@withContext "<!-- File XML biner terkompilasi (${bytes.size} byte) tidak dapat didekode penuh. -->"
            }
            bytes.toString(Charsets.UTF_8)
        }
    }
}
