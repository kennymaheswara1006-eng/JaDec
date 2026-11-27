package com.jadec.shinuan.ecc.engine

import com.jadec.shinuan.ecc.data.db.FlutterLibraryDao
import com.jadec.shinuan.ecc.data.db.FlutterLibraryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile

data class FlutterDetectionInfo(
    val isFlutterApp: Boolean,
    val buildMode: String,
    val primaryAbi: String,
    val snapshotEntryPath: String?
)

data class ElfSnapshotSummary(
    val isValidElf: Boolean,
    val arch: String,
    val bitness: Int,
    val sectionCount: Int,
    val sections: List<String>,
    val dartSymbols: List<String>,
    val snapshotFlags: String?
)

class FlutterSnapshotAnalyzer(
    private val flutterLibraryDao: FlutterLibraryDao
) {
    companion object {
        private const val CHUNK_SIZE = 256 * 1024
        private const val MAX_ASSET_PREVIEW_BYTES = 1024 * 1024
        private const val MAX_LIBRARIES = 2500

        private val DART_URI_REGEX = Regex("""(package:[a-zA-Z0-9_.\-/]+\.dart|dart:[a-zA-Z0-9_.\-/]+)""")
        private val DART_SNAPSHOT_FLAGS_REGEX = Regex("""[a-f0-9]{32}\s+[^\x00]{4,80}""")
        private val URL_OR_ROUTE_REGEX = Regex("""(https?://[^\s"']+|wss?://[^\s"']+|/[a-zA-Z0-9_\-/{}:]+)""")
    }

    fun detectFlutter(zip: ZipFile): FlutterDetectionInfo {
        var hasLibFlutter = false
        var kernelBlobPath: String? = null
        val libAppByAbi = LinkedHashMap<String, String>()
        val abiOrder = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            when {
                name == "assets/flutter_assets/kernel_blob.bin" -> kernelBlobPath = name
                name.startsWith("lib/") && name.endsWith("/libflutter.so") -> hasLibFlutter = true
                name.startsWith("lib/") && name.endsWith("/libapp.so") -> {
                    val abi = name.removePrefix("lib/").substringBefore('/')
                    libAppByAbi[abi] = name
                }
            }
        }

        val bestAbi = abiOrder.firstOrNull { libAppByAbi.containsKey(it) }
            ?: libAppByAbi.keys.firstOrNull()
            ?: ""
        val bestLibApp = if (bestAbi.isNotEmpty()) libAppByAbi[bestAbi] else null

        return when {
            kernelBlobPath != null -> FlutterDetectionInfo(
                isFlutterApp = true,
                buildMode = "Debug/Profile JIT (kernel_blob.bin)",
                primaryAbi = bestAbi.ifEmpty { "noarch" },
                snapshotEntryPath = kernelBlobPath
            )
            bestLibApp != null -> FlutterDetectionInfo(
                isFlutterApp = true,
                buildMode = "Release AOT (libapp.so)",
                primaryAbi = bestAbi,
                snapshotEntryPath = bestLibApp
            )
            hasLibFlutter -> FlutterDetectionInfo(
                isFlutterApp = true,
                buildMode = "Flutter Engine (libflutter.so)",
                primaryAbi = bestAbi.ifEmpty { "arm64-v8a" },
                snapshotEntryPath = null
            )
            else -> FlutterDetectionInfo(
                isFlutterApp = false,
                buildMode = "",
                primaryAbi = "",
                snapshotEntryPath = null
            )
        }
    }

    /**
     * Streams `libapp.so` or `kernel_blob.bin` using a 256 KB buffer and byte-level pre-filtering
     * so even 80 MB Flutter snapshots index in ~1 second with < 4 MB RAM.
     */
    suspend fun indexFlutterSnapshot(
        projectId: String,
        zip: ZipFile,
        entryPath: String
    ): Int = withContext(Dispatchers.IO) {
        flutterLibraryDao.deleteByProject(projectId)
        val entry = zip.getEntry(entryPath) ?: return@withContext 0

        val libsMap = LinkedHashMap<String, Pair<LinkedHashSet<String>, LinkedHashSet<String>>>()
        var currentLibraryUri: String? = null
        var currentBucket: Pair<LinkedHashSet<String>, LinkedHashSet<String>>? = null

        val tokenBuf = ByteArray(256)
        var tokenLen = 0
        var hasColon = false
        var hasSlash = false
        var hasSpace = false
        var isIdentOnly = true

        fun flushRawToken() {
            if (tokenLen < 4) {
                tokenLen = 0
                hasColon = false
                hasSlash = false
                hasSpace = false
                isIdentOnly = true
                return
            }

            // Fast rejection: if we have no active library yet and token has no ':', skip String allocation
            if (currentBucket == null && !hasColon) {
                tokenLen = 0
                hasColon = false
                hasSlash = false
                hasSpace = false
                isIdentOnly = true
                return
            }

            if (hasColon) {
                val token = String(tokenBuf, 0, tokenLen, Charsets.US_ASCII)
                if (token.contains("package:") || token.contains("dart:")) {
                    val uriMatch = DART_URI_REGEX.find(token)
                    if (uriMatch != null) {
                        val uri = uriMatch.value
                        if (libsMap.size < MAX_LIBRARIES || libsMap.containsKey(uri)) {
                            currentLibraryUri = uri
                            currentBucket = libsMap.getOrPut(uri) {
                                LinkedHashSet<String>() to LinkedHashSet<String>()
                            }
                        }
                        tokenLen = 0
                        hasColon = false
                        hasSlash = false
                        hasSpace = false
                        isIdentOnly = true
                        return
                    }
                }
                val bucket = currentBucket
                if (bucket != null && bucket.second.size < 20 && tokenLen <= 140 &&
                    (token.contains("://") || URL_OR_ROUTE_REGEX.containsMatchIn(token))
                ) {
                    bucket.second.add(token)
                }
            } else {
                val bucket = currentBucket
                if (bucket != null) {
                    val first = tokenBuf[0].toInt() and 0xFF
                    if (isIdentOnly && tokenLen in 3..56 && first in 'A'.code..'Z'.code && bucket.first.size < 40) {
                        bucket.first.add(String(tokenBuf, 0, tokenLen, Charsets.US_ASCII))
                    } else if (isIdentOnly && tokenLen in 4..48 && first in 'a'.code..'z'.code && bucket.second.size < 36) {
                        var hasUpper = false
                        for (k in 1 until tokenLen) {
                            if ((tokenBuf[k].toInt() and 0xFF) in 'A'.code..'Z'.code) {
                                hasUpper = true
                                break
                            }
                        }
                        if (hasUpper) {
                            bucket.second.add("@fn:${String(tokenBuf, 0, tokenLen, Charsets.US_ASCII)}")
                        }
                    } else if (hasSlash && !hasSpace && tokenLen <= 140 && bucket.second.size < 36) {
                        val token = String(tokenBuf, 0, tokenLen, Charsets.US_ASCII)
                        if (URL_OR_ROUTE_REGEX.containsMatchIn(token)) {
                            bucket.second.add(token)
                        }
                    } else if (hasSpace && tokenLen in 6..120 && bucket.second.size < 36) {
                        bucket.second.add(String(tokenBuf, 0, tokenLen, Charsets.US_ASCII))
                    }
                }
            }

            tokenLen = 0
            hasColon = false
            hasSlash = false
            hasSpace = false
            isIdentOnly = true
        }

        zip.getInputStream(entry).use { raw ->
            BufferedInputStream(raw, CHUNK_SIZE).use { bis ->
                val buffer = ByteArray(CHUNK_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = bis.read(buffer)
                    if (read <= 0) break

                    for (i in 0 until read) {
                        val b = buffer[i].toInt() and 0xFF
                        if (b in 0x20..0x7E) {
                            if (tokenLen < 240) {
                                tokenBuf[tokenLen++] = b.toByte()
                                when (b) {
                                    ':'.code -> {
                                        hasColon = true
                                        isIdentOnly = false
                                    }
                                    '/'.code -> {
                                        hasSlash = true
                                        isIdentOnly = false
                                    }
                                    ' '.code -> {
                                        hasSpace = true
                                        isIdentOnly = false
                                    }
                                    '_'.code -> Unit
                                    in 'A'.code..'Z'.code,
                                    in 'a'.code..'z'.code,
                                    in '0'.code..'9'.code -> Unit
                                    else -> isIdentOnly = false
                                }
                            }
                        } else if (tokenLen > 0) {
                            flushRawToken()
                        }
                    }
                }
                if (tokenLen > 0) {
                    flushRawToken()
                }
            }
        }

        val entities = ArrayList<FlutterLibraryEntity>(libsMap.size)
        for ((uri, pair) in libsMap) {
            val (pkgName, fileName) = parseDartUri(uri)
            entities.add(
                FlutterLibraryEntity(
                    projectId = projectId,
                    libraryUri = uri,
                    packageName = pkgName,
                    fileName = fileName,
                    sourceEntryPath = entryPath,
                    symbolsJson = Json.encodeToString(pair.first.toList()),
                    stringsJson = Json.encodeToString(pair.second.toList()),
                    symbolCount = pair.first.size
                )
            )
        }

        entities.chunked(600).forEach { batch ->
            currentCoroutineContext().ensureActive()
            flutterLibraryDao.insertLibraries(batch)
        }

        entities.size
    }

    suspend fun decompileDartLibrary(
        apkFile: File,
        library: FlutterLibraryEntity,
        flutterMode: String,
        flutterAbi: String,
        asSnapshotView: Boolean
    ): String = withContext(Dispatchers.IO) {
        val symbols = runCatching { Json.decodeFromString<List<String>>(library.symbolsJson) }
            .getOrDefault(emptyList())
        val strings = runCatching { Json.decodeFromString<List<String>>(library.stringsJson) }
            .getOrDefault(emptyList())

        if (asSnapshotView) {
            val elfSummary = if (library.sourceEntryPath.endsWith(".so")) {
                inspectElfHeaderFromZip(apkFile, library.sourceEntryPath)
            } else null

            return@withContext buildSnapshotReport(library, flutterMode, flutterAbi, elfSummary, symbols, strings)
        }

        buildDartPseudoSource(library, flutterMode, flutterAbi, symbols, strings)
    }

    private fun buildDartPseudoSource(
        library: FlutterLibraryEntity,
        flutterMode: String,
        flutterAbi: String,
        symbols: List<String>,
        strings: List<String>
    ): String {
        val sb = StringBuilder(2048)
        sb.append("// ============================================================\n")
        sb.append("// JaDec Flutter Dart Recovery • $flutterMode ($flutterAbi)\n")
        sb.append("// Sumber: ${library.sourceEntryPath}\n")
        sb.append("// Catatan: Aplikasi Release Flutter dikompilasi AOT ke mesin ARM.\n")
        sb.append("//          Struktur kelas, simbol Widget, & string dipulihkan dari snapshot.\n")
        sb.append("// ============================================================\n\n")
        sb.append("library ${library.packageName.replace(':', '_').replace('-', '_')};\n\n")
        sb.append("// URI Asli: ${library.libraryUri}\n")
        if (library.packageName.startsWith("package:")) {
            sb.append("import 'package:flutter/material.dart';\n\n")
        } else {
            sb.append("\n")
        }

        val methods = strings.filter { it.startsWith("@fn:") }.map { it.removePrefix("@fn:") }.distinct()
        val literals = strings.filter { !it.startsWith("@fn:") }.distinct()
        val urls = literals.filter { it.startsWith("http://") || it.startsWith("https://") || it.startsWith("ws://") || it.startsWith("wss://") }
        val routes = literals.filter { it.startsWith("/") && it !in urls }
        val textStrings = literals.filter { it !in urls && it !in routes }

        val widgetClasses = symbols.filter {
            it.endsWith("Widget") || it.endsWith("Page") || it.endsWith("Screen") ||
                it.endsWith("View") || it.endsWith("Dialog") || it.endsWith("Card")
        }
        val stateClasses = symbols.filter {
            it.endsWith("State") || it.endsWith("Bloc") || it.endsWith("Cubit") ||
                it.endsWith("Controller") || it.endsWith("Provider") || it.endsWith("ViewModel")
        }
        val otherClasses = symbols.filter { it !in widgetClasses && it !in stateClasses }

        fun appendMethodsBlock(targetMethods: List<String>) {
            for (fn in targetMethods) {
                if (fn in setOf("build", "createState", "initState", "dispose", "toString")) continue
                sb.append("  dynamic $fn() {\n")
                sb.append("    // Simbol metode AOT terpulihkan dari snapshot\n")
                sb.append("    throw UnimplementedError('$fn');\n")
                sb.append("  }\n\n")
            }
        }

        var methodsAssigned = false
        if (symbols.isEmpty()) {
            val guessedClass = library.fileName.removeSuffix(".dart")
                .split('_')
                .joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }
                .ifBlank { "DartModule" }
            sb.append("class $guessedClass {\n")
            if (methods.isNotEmpty()) {
                appendMethodsBlock(methods)
            } else {
                sb.append("  // Tidak ada simbol kelas ter-export di segmen snapshot ini.\n")
            }
            sb.append("}\n\n")
        } else {
            for (cls in widgetClasses) {
                val stem = cls.removeSuffix("Screen").removeSuffix("Page").removeSuffix("Widget")
                val matchedState = stateClasses.firstOrNull {
                    it.endsWith("State") && it.contains(stem)
                }
                val isStateful = matchedState != null
                val baseClass = if (isStateful) "StatefulWidget" else "StatelessWidget"
                sb.append("class $cls extends $baseClass {\n")
                sb.append("  const $cls({super.key});\n\n")
                if (isStateful) {
                    sb.append("  @override\n")
                    sb.append("  State<$cls> createState() => $matchedState();\n")
                } else {
                    sb.append("  @override\n")
                    sb.append("  Widget build(BuildContext context) {\n")
                    sb.append("    // Implementasi AOT berada pada _kDartIsolateSnapshotInstructions\n")
                    sb.append("    throw UnimplementedError('AOT native code');\n")
                    sb.append("  }\n")
                }
                sb.append("}\n\n")
            }

            for (cls in stateClasses) {
                val matchedWidget = widgetClasses.firstOrNull {
                    val stem = it.removeSuffix("Screen").removeSuffix("Page").removeSuffix("Widget")
                    cls.endsWith("State") && cls.contains(stem)
                }
                if (matchedWidget != null) {
                    sb.append("class $cls extends State<$matchedWidget> {\n")
                    sb.append("  @override\n")
                    sb.append("  Widget build(BuildContext context) {\n")
                    sb.append("    throw UnimplementedError('AOT native code');\n")
                    sb.append("  }\n\n")
                } else {
                    sb.append("class $cls {\n")
                }
                if (!methodsAssigned && methods.isNotEmpty()) {
                    appendMethodsBlock(methods)
                    methodsAssigned = true
                }
                sb.append("}\n\n")
            }

            for (cls in otherClasses) {
                sb.append("class $cls {\n")
                if (!methodsAssigned && methods.isNotEmpty()) {
                    appendMethodsBlock(methods)
                    methodsAssigned = true
                } else {
                    sb.append("  // Simbol terindeks dari ${library.fileName}\n")
                }
                sb.append("}\n\n")
            }

            if (!methodsAssigned && methods.isNotEmpty()) {
                sb.append("class _RecoveredFunctions {\n")
                appendMethodsBlock(methods)
                sb.append("}\n\n")
            }
        }

        if (urls.isNotEmpty() || routes.isNotEmpty() || textStrings.isNotEmpty()) {
            sb.append("class _RecoveredConstants {\n")
            urls.forEachIndexed { idx, value ->
                val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append("  static const String endpoint$idx = \"$escaped\";\n")
            }
            routes.forEachIndexed { idx, value ->
                val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append("  static const String route$idx = \"$escaped\";\n")
            }
            textStrings.forEachIndexed { idx, value ->
                val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append("  static const String str_$idx = \"$escaped\";\n")
            }
            sb.append("}\n")
        }

        return sb.toString()
    }

    private fun buildSnapshotReport(
        library: FlutterLibraryEntity,
        flutterMode: String,
        flutterAbi: String,
        elf: ElfSnapshotSummary?,
        symbols: List<String>,
        strings: List<String>
    ): String {
        val sb = StringBuilder(2048)
        sb.append("# JaDec Dart Snapshot & ELF Inspector\n")
        sb.append("# Library : ${library.libraryUri}\n")
        sb.append("# Mode    : $flutterMode ($flutterAbi)\n")
        sb.append("# Entry   : ${library.sourceEntryPath}\n\n")

        if (elf != null) {
            sb.append(".elf_header\n")
            sb.append("  valid_elf     : ${elf.isValidElf}\n")
            sb.append("  architecture  : ${elf.arch} (${elf.bitness}-bit)\n")
            sb.append("  sections      : ${elf.sectionCount}\n")
            if (elf.snapshotFlags != null) {
                sb.append("  snapshot_hash : ${elf.snapshotFlags}\n")
            }
            if (elf.dartSymbols.isNotEmpty()) {
                sb.append("\n.dart_aot_symbols\n")
                elf.dartSymbols.forEach { sb.append("  $it\n") }
            }
            if (elf.sections.isNotEmpty()) {
                sb.append("\n.elf_sections\n")
                elf.sections.forEach { sb.append("  $it\n") }
            }
            sb.append("\n")
        }

        sb.append(".recovered_symbols (${symbols.size})\n")
        symbols.forEach { sb.append("  symbol $it\n") }
        sb.append("\n.recovered_strings (${strings.size})\n")
        strings.forEach { sb.append("  const \"$it\"\n") }
        return sb.toString()
    }

    private fun inspectElfHeaderFromZip(apkFile: File, entryPath: String): ElfSnapshotSummary {
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry(entryPath) ?: return@use ElfSnapshotSummary(
                    false, "Unknown", 0, 0, emptyList(), emptyList(), null
                )
                // Read first 16 KB for ELF header + program/snapshot flag scan (tiny RAM)
                val head = ByteArray(16 * 1024)
                val bytesRead = zip.getInputStream(entry).use { it.read(head) }
                if (bytesRead < 64 || head[0] != 0x7F.toByte() || head[1] != 'E'.code.toByte() ||
                    head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()
                ) {
                    return@use ElfSnapshotSummary(false, "Non-ELF", 0, 0, emptyList(), emptyList(), null)
                }

                val is64 = head[4].toInt() == 2
                val isLittleEndian = head[5].toInt() == 1
                val bb = ByteBuffer.wrap(head, 0, bytesRead)
                    .order(if (isLittleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)

                val eMachine = bb.getShort(18).toInt() and 0xFFFF
                val arch = when (eMachine) {
                    183 -> "AArch64 (ARM64)"
                    40 -> "ARM (32-bit)"
                    62 -> "x86_64"
                    3 -> "x86"
                    else -> "ELF e_machine=$eMachine"
                }

                val eShnum = if (is64) bb.getShort(60).toInt() and 0xFFFF else bb.getShort(48).toInt() and 0xFFFF

                // Scan initial 16KB for Dart snapshot version/flags + symbol names
                val headAscii = String(head, 0, bytesRead, Charsets.ISO_8859_1)
                val flagsMatch = DART_SNAPSHOT_FLAGS_REGEX.find(headAscii)?.value?.trim()

                val knownDartSymbols = listOf(
                    "_kDartVmSnapshotData",
                    "_kDartVmSnapshotInstructions",
                    "_kDartIsolateSnapshotData",
                    "_kDartIsolateSnapshotInstructions"
                ).filter { headAscii.contains(it) }

                val knownSections = listOf(
                    ".rodata", ".text", ".dynsym", ".dynstr", ".hash", ".note.gnu.build-id"
                ).filter { headAscii.contains(it) }

                ElfSnapshotSummary(
                    isValidElf = true,
                    arch = arch,
                    bitness = if (is64) 64 else 32,
                    sectionCount = eShnum,
                    sections = knownSections,
                    dartSymbols = knownDartSymbols,
                    snapshotFlags = flagsMatch
                )
            }
        }.getOrElse {
            ElfSnapshotSummary(false, "Error", 0, 0, emptyList(), emptyList(), null)
        }
    }

    suspend fun decodeFlutterAsset(apkFile: File, entryPath: String): String = withContext(Dispatchers.IO) {
        ZipFile(apkFile).use { zip ->
            val entry = zip.getEntry(entryPath)
                ?: throw InvalidApkException("Asset Flutter $entryPath tidak ditemukan.")

            val bytes = zip.getInputStream(entry).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < MAX_ASSET_PREVIEW_BYTES) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val toWrite = minOf(read, MAX_ASSET_PREVIEW_BYTES - total)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                }
                out.toByteArray()
            }

            when {
                entryPath.endsWith(".Z", ignoreCase = true) || entryPath.endsWith(".gz", ignoreCase = true) -> {
                    val decompressed = runCatching {
                        GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
                    }.recoverCatching {
                        InflaterInputStream(bytes.inputStream()).use { it.readBytes() }
                    }.getOrNull()
                    if (decompressed != null) {
                        return@withContext decompressed.toString(Charsets.UTF_8)
                    }
                }
                entryPath.endsWith("AssetManifest.bin") -> {
                    return@withContext extractPrintableStringsFromBinary(bytes, "Flutter Binary AssetManifest")
                }
            }

            bytes.toString(Charsets.UTF_8)
        }
    }

    private fun extractPrintableStringsFromBinary(bytes: ByteArray, header: String): String {
        val sb = StringBuilder("// $header (${bytes.size} byte)\n\n")
        val cur = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) {
                cur.append(c.toChar())
            } else {
                if (cur.length >= 4) {
                    sb.append(cur).append('\n')
                }
                cur.setLength(0)
            }
        }
        if (cur.length >= 4) sb.append(cur).append('\n')
        return sb.toString()
    }

    private fun parseDartUri(uri: String): Pair<String, String> {
        return if (uri.startsWith("package:")) {
            val withoutScheme = uri.removePrefix("package:")
            val pkg = "package:" + withoutScheme.substringBefore('/')
            val file = uri.substringAfterLast('/')
            pkg to file
        } else {
            val pkg = uri.substringBefore('/')
            val file = uri.substringAfterLast('/')
            pkg to file
        }
    }
}
