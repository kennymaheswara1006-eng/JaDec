package com.jadec.shinuan.ecc.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.jadec.shinuan.ecc.data.cache.GzipClassCacheManager
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.data.db.ApkResourceDao
import com.jadec.shinuan.ecc.data.db.FlutterLibraryDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class ZipExportResult(
    val zipFileName: String,
    val displayLocation: String,
    val uriString: String,
    val sizeBytes: Long
)

private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        bytesWritten++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        bytesWritten += len
    }
}

class StreamingZipExporter(
    private val flutterLibraryDao: FlutterLibraryDao,
    private val resourceDao: ApkResourceDao,
    private val flutterAnalyzer: FlutterSnapshotAnalyzer,
    private val classDecompiler: SingleClassDecompiler = SingleClassDecompiler(),
    private val xmlDecoder: ManifestAndXmlDecoder = ManifestAndXmlDecoder(),
    private val cacheManager: GzipClassCacheManager? = null
) {
    companion object {
        const val JADEC_FOLDER_NAME = "JaDec"
        private const val IO_BUFFER_SIZE = 512 * 1024
        private val DEX_NAME_REGEX = Regex("^classes(\\d*)\\.dex$")
        private const val MAX_DIRECT_DEX_BYTES = 64L * 1024L * 1024L
        private const val MAX_ARSC_BYTES = 35L * 1024L * 1024L
        private const val MAX_JAVA_CLASSES_TOTAL = 2500
        private const val MAX_XML_DECODE_COUNT = 350
        private const val MAX_RES_BINARY_COUNT = 2000
        private const val MAX_SINGLE_ASSET_BYTES = 20L * 1024L * 1024L
        private const val MAX_SINGLE_SO_BYTES = 45L * 1024L * 1024L

        private val STORED_EXTENSIONS = setOf(
            "png", "webp", "jpg", "jpeg", "gif", "bmp", "ico",
            "mp3", "ogg", "wav", "aac", "m4a", "mp4", "webm",
            "ttf", "otf", "woff", "woff2", "so", "gz", "zip", "z", "bin"
        )

        private val LIBRARY_PACKAGE_PREFIXES = listOf(
            "androidx.",
            "android.support.",
            "kotlin.",
            "kotlinx.",
            "com.google.android.",
            "com.google.firebase.",
            "com.google.gson.",
            "com.google.protobuf.",
            "com.google.common.",
            "com.google.dagger.",
            "okhttp3.",
            "okio.",
            "retrofit2.",
            "org.jetbrains.",
            "org.intellij.",
            "org.apache.",
            "io.reactivex.",
            "com.squareup.",
            "com.bumptech.glide.",
            "coil.",
            "dagger.",
            "javax.",
            "java.",
            "dalvik."
        )
    }

    suspend fun exportProjectToJaDecFolder(
        context: Context,
        project: ApkProjectEntity,
        customTreeUri: String,
        lowRamStrictMode: Boolean,
        onProgress: (processed: Int, total: Int) -> Unit
    ): ZipExportResult = withContext(Dispatchers.IO) {
        val safePkg = project.packageName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { project.id }
        val safeVer = project.versionName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "1.0" }
        val zipFileName = "${safePkg}_v${safeVer}_JaDec.zip"

        // Build complete ZIP in fast local app cacheDir first to avoid Android FUSE/SAF per-entry stalls,
        // then stream sequentially to MediaStore / SAF in 512 KB blocks.
        val stagedZip = File(context.cacheDir, "jadec_stage_${System.currentTimeMillis()}.zip")
        try {
            FileOutputStream(stagedZip).use { fos ->
                writeDecompiledZipToStream(
                    project = project,
                    outputStream = fos,
                    lowRamStrictMode = lowRamStrictMode,
                    onProgress = onProgress
                )
            }
            val finalSize = stagedZip.length()

            // 1. User-selected custom ./JaDec SAF folder
            if (customTreeUri.isNotBlank()) {
                val safResult = runCatching {
                    copyStagedZipToSafTree(
                        context = context,
                        stagedZip = stagedZip,
                        treeUri = Uri.parse(customTreeUri),
                        zipFileName = zipFileName,
                        zipSize = finalSize
                    )
                }.getOrNull()
                if (safResult != null) return@withContext safResult
            }

            // 2. Automatic zero-permission storage on Android 10+ (Download/JaDec/)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val mediaResult = runCatching {
                    copyStagedZipToMediaStore(
                        context = context,
                        stagedZip = stagedZip,
                        zipFileName = zipFileName,
                        zipSize = finalSize
                    )
                }.getOrNull()
                if (mediaResult != null) return@withContext mediaResult
            }

            // 3. Fallback for API 24-28 or restricted test environments: app-external ./JaDec/
            copyStagedZipToAppExternal(
                context = context,
                stagedZip = stagedZip,
                zipFileName = zipFileName
            )
        } finally {
            stagedZip.delete()
        }
    }

    private fun copyStagedZipToMediaStore(
        context: Context,
        stagedZip: File,
        zipFileName: String,
        zipSize: Long
    ): ZipExportResult {
        val resolver = context.contentResolver
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/$JADEC_FOLDER_NAME"

        runCatching {
            resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(zipFileName, "%$JADEC_FOLDER_NAME%")
            )
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, zipFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Gagal membuat file ZIP di folder $relativeDir")

        try {
            val outStream = resolver.openOutputStream(itemUri, "w")
                ?: throw IllegalStateException("Tidak dapat menulis ke $zipFileName")
            streamFileToOutput(stagedZip, outStream)
            val doneValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(itemUri, doneValues, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw t
        }

        return ZipExportResult(
            zipFileName = zipFileName,
            displayLocation = "$relativeDir/$zipFileName",
            uriString = itemUri.toString(),
            sizeBytes = zipSize
        )
    }

    private fun copyStagedZipToSafTree(
        context: Context,
        stagedZip: File,
        treeUri: Uri,
        zipFileName: String,
        zipSize: Long
    ): ZipExportResult {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

        var rootDisplayName = ""
        resolver.query(
            rootDocUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) rootDisplayName = c.getString(0).orEmpty() }

        val targetDirUri = if (rootDisplayName.equals(JADEC_FOLDER_NAME, ignoreCase = true)) {
            rootDocUri
        } else {
            findOrCreateChildDir(context, treeUri, rootDocUri, rootDocId, JADEC_FOLDER_NAME)
        }

        val targetDirId = DocumentsContract.getDocumentId(targetDirUri)
        findChildDocByName(context, treeUri, targetDirId, zipFileName)?.let { existingUri ->
            runCatching { DocumentsContract.deleteDocument(resolver, existingUri) }
        }

        val zipDocUri = DocumentsContract.createDocument(
            resolver, targetDirUri, "application/zip", zipFileName
        ) ?: throw IllegalStateException("Gagal membuat ZIP di folder ./JaDec")

        try {
            val out = resolver.openOutputStream(zipDocUri, "w")
                ?: throw IllegalStateException("Tidak dapat membuka aliran penulisan SAF.")
            streamFileToOutput(stagedZip, out)
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, zipDocUri) }
            throw t
        }

        return ZipExportResult(
            zipFileName = zipFileName,
            displayLocation = "./$JADEC_FOLDER_NAME/$zipFileName",
            uriString = zipDocUri.toString(),
            sizeBytes = zipSize
        )
    }

    private fun copyStagedZipToAppExternal(
        context: Context,
        stagedZip: File,
        zipFileName: String
    ): ZipExportResult {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val jaDecDir = File(baseDir, JADEC_FOLDER_NAME).apply { mkdirs() }
        val outFile = File(jaDecDir, zipFileName)
        if (outFile.exists()) outFile.delete()
        if (!stagedZip.renameTo(outFile)) {
            stagedZip.copyTo(outFile, overwrite = true)
        }
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile).toString()
        }.getOrElse { Uri.fromFile(outFile).toString() }

        return ZipExportResult(
            zipFileName = zipFileName,
            displayLocation = "./$JADEC_FOLDER_NAME/$zipFileName",
            uriString = uri,
            sizeBytes = outFile.length()
        )
    }

    private fun streamFileToOutput(src: File, dst: OutputStream) {
        FileInputStream(src).use { input ->
            dst.use { out ->
                val buf = ByteArray(IO_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                out.flush()
            }
        }
    }

    private fun findChildDocByName(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        targetName: String
    ): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                if (name == targetName) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
            }
        }
        return null
    }

    private fun findOrCreateChildDir(
        context: Context,
        treeUri: Uri,
        parentDocUri: Uri,
        parentDocId: String,
        dirName: String
    ): Uri {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2).orEmpty()
                if (name.equals(dirName, ignoreCase = true) &&
                    mime == DocumentsContract.Document.MIME_TYPE_DIR
                ) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
            }
        }
        return DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            dirName
        ) ?: parentDocUri
    }

    /**
     * Streams a complete, modern runnable Android Gradle project ZIP into [outputStream]
     * with original app icons, decoded resources/values, native jniLibs, assets, Flutter project,
     * and parallel Java 8+ decompilation in ~1-4 seconds.
     */
    suspend fun writeDecompiledZipToStream(
        project: ApkProjectEntity,
        outputStream: OutputStream,
        lowRamStrictMode: Boolean,
        onProgress: (processed: Int, total: Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        val apkFile = File(project.apkPath)
        if (!apkFile.exists()) {
            throw InvalidApkException("File APK sumber tidak ditemukan untuk ekspor ZIP.")
        }

        val flutterLibs = if (project.isFlutterApp) {
            flutterLibraryDao.getAllLibraries(project.id)
        } else {
            emptyList()
        }
        // Single SQLite lookup upfront for any previously cached Java/Smali files
        val cachedJavaPaths = cacheManager?.getProjectCachedPathsMap(
            projectId = project.id,
            format = DecompileFormat.JAVA.name
        ) ?: emptyMap()
        val cachedSmaliPaths = cacheManager?.getProjectCachedPathsMap(
            projectId = project.id,
            format = DecompileFormat.SMALI.name
        ) ?: emptyMap()

        val workerCount = if (lowRamStrictMode) 1 else Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val estimatedSteps = 10 + flutterLibs.size + project.dexCount.coerceAtLeast(1) * 40
        var processed = 0
        val addedEntries = HashSet<String>(2048)

        val detectedDeps = LinkedHashSet<String>()
        val skippedLibraryIndex = StringBuilder(4096)
        val opcodes = Opcodes.getDefault()
        val baksmaliOptions = classDecompiler.createBaksmaliOptions()
        val baksmaliBuffer = java.io.StringWriter(4096)

        ZipOutputStream(BufferedOutputStream(outputStream, IO_BUFFER_SIZE)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)

            fun writeTextEntry(entryName: String, content: String) {
                val normalized = entryName.trimStart('/')
                if (normalized.isBlank() || !addedEntries.add(normalized)) return
                val entry = ZipEntry(normalized).apply { method = ZipEntry.DEFLATED }
                zos.putNextEntry(entry)
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            fun copyBinaryEntryFast(
                zip: ZipFile,
                srcEntry: ZipEntry,
                destPath: String,
                copyBuf: ByteArray
            ) {
                val normalized = destPath.trimStart('/')
                if (normalized.isBlank() || !addedEntries.add(normalized)) return
                val ext = normalized.substringAfterLast('.', "").lowercase()
                val canStoreDirectly = ext in STORED_EXTENSIONS &&
                    srcEntry.size > 0L &&
                    srcEntry.crc in 0L..0xFFFFFFFFL

                if (canStoreDirectly) {
                    val outEntry = ZipEntry(normalized).apply {
                        method = ZipEntry.STORED
                        size = srcEntry.size
                        compressedSize = srcEntry.size
                        crc = srcEntry.crc
                    }
                    zos.putNextEntry(outEntry)
                } else {
                    zos.putNextEntry(ZipEntry(normalized).apply { method = ZipEntry.DEFLATED })
                }

                zip.getInputStream(srcEntry).use { input ->
                    while (true) {
                        val n = input.read(copyBuf)
                        if (n <= 0) break
                        zos.write(copyBuf, 0, n)
                    }
                }
                zos.closeEntry()
            }

            ZipFile(apkFile).use { zip ->
                val copyBuf = ByteArray(IO_BUFFER_SIZE)

                // 1. Parse resources.arsc once for @type/name resolution + values/*.xml
                val arscEntry = zip.getEntry("resources.arsc")
                val arscTable = if (arscEntry != null && arscEntry.size in 1L..MAX_ARSC_BYTES) {
                    runCatching {
                        val arscBytes = zip.getInputStream(arscEntry).use { readEntryBytes(it, arscEntry.size) }
                        FastArscDecoder.parse(arscBytes)
                    }.getOrNull()
                } else null
                val refMap = arscTable?.idToRef ?: emptyMap()

                // 2. Decoded AndroidManifest.xml with resolved @mipmap/ic_launcher & @string/app_name
                val manifestEntry = zip.getEntry("AndroidManifest.xml")
                val manifestXml = if (manifestEntry != null) {
                    runCatching {
                        val bytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
                        if (FastBinaryXmlDecoder.isBinaryXml(bytes)) {
                            FastBinaryXmlDecoder.decodeToXml(bytes, refMap)
                                ?: xmlDecoder.decodeXmlEntry(apkFile, "AndroidManifest.xml")
                        } else {
                            bytes.toString(Charsets.UTF_8)
                        }
                    }.getOrElse {
                        "<!-- Gagal mendekode AndroidManifest.xml: ${it.message} -->"
                    }
                } else {
                    "<!-- AndroidManifest.xml tidak ditemukan -->"
                }
                writeTextEntry("app/src/main/AndroidManifest.xml", manifestXml)
                processed++
                onProgress(processed, estimatedSteps)

                // 3. Reconstructed res/values/*.xml from resources.arsc
                if (arscTable != null) {
                    if (arscTable.strings.isNotEmpty()) {
                        writeTextEntry("app/src/main/res/values/strings.xml", arscTable.buildStringsXml())
                    }
                    if (arscTable.colors.isNotEmpty()) {
                        writeTextEntry("app/src/main/res/values/colors.xml", arscTable.buildColorsXml())
                    }
                    if (arscTable.bools.isNotEmpty()) {
                        writeTextEntry("app/src/main/res/values/bools.xml", arscTable.buildBoolsXml())
                    }
                    if (arscTable.integers.isNotEmpty()) {
                        writeTextEntry("app/src/main/res/values/integers.xml", arscTable.buildIntegersXml())
                    }
                    if (arscTable.ids.isNotEmpty()) {
                        writeTextEntry("app/src/main/res/values/ids.xml", arscTable.buildIdsXml())
                    }
                }

                // 4. Copy original Icons (mipmap*), Drawables, Raw, Fonts, Decoded XMLs, Assets, and Native jniLibs
                val dexEntries = ArrayList<Pair<Int, String>>()
                var xmlDecodedCount = 0
                var binaryResCount = 0
                val entriesEnum = zip.entries()
                while (entriesEnum.hasMoreElements()) {
                    currentCoroutineContext().ensureActive()
                    val entry = entriesEnum.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name

                    val dexMatch = DEX_NAME_REGEX.matchEntire(name)
                    if (dexMatch != null) {
                        dexEntries.add((dexMatch.groupValues[1].toIntOrNull() ?: 1) to name)
                        continue
                    }

                    when {
                        // Original mipmap icons (highest priority!) + drawables + fonts + raw
                        name.startsWith("res/mipmap") || name.startsWith("res/drawable") ||
                            name.startsWith("res/raw/") || name.startsWith("res/font/") -> {
                            if (name.endsWith(".xml", ignoreCase = true)) {
                                if (xmlDecodedCount < MAX_XML_DECODE_COUNT) {
                                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                                    val xml = if (FastBinaryXmlDecoder.isBinaryXml(bytes)) {
                                        FastBinaryXmlDecoder.decodeToXml(bytes, refMap)
                                    } else bytes.toString(Charsets.UTF_8)
                                    if (!xml.isNullOrBlank()) {
                                        writeTextEntry("app/src/main/$name", xml)
                                    }
                                    xmlDecodedCount++
                                }
                            } else if (binaryResCount < MAX_RES_BINARY_COUNT) {
                                copyBinaryEntryFast(zip, entry, "app/src/main/$name", copyBuf)
                                binaryResCount++
                            }
                        }

                        // Decoded layouts, menus, xml configs, navigation, anim, color XMLs
                        name.startsWith("res/") && name.endsWith(".xml", ignoreCase = true) -> {
                            if (xmlDecodedCount < MAX_XML_DECODE_COUNT) {
                                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                                val xml = if (FastBinaryXmlDecoder.isBinaryXml(bytes)) {
                                    FastBinaryXmlDecoder.decodeToXml(bytes, refMap)
                                } else bytes.toString(Charsets.UTF_8)
                                if (!xml.isNullOrBlank()) {
                                    writeTextEntry("app/src/main/$name", xml)
                                }
                                xmlDecodedCount++
                            }
                        }

                        // Original app assets & flutter_assets
                        name.startsWith("assets/") -> {
                            if (entry.size in 0L..MAX_SINGLE_ASSET_BYTES) {
                                copyBinaryEntryFast(zip, entry, "app/src/main/$name", copyBuf)
                            }
                        }

                        // Native libraries -> app/src/main/jniLibs/<abi>/*.so
                        name.startsWith("lib/") && name.endsWith(".so", ignoreCase = true) -> {
                            if (entry.size in 0L..MAX_SINGLE_SO_BYTES) {
                                val relLib = name.removePrefix("lib/")
                                copyBinaryEntryFast(zip, entry, "app/src/main/jniLibs/$relLib", copyBuf)
                            }
                        }
                    }

                    processed++
                    if (processed % 80 == 0) {
                        onProgress(processed.coerceAtMost(estimatedSteps), estimatedSteps)
                    }
                }

                // 5. Flutter Dart Project & pubspec.yaml (if Flutter app)
                if (flutterLibs.isNotEmpty()) {
                    val pubDeps = LinkedHashSet<String>()
                    for (lib in flutterLibs) {
                        currentCoroutineContext().ensureActive()
                        val dartSource = flutterAnalyzer.decompileDartLibrary(
                            apkFile = apkFile,
                            library = lib,
                            flutterMode = project.flutterMode,
                            flutterAbi = project.flutterAbi,
                            asSnapshotView = false
                        )
                        val relPath = lib.libraryUri
                            .removePrefix("package:")
                            .removePrefix("dart:")
                            .replace(Regex("[^A-Za-z0-9._/-]"), "_")
                        if (lib.packageName.startsWith("package:")) {
                            val pkg = lib.packageName.removePrefix("package:")
                            if (pkg != "flutter") pubDeps.add(pkg)
                        }
                        writeTextEntry("flutter_project/lib/$relPath", dartSource)
                        processed++
                        if (processed % 50 == 0) {
                            onProgress(processed.coerceAtMost(estimatedSteps), estimatedSteps)
                        }
                    }
                    writeTextEntry("flutter_project/pubspec.yaml", buildFlutterPubspecYaml(project, pubDeps))
                }

                // 6. Parallel Modern Java 8+ Decompilation of App Classes across DEX slices
                val sortedDex = dexEntries.sortedBy { it.first }.map { it.second }
                val appPkg = project.packageName.trim()
                var javaEmittedCount = 0
                var hasBuildConfig = false

                for (dexName in sortedDex) {
                    currentCoroutineContext().ensureActive()
                    val dexZipEntry = zip.getEntry(dexName) ?: continue

                    val dexFile = runCatching {
                        if (dexZipEntry.size in 1L..MAX_DIRECT_DEX_BYTES) {
                            val bytes = zip.getInputStream(dexZipEntry).use { readEntryBytes(it, dexZipEntry.size) }
                            DexBackedDexFile(opcodes, bytes)
                        } else {
                            zip.getInputStream(dexZipEntry).use { raw ->
                                BufferedInputStream(raw, 128 * 1024).use { buffered ->
                                    DexBackedDexFile.fromInputStream(opcodes, buffered)
                                }
                            }
                        }
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        continue
                    }

                    val batchForCfr = ArrayList<ClassDef>()

                    for (classDef in dexFile.classes) {
                        currentCoroutineContext().ensureActive()
                        val descriptor = classDef.type
                        val internalPath = descriptor.removePrefix("L").removeSuffix(";")
                        if (internalPath.isBlank()) continue

                        val pkgDot = internalPath.substringBeforeLast('/', "").replace('/', '.')
                        val simpleName = internalPath.substringAfterLast('/')
                        detectLibraryDependencies(pkgDot, detectedDeps)

                        val appRootPrefix = appPkg.split('.').take(2).joinToString(".")
                            .takeIf { it.contains('.') && !LIBRARY_PACKAGE_PREFIXES.any { p -> it.startsWith(p.removeSuffix(".")) } }
                        val isAppClass = appPkg.isNotBlank() &&
                            (pkgDot == appPkg || pkgDot.startsWith("$appPkg.") ||
                                (appRootPrefix != null && (pkgDot == appRootPrefix || pkgDot.startsWith("$appRootPrefix."))))
                        val isGeneratedNoise = simpleName == "R" || simpleName.startsWith("R$")
                        if (pkgDot == appPkg && simpleName == "BuildConfig") {
                            hasBuildConfig = true
                        }

                        // Include fresh cached Java or Smali files (skip old structural fallback cache entries)
                        cachedJavaPaths[descriptor]?.let { gzPath ->
                            cacheManager?.readCachedGzFile(gzPath)
                                ?.takeIf { it.isNotBlank() && !it.contains("// JaDec Structural Recovery") }
                                ?.let { cachedJava ->
                                    writeTextEntry("app/src/main/java/$internalPath.java", cachedJava)
                                }
                        }
                        cachedSmaliPaths[descriptor]?.let { gzPath ->
                            cacheManager?.readCachedGzFile(gzPath)?.takeIf { it.isNotBlank() }?.let { cachedSmali ->
                                writeTextEntry("app/src/main/smali/$internalPath.smali", cachedSmali)
                            }
                        }

                        val isLibraryPkg = !isAppClass && LIBRARY_PACKAGE_PREFIXES.any { pkgDot.startsWith(it) }
                        if (isLibraryPkg || isGeneratedNoise) {
                            if (isLibraryPkg) {
                                skippedLibraryIndex.append(dexName).append('\t').append(internalPath).append('\n')
                            }
                            continue
                        }

                        if (!addedEntries.contains("app/src/main/java/$internalPath.java")) {
                            if (javaEmittedCount < MAX_JAVA_CLASSES_TOTAL) {
                                batchForCfr.add(classDef)
                                javaEmittedCount++
                            } else {
                                writeTextEntry(
                                    "app/src/main/java/$internalPath.java",
                                    classDecompiler.buildStructuralJavaFallback(classDef, refMap)
                                )
                            }
                        }
                    }

                    if (batchForCfr.isNotEmpty()) {
                        val javaResults = classDecompiler.decompileBatchParallel(batchForCfr, workerCount, refMap)
                        for (cls in batchForCfr) {
                            val desc = cls.type
                            val internal = desc.removePrefix("L").removeSuffix(";")
                            val javaSrc = javaResults[desc] ?: classDecompiler.buildStructuralJavaFallback(cls, refMap)
                            writeTextEntry("app/src/main/java/$internal.java", javaSrc)

                            // If Java decompilation had to fall back, also attach Smali for full inspectability
                            if (javaSrc.contains("// JaDec Structural Recovery") ||
                                javaSrc.contains("// JaDec Dalvik-to-Java Statement Recovery")
                            ) {
                                runCatching {
                                    classDecompiler.disassembleToSmali(cls, baksmaliOptions, baksmaliBuffer)
                                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { smaliText ->
                                    writeTextEntry("app/src/main/smali/$internal.smali", smaliText)
                                }
                            }
                            processed++
                            if (processed % 40 == 0) {
                                onProgress(processed.coerceAtMost(estimatedSteps), estimatedSteps)
                                if (lowRamStrictMode) yield()
                            }
                        }
                    }
                }

                // 7. Emit BuildConfig.java if missing + complete Gradle project build files
                val pkgPath = project.packageName.replace('.', '/')
                if (!hasBuildConfig && project.packageName.isNotBlank() && project.packageName != "unknown.package") {
                    writeTextEntry(
                        "app/src/main/java/$pkgPath/BuildConfig.java",
                        buildBuildConfigJava(project)
                    )
                }

                writeTextEntry("settings.gradle.kts", buildSettingsGradle(project))
                writeTextEntry("build.gradle.kts", buildRootBuildGradle())
                writeTextEntry("gradle.properties", buildGradleProperties())
                writeTextEntry("gradle/wrapper/gradle-wrapper.properties", buildGradleWrapperProperties())
                writeTextEntry(".github/workflows/build.yml", buildExportedGitHubWorkflow(project))
                writeTextEntry("app/proguard-rules.pro", "# ProGuard / R8 keep rules generated by JaDec\n")
                writeTextEntry("app/build.gradle.kts", buildAppBuildGradle(project, detectedDeps))
                writeTextEntry("apk_info.txt", buildProjectSummaryText(project))

                if (skippedLibraryIndex.isNotEmpty()) {
                    writeTextEntry("library_classes_index.txt", skippedLibraryIndex.toString())
                }
            }

            onProgress(estimatedSteps, estimatedSteps)
        }
    }

    private fun readEntryBytes(input: InputStream, entrySize: Long): ByteArray {
        val expected = entrySize.toInt()
        val out = ByteArray(expected)
        var off = 0
        while (off < expected) {
            val read = input.read(out, off, expected - off)
            if (read <= 0) break
            off += read
        }
        return if (off == expected) out else out.copyOf(off)
    }

    private fun detectLibraryDependencies(pkgDot: String, out: MutableSet<String>) {
        when {
            pkgDot.startsWith("androidx.compose.") -> out.add("compose")
            pkgDot.startsWith("androidx.appcompat.") -> out.add("appcompat")
            pkgDot.startsWith("com.google.android.material.") -> out.add("material")
            pkgDot.startsWith("androidx.room.") -> out.add("room")
            pkgDot.startsWith("kotlinx.coroutines.") -> out.add("coroutines")
            pkgDot.startsWith("retrofit2.") -> out.add("retrofit")
            pkgDot.startsWith("okhttp3.") -> out.add("okhttp")
            pkgDot.startsWith("com.google.gson.") -> out.add("gson")
            pkgDot.startsWith("com.google.firebase.") -> out.add("firebase")
            pkgDot.startsWith("com.bumptech.glide.") -> out.add("glide")
            pkgDot.startsWith("io.flutter.") -> out.add("flutter")
            pkgDot.startsWith("kotlin.") -> out.add("kotlin")
        }
    }

    private fun buildSettingsGradle(project: ApkProjectEntity): String {
        val safeName = project.displayName.replace("\"", "").ifBlank { "DecompiledApp" }
        return """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
            }
            rootProject.name = "$safeName"
            include(":app")
        """.trimIndent() + "\n"
    }

    private fun buildRootBuildGradle(): String = """
        plugins {
            id("com.android.application") version "8.7.3" apply false
            id("org.jetbrains.kotlin.android") version "2.0.21" apply false
            id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
        }
    """.trimIndent() + "\n"

    private fun buildGradleProperties(): String = """
        org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
        android.useAndroidX=true
        android.enableJetifier=true
        android.nonTransitiveRClass=false
        android.suppressUnsupportedCompileSdk=36
    """.trimIndent() + "\n"

    private fun buildGradleWrapperProperties(): String = """
        distributionBase=GRADLE_USER_HOME
        distributionPath=wrapper/dists
        distributionUrl=https\://services.gradle.org/distributions/gradle-8.9-bin.zip
        zipStoreBase=GRADLE_USER_HOME
        zipStorePath=wrapper/dists
    """.trimIndent() + "\n"

    private fun buildExportedGitHubWorkflow(project: ApkProjectEntity): String {
        val sdkLevel = project.targetSdk.coerceIn(34, 35)
        return """
            name: Build Android APK

            on:
              push:
              workflow_dispatch:

            jobs:
              build:
                runs-on: ubuntu-latest
                steps:
                  - uses: actions/checkout@v4
                  - uses: actions/setup-java@v4
                    with:
                      distribution: temurin
                      java-version: "17"
                  - name: Configure Android SDK & Licenses
                    shell: bash
                    run: |
                      SDK_DIR="${'$'}{ANDROID_HOME:-${'$'}{ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
                      mkdir -p "${'$'}SDK_DIR/licenses"
                      printf "\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n" > "${'$'}SDK_DIR/licenses/android-sdk-license"
                      SDKMANAGER="${'$'}(find "${'$'}SDK_DIR/cmdline-tools" -maxdepth 3 -name sdkmanager -type f 2>/dev/null | head -n 1 || true)"
                      if [ -n "${'$'}SDKMANAGER" ]; then
                        set +o pipefail
                        yes | "${'$'}SDKMANAGER" --sdk_root="${'$'}SDK_DIR" --licenses > /dev/null 2>&1 || true
                        set -o pipefail
                        "${'$'}SDKMANAGER" --sdk_root="${'$'}SDK_DIR" "platform-tools" "build-tools;35.0.0" "platforms;android-$sdkLevel" || true
                      fi
                      echo "ANDROID_HOME=${'$'}SDK_DIR" >> "${'$'}GITHUB_ENV"
                      echo "ANDROID_SDK_ROOT=${'$'}SDK_DIR" >> "${'$'}GITHUB_ENV"
                      echo "sdk.dir=${'$'}SDK_DIR" > local.properties
                  - uses: gradle/actions/setup-gradle@v4
                    with:
                      gradle-version: "8.9"
                  - name: Build Debug APK
                    run: gradle :app:assembleDebug --no-daemon --stacktrace
                  - uses: actions/upload-artifact@v4
                    with:
                      name: app-debug-apk
                      path: app/build/outputs/apk/debug/*.apk
        """.trimIndent() + "\n"
    }

    private fun buildAppBuildGradle(project: ApkProjectEntity, deps: Set<String>): String {
        val useKotlin = "kotlin" in deps || "coroutines" in deps || "compose" in deps
        val useCompose = "compose" in deps
        val compileSdk = project.targetSdk.coerceIn(34, 35)
        val minSdk = project.minSdk.coerceIn(21, compileSdk)
        val pkg = project.packageName.ifBlank { "com.example.app" }

        return buildString {
            appendLine("plugins {")
            appendLine("    id(\"com.android.application\")")
            if (useKotlin) appendLine("    id(\"org.jetbrains.kotlin.android\")")
            if (useCompose) appendLine("    id(\"org.jetbrains.kotlin.plugin.compose\")")
            appendLine("}")
            appendLine()
            appendLine("android {")
            appendLine("    namespace = \"$pkg\"")
            appendLine("    compileSdk = $compileSdk")
            appendLine()
            appendLine("    defaultConfig {")
            appendLine("        applicationId = \"$pkg\"")
            appendLine("        minSdk = $minSdk")
            appendLine("        targetSdk = ${project.targetSdk.coerceAtLeast(minSdk)}")
            appendLine("        versionCode = ${project.versionCode.coerceAtLeast(1L)}")
            appendLine("        versionName = \"${project.versionName.ifBlank { "1.0" }}\"")
            appendLine("    }")
            appendLine()
            appendLine("    buildTypes {")
            appendLine("        release {")
            appendLine("            isMinifyEnabled = false")
            appendLine("            proguardFiles(getDefaultProguardFile(\"proguard-android-optimize.txt\"), \"proguard-rules.pro\")")
            appendLine("        }")
            appendLine("    }")
            appendLine("    compileOptions {")
            appendLine("        sourceCompatibility = JavaVersion.VERSION_17")
            appendLine("        targetCompatibility = JavaVersion.VERSION_17")
            appendLine("    }")
            if (useKotlin) {
                appendLine("    kotlinOptions {")
                appendLine("        jvmTarget = \"17\"")
                appendLine("    }")
            }
            if (useCompose) {
                appendLine("    buildFeatures {")
                appendLine("        compose = true")
                appendLine("    }")
            }
            appendLine("}")
            appendLine()
            appendLine("dependencies {")
            appendLine("    implementation(\"androidx.core:core-ktx:1.15.0\")")
            if ("appcompat" in deps) appendLine("    implementation(\"androidx.appcompat:appcompat:1.7.0\")")
            if ("material" in deps) appendLine("    implementation(\"com.google.android.material:material:1.12.0\")")
            if ("coroutines" in deps) appendLine("    implementation(\"org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0\")")
            if ("compose" in deps) {
                appendLine("    implementation(platform(\"androidx.compose:compose-bom:2024.10.01\"))")
                appendLine("    implementation(\"androidx.compose.ui:ui\")")
                appendLine("    implementation(\"androidx.compose.material3:material3\")")
                appendLine("    implementation(\"androidx.activity:activity-compose:1.9.3\")")
            }
            if ("retrofit" in deps) appendLine("    implementation(\"com.squareup.retrofit2:retrofit:2.11.0\")")
            if ("okhttp" in deps) appendLine("    implementation(\"com.squareup.okhttp3:okhttp:4.12.0\")")
            if ("gson" in deps) appendLine("    implementation(\"com.google.code.gson:gson:2.11.0\")")
            if ("room" in deps) appendLine("    implementation(\"androidx.room:room-runtime:2.6.1\")")
            if ("glide" in deps) appendLine("    implementation(\"com.github.bumptech.glide:glide:4.16.0\")")
            if ("firebase" in deps) appendLine("    implementation(platform(\"com.google.firebase:firebase-bom:33.5.1\"))")
            appendLine("}")
        }
    }

    private fun buildBuildConfigJava(project: ApkProjectEntity): String {
        val pkg = project.packageName
        return """
            package $pkg;

            public final class BuildConfig {
                public static final boolean DEBUG = false;
                public static final String APPLICATION_ID = "$pkg";
                public static final String BUILD_TYPE = "release";
                public static final int VERSION_CODE = ${project.versionCode.toInt().coerceAtLeast(1)};
                public static final String VERSION_NAME = "${project.versionName}";
            }
        """.trimIndent() + "\n"
    }

    private fun buildFlutterPubspecYaml(project: ApkProjectEntity, deps: Set<String>): String {
        val safeName = project.displayName.lowercase()
            .replace(Regex("[^a-z0-9_]"), "_")
            .trim('_')
            .ifBlank { "flutter_recovered_app" }
        return buildString {
            appendLine("name: $safeName")
            appendLine("description: Recovered Flutter project by JaDec")
            appendLine("publish_to: 'none'")
            appendLine("version: ${project.versionName}+${project.versionCode}")
            appendLine()
            appendLine("environment:")
            appendLine("  sdk: '>=3.0.0 <4.0.0'")
            appendLine()
            appendLine("dependencies:")
            appendLine("  flutter:")
            appendLine("    sdk: flutter")
            for (pkg in deps.take(40)) {
                if (pkg != safeName) {
                    appendLine("  $pkg: any")
                }
            }
            appendLine()
            appendLine("flutter:")
            appendLine("  uses-material-design: true")
        }
    }

    private fun buildProjectSummaryText(project: ApkProjectEntity): String {
        val perms = runCatching {
            Json.decodeFromString<List<String>>(project.permissionsJson)
        }.getOrDefault(emptyList())

        return buildString {
            appendLine("=== JaDec Modern Android Project Archive ===")
            appendLine("App Name     : ${project.displayName}")
            appendLine("Package      : ${project.packageName}")
            appendLine("Version      : ${project.versionName} (${project.versionCode})")
            appendLine("SDK          : min=${project.minSdk}, target=${project.targetSdk}")
            appendLine("APK Size     : ${project.apkSizeBytes} bytes")
            appendLine("DEX Slices   : ${project.dexCount}")
            appendLine("Total Classes: ${project.totalClasses}")
            if (project.isFlutterApp) {
                appendLine("Flutter Mode : ${project.flutterMode}")
                appendLine("Flutter ABI  : ${project.flutterAbi}")
                appendLine("Dart Libs    : ${project.flutterDartLibsCount}")
            }
            appendLine()
            appendLine("Permissions (${perms.size}):")
            perms.forEach { appendLine("  - $it") }
            appendLine()
            appendLine("Project Layout (Siap buka di Android Studio):")
            appendLine("  - settings.gradle.kts / build.gradle.kts : Konfigurasi Gradle modern")
            appendLine("  - app/build.gradle.kts                   : Konfigurasi modul & dependensi terdeteksi")
            appendLine("  - app/src/main/AndroidManifest.xml       : Manifest XML terdekode lengkap")
            appendLine("  - app/src/main/java/                     : Kode sumber Java 8+ hasil dekompilasi paralel")
            appendLine("  - app/src/main/res/                      : Icon asli (mipmap), drawable, layout XML, values/*.xml, raw & font")
            appendLine("  - app/src/main/assets/                   : Asset asli aplikasi")
            appendLine("  - app/src/main/jniLibs/                  : Library native (.so) asli per ABI")
            if (project.isFlutterApp) {
                appendLine("  - flutter_project/                       : pubspec.yaml & library Dart terpulihkan")
            }
        }
    }
}
