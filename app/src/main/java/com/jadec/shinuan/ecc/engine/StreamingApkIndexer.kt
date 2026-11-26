package com.jadec.shinuan.ecc.engine

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.jadec.shinuan.ecc.data.db.ApkProjectDao
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.data.db.ApkResourceDao
import com.jadec.shinuan.ecc.data.db.ApkResourceEntity
import com.jadec.shinuan.ecc.data.db.DexClassDao
import com.jadec.shinuan.ecc.data.db.DexClassEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.dongliu.apk.parser.ApkFile
import java.io.BufferedInputStream
import java.util.zip.ZipFile

sealed interface IndexingProgress {
    data object Idle : IndexingProgress
    data class CopyingApk(val displayName: String, val copiedBytes: Long, val totalBytes: Long?) : IndexingProgress
    data class ReadingMetadata(val displayName: String) : IndexingProgress
    data class ScanningDex(
        val displayName: String,
        val currentDex: Int,
        val totalDex: Int,
        val dexName: String,
        val classesIndexed: Int
    ) : IndexingProgress
    data class ScanningFlutter(
        val displayName: String,
        val buildMode: String,
        val entryPath: String
    ) : IndexingProgress
    data class ExportingZip(
        val displayName: String,
        val zipName: String,
        val current: Int,
        val total: Int
    ) : IndexingProgress
    data class Completed(val projectId: String) : IndexingProgress
    data class Failed(val message: String) : IndexingProgress
}

class StreamingApkIndexer(
    private val projectDao: ApkProjectDao,
    private val dexClassDao: DexClassDao,
    private val resourceDao: ApkResourceDao,
    private val flutterAnalyzer: FlutterSnapshotAnalyzer
) {
    companion object {
        private val DEX_NAME_REGEX = Regex("^classes(\\d*)\\.dex$")
        private const val CLASS_BATCH_SIZE = 2500
        private const val RESOURCE_BATCH_SIZE = 1500
        private const val LARGE_APK_METADATA_THRESHOLD = 25L * 1024L * 1024L
        private const val MAX_DIRECT_DEX_BYTES = 64L * 1024L * 1024L
    }

    suspend fun indexApk(
        handle: ImportedApkHandle,
        onProgress: (IndexingProgress) -> Unit
    ): ApkProjectEntity = withContext(Dispatchers.IO) {
        val apkFile = handle.apkFile
        if (!apkFile.exists()) {
            throw InvalidApkException("File APK tidak ditemukan di penyimpanan.")
        }
        if (apkFile.length() > StreamingApkImporter.MAX_APK_BYTES) {
            throw ApkTooLargeException(apkFile.length())
        }

        onProgress(IndexingProgress.ReadingMetadata(handle.displayName))
        currentCoroutineContext().ensureActive()

        var packageName = "unknown.package"
        var displayName = handle.displayName
        var versionName = "1.0"
        var versionCode = 1L
        var minSdk = 21
        var targetSdk = 34
        var permissions: List<String> = emptyList()

        dexClassDao.deleteByProject(handle.projectId)
        resourceDao.deleteByProject(handle.projectId)

        var totalClasses = 0
        var dexEntries: List<String> = emptyList()
        var flutterInfo = FlutterDetectionInfo(false, "", "", null)
        var flutterLibsCount = 0

        ZipFile(apkFile).use { zip ->
            // Fast zero-DOM manifest metadata + optional lightweight ARSC label extraction (< 20 ms)
            val manifestEntry = zip.getEntry("AndroidManifest.xml")
            val manifestBytes = if (manifestEntry != null) {
                runCatching { zip.getInputStream(manifestEntry).use { it.readBytes() } }.getOrNull()
            } else null

            var fastMeta = if (manifestBytes != null) {
                FastBinaryXmlDecoder.extractManifestMetadata(manifestBytes)
            } else null

            if (manifestBytes != null && (fastMeta == null || fastMeta.label.isNullOrBlank())) {
                val arscEntry = zip.getEntry("resources.arsc")
                if (arscEntry != null && arscEntry.size in 1L..35L * 1024L * 1024L) {
                    val arscTable = runCatching {
                        val arscBytes = zip.getInputStream(arscEntry).use { it.readBytes() }
                        FastArscDecoder.parse(arscBytes)
                    }.getOrNull()
                    if (arscTable != null) {
                        fastMeta = FastBinaryXmlDecoder.extractManifestMetadata(manifestBytes, arscTable)
                    }
                }
            }

            if (fastMeta != null) {
                packageName = fastMeta.packageName.ifBlank { packageName }
                displayName = fastMeta.label?.takeIf { it.isNotBlank() } ?: displayName
                versionName = fastMeta.versionName?.takeIf { it.isNotBlank() } ?: versionName
                versionCode = fastMeta.versionCode ?: 1L
                minSdk = fastMeta.minSdk ?: minSdk
                targetSdk = fastMeta.targetSdk ?: targetSdk
                permissions = fastMeta.permissions
            }

            // Fallback to ApkFile only on <= 25 MB APKs when FastArscDecoder did not resolve label
            if (apkFile.length() <= LARGE_APK_METADATA_THRESHOLD &&
                (fastMeta == null || fastMeta.label.isNullOrBlank())
            ) {
                runCatching {
                    ApkFile(apkFile).use { parser ->
                        val meta = parser.apkMeta
                        packageName = meta.packageName?.takeIf { it.isNotBlank() } ?: packageName
                        displayName = meta.label?.takeIf { it.isNotBlank() } ?: displayName
                        versionName = meta.versionName?.takeIf { it.isNotBlank() } ?: versionName
                        versionCode = meta.versionCode ?: versionCode
                        minSdk = meta.minSdkVersion?.toIntOrNull() ?: minSdk
                        targetSdk = meta.targetSdkVersion?.toIntOrNull() ?: targetSdk
                        if (permissions.isEmpty()) {
                            permissions = meta.usesPermissions ?: emptyList()
                        }
                    }
                }
            }

            flutterInfo = flutterAnalyzer.detectFlutter(zip)

            val foundDex = ArrayList<Pair<Int, String>>()
            val resourceBatch = ArrayList<ApkResourceEntity>(RESOURCE_BATCH_SIZE)

            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                val entry = entries.nextElement()
                if (entry.isDirectory) continue

                val name = entry.name
                val dexMatch = DEX_NAME_REGEX.matchEntire(name)
                if (dexMatch != null) {
                    val order = dexMatch.groupValues[1].toIntOrNull() ?: 1
                    foundDex.add(order to name)
                    continue
                }

                val category = classifyEntry(name)
                if (category != null) {
                    resourceBatch.add(
                        ApkResourceEntity(
                            projectId = handle.projectId,
                            entryPath = name,
                            category = category,
                            uncompressedSize = entry.size.coerceAtLeast(0L)
                        )
                    )
                    if (resourceBatch.size >= RESOURCE_BATCH_SIZE) {
                        resourceDao.insertResources(resourceBatch)
                        resourceBatch.clear()
                    }
                }
            }

            if (resourceBatch.isNotEmpty()) {
                resourceDao.insertResources(resourceBatch)
                resourceBatch.clear()
            }

            dexEntries = foundDex.sortedBy { it.first }.map { it.second }

            val initialProject = ApkProjectEntity(
                id = handle.projectId,
                displayName = displayName,
                packageName = packageName,
                versionName = versionName,
                versionCode = versionCode,
                minSdk = minSdk,
                targetSdk = targetSdk,
                apkPath = apkFile.absolutePath,
                isInstalledSource = handle.isInstalledSource,
                apkSizeBytes = handle.sizeBytes,
                dexCount = dexEntries.size,
                totalClasses = 0,
                isFlutterApp = flutterInfo.isFlutterApp,
                flutterMode = flutterInfo.buildMode,
                flutterAbi = flutterInfo.primaryAbi,
                flutterDartLibsCount = 0,
                permissionsJson = Json.encodeToString(permissions),
                indexingComplete = false,
                lastOpenedAt = System.currentTimeMillis()
            )
            projectDao.upsertProject(initialProject)

            // Sequential DEX Slice Indexing with exact-sized array loading & 2500-row SQLite batches
            val opcodes = Opcodes.getDefault()
            dexEntries.forEachIndexed { index, dexName ->
                currentCoroutineContext().ensureActive()
                val zipEntry = zip.getEntry(dexName) ?: return@forEachIndexed

                onProgress(
                    IndexingProgress.ScanningDex(
                        displayName = displayName,
                        currentDex = index + 1,
                        totalDex = dexEntries.size,
                        dexName = dexName,
                        classesIndexed = totalClasses
                    )
                )

                val sliceResult = runCatching {
                    val dexFile = if (zipEntry.size in 1L..MAX_DIRECT_DEX_BYTES) {
                        val expected = zipEntry.size.toInt()
                        val bytes = ByteArray(expected)
                        zip.getInputStream(zipEntry).use { input ->
                            var off = 0
                            while (off < expected) {
                                val read = input.read(bytes, off, expected - off)
                                if (read <= 0) break
                                off += read
                            }
                            if (off == expected) {
                                DexBackedDexFile(opcodes, bytes)
                            } else {
                                DexBackedDexFile(opcodes, bytes.copyOf(off))
                            }
                        }
                    } else {
                        zip.getInputStream(zipEntry).use { rawStream ->
                            BufferedInputStream(rawStream, 128 * 1024).use { buffered ->
                                DexBackedDexFile.fromInputStream(opcodes, buffered)
                            }
                        }
                    }

                    val classBatch = ArrayList<DexClassEntity>(CLASS_BATCH_SIZE)
                    for (classDef in dexFile.classes) {
                        currentCoroutineContext().ensureActive()
                        val descriptor = classDef.type
                        val (pkgPath, simpleName) = parseDescriptor(descriptor)
                        classBatch.add(
                            DexClassEntity(
                                projectId = handle.projectId,
                                descriptor = descriptor,
                                className = simpleName,
                                packagePath = pkgPath,
                                dexEntryName = dexName,
                                accessFlags = classDef.accessFlags,
                                methodCount = classDef.methods.count(),
                                fieldCount = classDef.fields.count()
                            )
                        )
                        totalClasses++

                        if (classBatch.size >= CLASS_BATCH_SIZE) {
                            dexClassDao.insertClasses(classBatch)
                            classBatch.clear()
                            onProgress(
                                IndexingProgress.ScanningDex(
                                    displayName = displayName,
                                    currentDex = index + 1,
                                    totalDex = dexEntries.size,
                                    dexName = dexName,
                                    classesIndexed = totalClasses
                                )
                            )
                        }
                    }

                    if (classBatch.isNotEmpty()) {
                        dexClassDao.insertClasses(classBatch)
                        classBatch.clear()
                    }
                }
                val err = sliceResult.exceptionOrNull()
                if (err is kotlinx.coroutines.CancellationException) throw err
            }

            // Streaming Flutter AOT/JIT Snapshot Indexing (if Flutter app)
            val snapshotPath = flutterInfo.snapshotEntryPath
            if (flutterInfo.isFlutterApp && snapshotPath != null) {
                currentCoroutineContext().ensureActive()
                onProgress(
                    IndexingProgress.ScanningFlutter(
                        displayName = displayName,
                        buildMode = flutterInfo.buildMode,
                        entryPath = snapshotPath
                    )
                )
                flutterLibsCount = flutterAnalyzer.indexFlutterSnapshot(
                    projectId = handle.projectId,
                    zip = zip,
                    entryPath = snapshotPath
                )
            }
        }

        val completedProject = ApkProjectEntity(
            id = handle.projectId,
            displayName = displayName,
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            apkPath = apkFile.absolutePath,
            isInstalledSource = handle.isInstalledSource,
            apkSizeBytes = handle.sizeBytes,
            dexCount = dexEntries.size,
            totalClasses = totalClasses,
            isFlutterApp = flutterInfo.isFlutterApp,
            flutterMode = flutterInfo.buildMode,
            flutterAbi = flutterInfo.primaryAbi,
            flutterDartLibsCount = flutterLibsCount,
            permissionsJson = Json.encodeToString(permissions),
            indexingComplete = true,
            lastOpenedAt = System.currentTimeMillis()
        )
        projectDao.upsertProject(completedProject)
        onProgress(IndexingProgress.Completed(completedProject.id))
        completedProject
    }

    private fun classifyEntry(name: String): String? {
        return when {
            name == "AndroidManifest.xml" -> "MANIFEST"
            name.startsWith("assets/flutter_assets/") -> "FLUTTER_ASSET"
            name.startsWith("res/mipmap") -> "ICON"
            name.startsWith("res/layout") && name.endsWith(".xml") -> "LAYOUT"
            name.startsWith("res/xml") && name.endsWith(".xml") -> "XML"
            name.startsWith("res/") && name.endsWith(".xml") -> "XML"
            name.startsWith("res/drawable") -> "DRAWABLE"
            name.startsWith("res/raw/") || name.startsWith("res/font/") -> "RAW_FONT"
            name.startsWith("lib/") && name.endsWith(".so") -> "NATIVE_LIB"
            name.startsWith("assets/") -> "ASSETS"
            else -> null
        }
    }

    private fun parseDescriptor(descriptor: String): Pair<String, String> {
        val trimmed = descriptor.removePrefix("L").removeSuffix(";")
        val lastSlash = trimmed.lastIndexOf('/')
        return if (lastSlash >= 0) {
            val pkg = trimmed.substring(0, lastSlash).replace('/', '.')
            val cls = trimmed.substring(lastSlash + 1)
            pkg to cls
        } else {
            "(default)" to trimmed
        }
    }
}
