package com.jadec.shinuan.ecc.engine

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.benf.cfr.reader.api.CfrDriver
import org.benf.cfr.reader.api.ClassFileSource
import org.benf.cfr.reader.api.OutputSinkFactory
import org.benf.cfr.reader.api.SinkReturns
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.StringWriter
import java.util.zip.ZipFile

enum class DecompileFormat {
    JAVA,
    SMALI,
    XML,
    DART,
    SNAPSHOT
}

class SingleClassDecompiler {

    companion object {
        private const val MAX_ARSC_BYTES = 35L * 1024L * 1024L
        private const val STUB_MARKER = "JaDec: Lihat tab Smali"

        private val MODERN_CFR_OPTIONS = mapOf(
            "showversion" to "false",
            "comments" to "false",
            "decodeenumswitch" to "true",
            "decodestringswitch" to "true",
            "decodelambdas" to "true",
            "tryresources" to "true",
            "sugarboxing" to "true",
            "j14classobj" to "true",
            "removeboilerplate" to "true",
            "hidebridgemethods" to "true",
            "override" to "true",
            "hideutf" to "false",
            "innerclasses" to "false",
            "forcetopsort" to "true",
            "recover" to "true",
            "decodefinally" to "true",
            "allowcorrectassignments" to "true",
            "clinit" to "true",
            "silent" to "true"
        )
    }

    fun loadResourceIdMap(apkFile: File): Map<Int, String> {
        if (!apkFile.exists()) return emptyMap()
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val arscEntry = zip.getEntry("resources.arsc") ?: return@use emptyMap()
                if (arscEntry.size !in 1L..MAX_ARSC_BYTES) return@use emptyMap()
                val bytes = zip.getInputStream(arscEntry).use { readExactBytes(it, arscEntry.size.toInt()) }
                FastArscDecoder.parse(bytes)?.idToRef ?: emptyMap()
            }
        }.getOrDefault(emptyMap())
    }

    suspend fun decompileClass(
        apkFile: File,
        dexEntryName: String,
        descriptor: String,
        format: DecompileFormat,
        resourceMap: Map<Int, String> = emptyMap()
    ): String = withContext(Dispatchers.IO) {
        if (!apkFile.exists()) {
            throw InvalidApkException("File sumber APK tidak ditemukan.")
        }

        val classDef = loadSingleClassDef(apkFile, dexEntryName, descriptor)
            ?: throw InvalidApkException("Kelas $descriptor tidak ditemukan di $dexEntryName.")

        when (format) {
            DecompileFormat.SMALI -> runCatching {
                disassembleToSmali(classDef)
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                ".class ${classDef.type}\n# Gagal mendisassembli bytecode Smali: ${err.message}"
            }
            DecompileFormat.JAVA -> {
                val effectiveResMap = resourceMap.ifEmpty { loadResourceIdMap(apkFile) }
                decompileToJava(classDef, effectiveResMap)
            }
            DecompileFormat.XML, DecompileFormat.DART, DecompileFormat.SNAPSHOT ->
                throw IllegalArgumentException("Format $format tidak didukung oleh SingleClassDecompiler DEX.")
        }
    }

    private fun loadSingleClassDef(
        apkFile: File,
        dexEntryName: String,
        descriptor: String
    ): ClassDef? {
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry(dexEntryName) ?: return@use null
                val opcodes = Opcodes.getDefault()
                val dexFile = if (entry.size in 1L..64L * 1024L * 1024L) {
                    val bytes = zip.getInputStream(entry).use { readExactBytes(it, entry.size.toInt()) }
                    DexBackedDexFile(opcodes, bytes)
                } else {
                    zip.getInputStream(entry).use { raw ->
                        BufferedInputStream(raw, 64 * 1024).use { buffered ->
                            DexBackedDexFile.fromInputStream(opcodes, buffered)
                        }
                    }
                }
                dexFile.classes.firstOrNull { it.type == descriptor }
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            null
        }
    }

    private fun readExactBytes(input: InputStream, expectedSize: Int): ByteArray {
        val out = ByteArray(expectedSize)
        var offset = 0
        while (offset < expectedSize) {
            val read = input.read(out, offset, expectedSize - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == expectedSize) out else out.copyOf(offset)
    }

    fun createBaksmaliOptions(): BaksmaliOptions = BaksmaliOptions().apply {
        apiLevel = 33
        localsDirective = true
        codeOffsets = false
    }

    fun disassembleToSmali(
        classDef: ClassDef,
        options: BaksmaliOptions = createBaksmaliOptions(),
        stringWriter: StringWriter = StringWriter(4096)
    ): String {
        stringWriter.buffer.setLength(0)
        val implicitRef = if (options.implicitReferences) classDef.type else null
        val writer = BaksmaliWriter(stringWriter, implicitRef)
        val definition = ClassDefinition(options, classDef)
        definition.writeTo(writer)
        writer.flush()
        return stringWriter.toString()
    }

    fun decompileToJava(
        classDef: ClassDef,
        resourceMap: Map<Int, String> = emptyMap()
    ): String {
        val internalPath = classDef.type.removePrefix("L").removeSuffix(";") + ".class"

        val cfrAttempt = runCatching {
            val classBytes = SingleClassDexToJvmEmitter.emitClassBytes(classDef)
            runCfrOnSingleClass(internalPath, classBytes)
        }.getOrNull()

        if (!cfrAttempt.isNullOrBlank() && !cfrAttempt.contains("Could not load")) {
            return postProcessJava(cleanCfrBanner(cfrAttempt), classDef, resourceMap)
        }

        // Resilient statement-level Dalvik-to-Java recovery if CFR pass could not load class
        return buildStructuralJavaFallback(classDef, resourceMap)
    }

    /**
     * Decompiles a batch of classes using ONE CfrDriver instance instead of rebuilding
     * CFR's analysis engine per class (10x-20x faster for ZIP export).
     * Includes normalized `$` / `.` inner-class matching and per-class fallback retry
     * so one problematic class never degrades sibling classes in the same batch.
     */
    fun decompileBatchToJava(
        classes: List<ClassDef>,
        resourceMap: Map<Int, String> = emptyMap()
    ): Map<String, String> {
        if (classes.isEmpty()) return emptyMap()
        val classBytesByInternal = LinkedHashMap<String, ByteArray>(classes.size)
        val descriptorByLookup = LinkedHashMap<String, String>(classes.size * 3)
        val classDefByDesc = LinkedHashMap<String, ClassDef>(classes.size)
        val paths = ArrayList<String>(classes.size)

        for (cls in classes) {
            classDefByDesc[cls.type] = cls
            val internalNoExt = cls.type.removePrefix("L").removeSuffix(";")
            val internalPath = "$internalNoExt.class"
            val emitted = runCatching { SingleClassDexToJvmEmitter.emitClassBytes(cls) }.getOrNull()
                ?: continue
            classBytesByInternal[internalPath] = emitted
            descriptorByLookup[internalPath] = cls.type
            // CFR reports nested class names with '.' instead of '$' in SinkReturns.Decompiled
            descriptorByLookup.putIfAbsent("${internalNoExt.replace('$', '.')}.class", cls.type)
            descriptorByLookup.putIfAbsent(internalNoExt.replace('/', '.'), cls.type)
            paths.add(internalPath)
        }

        val results = LinkedHashMap<String, String>(classes.size)
        if (paths.isNotEmpty()) {
            runCatching {
                val sinkFactory = object : OutputSinkFactory {
                    override fun getSupportedSinks(
                        sinkType: OutputSinkFactory.SinkType,
                        available: Collection<OutputSinkFactory.SinkClass>
                    ): List<OutputSinkFactory.SinkClass> {
                        return if (sinkType == OutputSinkFactory.SinkType.JAVA &&
                            available.contains(OutputSinkFactory.SinkClass.DECOMPILED)
                        ) {
                            listOf(OutputSinkFactory.SinkClass.DECOMPILED)
                        } else emptyList()
                    }

                    override fun <T> getSink(
                        sinkType: OutputSinkFactory.SinkType,
                        sinkClass: OutputSinkFactory.SinkClass
                    ): OutputSinkFactory.Sink<T> {
                        return OutputSinkFactory.Sink { sinkable ->
                            if (sinkType == OutputSinkFactory.SinkType.JAVA &&
                                sinkable is SinkReturns.Decompiled
                            ) {
                                val pkg = sinkable.packageName.orEmpty().trim()
                                val clsName = sinkable.className.orEmpty().trim()
                                val pkgPath = if (pkg.isBlank()) "" else "${pkg.replace('.', '/')}/"
                                val dollarPath = "$pkgPath${clsName.replace('.', '$')}.class"
                                val dotPath = "$pkgPath$clsName.class"
                                val fqcn = if (pkg.isBlank()) clsName else "$pkg.$clsName"

                                val desc = descriptorByLookup[dollarPath]
                                    ?: descriptorByLookup[dotPath]
                                    ?: descriptorByLookup[fqcn]
                                val javaText = cleanCfrBanner(sinkable.java)
                                if (desc != null && javaText.isNotBlank() &&
                                    !javaText.contains("Could not load")
                                ) {
                                    val clsDef = classDefByDesc[desc]
                                    results[desc] = if (clsDef != null) {
                                        postProcessJava(javaText, clsDef, resourceMap)
                                    } else {
                                        applyResourceReferences(javaText, resourceMap)
                                    }
                                }
                            }
                        }
                    }
                }

                val classFileSource = object : ClassFileSource {
                    override fun informAnalysisRelativePathDetail(usePath: String?, classFilePath: String?) {}
                    override fun addJar(jarPath: String?): Collection<String> = emptyList()
                    override fun getClassFileContent(
                        path: String
                    ): org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair<ByteArray, String>? {
                        val normalized = path.replace('\\', '/')
                        val bytes = classBytesByInternal[normalized] ?: return null
                        return org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair.make(bytes, normalized)
                    }
                    override fun getPossiblyRenamedPath(path: String): String = path
                }

                val driver = CfrDriver.Builder()
                    .withClassFileSource(classFileSource)
                    .withOutputSink(sinkFactory)
                    .withOptions(MODERN_CFR_OPTIONS)
                    .build()

                driver.analyse(paths)
            }
        }

        // Retry any missing classes individually so a single batch error never degrades sibling classes
        for (cls in classes) {
            if (!results.containsKey(cls.type)) {
                results[cls.type] = if (classes.size > 1) {
                    decompileToJava(cls, resourceMap)
                } else {
                    buildStructuralJavaFallback(cls, resourceMap)
                }
            }
        }
        return results
    }

    /**
     * Parallelized batch decompilation across CPU cores using bounded workers.
     * Each chunk reuses one CfrDriver instance while avoiding memory spikes.
     */
    suspend fun decompileBatchParallel(
        classes: List<ClassDef>,
        maxConcurrency: Int,
        resourceMap: Map<Int, String> = emptyMap()
    ): Map<String, String> {
        if (classes.isEmpty()) return emptyMap()
        if (maxConcurrency <= 1 || classes.size <= 24) {
            return decompileBatchToJava(classes, resourceMap)
        }
        val semaphore = Semaphore(maxConcurrency.coerceIn(1, 4))
        val chunkSize = (classes.size / maxConcurrency).coerceIn(20, 48)
        val chunks = classes.chunked(chunkSize)
        val combined = LinkedHashMap<String, String>(classes.size)
        coroutineScope {
            val maps = chunks.map { chunk ->
                async(Dispatchers.Default) {
                    semaphore.withPermit {
                        decompileBatchToJava(chunk, resourceMap)
                    }
                }
            }.awaitAll()
            for (m in maps) {
                combined.putAll(m)
            }
        }
        return combined
    }

    private fun runCfrOnSingleClass(internalClassPath: String, classBytes: ByteArray): String {
        val outputBuilder = StringBuilder(4096)

        val sinkFactory = object : OutputSinkFactory {
            override fun getSupportedSinks(
                sinkType: OutputSinkFactory.SinkType,
                available: Collection<OutputSinkFactory.SinkClass>
            ): List<OutputSinkFactory.SinkClass> {
                return if (sinkType == OutputSinkFactory.SinkType.JAVA &&
                    available.contains(OutputSinkFactory.SinkClass.DECOMPILED)
                ) {
                    listOf(OutputSinkFactory.SinkClass.DECOMPILED)
                } else if (sinkType == OutputSinkFactory.SinkType.JAVA &&
                    available.contains(OutputSinkFactory.SinkClass.STRING)
                ) {
                    listOf(OutputSinkFactory.SinkClass.STRING)
                } else {
                    emptyList()
                }
            }

            override fun <T> getSink(
                sinkType: OutputSinkFactory.SinkType,
                sinkClass: OutputSinkFactory.SinkClass
            ): OutputSinkFactory.Sink<T> {
                return OutputSinkFactory.Sink { sinkable ->
                    if (sinkType == OutputSinkFactory.SinkType.JAVA) {
                        when (sinkable) {
                            is SinkReturns.Decompiled -> outputBuilder.append(sinkable.java)
                            else -> outputBuilder.append(sinkable.toString())
                        }
                    }
                }
            }
        }

        val classFileSource = object : ClassFileSource {
            override fun informAnalysisRelativePathDetail(usePath: String?, classFilePath: String?) {}

            override fun addJar(jarPath: String?): Collection<String> = emptyList()

            override fun getClassFileContent(
                path: String
            ): org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair<ByteArray, String>? {
                val normalized = path.replace('\\', '/')
                return if (normalized == internalClassPath || normalized.endsWith("/$internalClassPath")) {
                    org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair.make(classBytes, internalClassPath)
                } else {
                    null
                }
            }

            override fun getPossiblyRenamedPath(path: String): String = path
        }

        val driver = CfrDriver.Builder()
            .withClassFileSource(classFileSource)
            .withOutputSink(sinkFactory)
            .withOptions(MODERN_CFR_OPTIONS)
            .build()

        driver.analyse(listOf(internalClassPath))
        return outputBuilder.toString()
    }

    private fun cleanCfrBanner(raw: String): String {
        val lines = raw.lines()
        val filtered = if (lines.firstOrNull()?.trim()?.startsWith("/*") == true) {
            val endIdx = lines.indexOfFirst { it.contains("*/") }
            if (endIdx in 0..5) lines.drop(endIdx + 1) else lines
        } else {
            lines
        }
        return filtered.joinToString("\n").trimStart()
    }

    private fun postProcessJava(
        rawJava: String,
        classDef: ClassDef,
        resourceMap: Map<Int, String>
    ): String {
        var out = applyResourceReferences(rawJava, resourceMap)
        if (out.contains(STUB_MARKER)) {
            out = enrichIsolatedStubMethods(out, classDef, resourceMap)
        }
        return out
    }

    /**
     * Replaces isolated per-method stub throws (if a single method could not pass COMPUTE_MAXS)
     * with Dalvik statement recovery while preserving all other CFR-decompiled methods intact.
     */
    private fun enrichIsolatedStubMethods(
        javaText: String,
        classDef: ClassDef,
        resourceMap: Map<Int, String>
    ): String {
        val lines = javaText.lines().toMutableList()
        val methodsList = classDef.methods.toList()
        var idx = 0
        while (idx < lines.size) {
            if (lines[idx].contains(STUB_MARKER)) {
                // Find enclosing method signature line above stub
                var sigIdx = idx - 1
                while (sigIdx >= 0 && !lines[sigIdx].contains("{")) {
                    sigIdx--
                }
                val sigLine = if (sigIdx >= 0) lines[sigIdx] else ""
                val matchedMethod = methodsList.firstOrNull { m ->
                    val nameToken = if (m.name == "<init>") {
                        descriptorToJavaType(classDef.type).substringAfterLast('.').substringAfterLast('$')
                    } else m.name
                    sigLine.contains("$nameToken(") || (m.name == "<clinit>" && sigLine.trim().startsWith("static"))
                }
                if (matchedMethod != null) {
                    val recoveredLines = recoverMethodStatements(matchedMethod, "        ", resourceMap)
                    lines.removeAt(idx)
                    lines.addAll(idx, recoveredLines)
                    idx += recoveredLines.size
                    continue
                }
            }
            idx++
        }
        return lines.joinToString("\n")
    }

    /**
     * Replaces raw Android resource integer literals (e.g. `2131230845` or `0x7f08001d`)
     * outside string/char literals and comments with symbolic `R.<type>.<name>`.
     */
    fun applyResourceReferences(javaCode: String, resourceMap: Map<Int, String>): String {
        if (resourceMap.isEmpty() || javaCode.isEmpty()) return javaCode

        val out = StringBuilder(javaCode.length + 64)
        val n = javaCode.length
        var i = 0
        var inString = false
        var inChar = false
        var inLineComment = false
        var inBlockComment = false

        while (i < n) {
            val c = javaCode[i]
            val next = if (i + 1 < n) javaCode[i + 1] else '\u0000'

            when {
                inLineComment -> {
                    out.append(c)
                    if (c == '\n') inLineComment = false
                    i++
                }
                inBlockComment -> {
                    out.append(c)
                    if (c == '*' && next == '/') {
                        out.append('/')
                        inBlockComment = false
                        i += 2
                    } else {
                        i++
                    }
                }
                inString -> {
                    out.append(c)
                    if (c == '\\' && i + 1 < n) {
                        out.append(next)
                        i += 2
                    } else {
                        if (c == '"') inString = false
                        i++
                    }
                }
                inChar -> {
                    out.append(c)
                    if (c == '\\' && i + 1 < n) {
                        out.append(next)
                        i += 2
                    } else {
                        if (c == '\'') inChar = false
                        i++
                    }
                }
                c == '/' && next == '/' -> {
                    out.append("//")
                    inLineComment = true
                    i += 2
                }
                c == '/' && next == '*' -> {
                    out.append("/*")
                    inBlockComment = true
                    i += 2
                }
                c == '"' -> {
                    out.append(c)
                    inString = true
                    i++
                }
                c == '\'' -> {
                    out.append(c)
                    inChar = true
                    i++
                }
                else -> {
                    val prevChar = if (i > 0) javaCode[i - 1] else ' '
                    val validStart = !prevChar.isLetterOrDigit() && prevChar != '_' && prevChar != '.' && prevChar != '-'
                    if (validStart && c == '0' && (next == 'x' || next == 'X') && i + 10 <= n) {
                        val hexSlice = javaCode.substring(i + 2, i + 10)
                        val afterChar = if (i + 10 < n) javaCode[i + 10] else ' '
                        if ((hexSlice.startsWith("7f", ignoreCase = true)) &&
                            hexSlice.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
                            !afterChar.isLetterOrDigit() && afterChar != '_' && afterChar != '.'
                        ) {
                            val resId = hexSlice.toLong(16).toInt()
                            val rRef = formatResourceRef(resourceMap[resId])
                            if (rRef != null) {
                                out.append(rRef)
                                i += 10
                                continue
                            }
                        }
                    } else if (validStart && c == '2' && next == '1' && i + 10 <= n) {
                        val decSlice = javaCode.substring(i, i + 10)
                        val afterChar = if (i + 10 < n) javaCode[i + 10] else ' '
                        if (decSlice.all { it in '0'..'9' } &&
                            !afterChar.isLetterOrDigit() && afterChar != '_' && afterChar != '.' &&
                            afterChar != 'L' && afterChar != 'l' && afterChar != 'f' && afterChar != 'F'
                        ) {
                            val parsedLong = decSlice.toLongOrNull()
                            if (parsedLong != null && parsedLong in 2130706432L..2147483647L) {
                                val rRef = formatResourceRef(resourceMap[parsedLong.toInt()])
                                if (rRef != null) {
                                    out.append(rRef)
                                    i += 10
                                    continue
                                }
                            }
                        }
                    }
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun formatResourceRef(rawAtRef: String?): String? {
        if (rawAtRef.isNullOrBlank() || !rawAtRef.startsWith("@")) return null
        val slash = rawAtRef.indexOf('/')
        if (slash <= 1 || slash >= rawAtRef.length - 1) return null
        val typePart = rawAtRef.substring(1, slash).replace('-', '_').replace('.', '_')
        val namePart = rawAtRef.substring(slash + 1).replace('-', '_').replace('.', '_')
        return "R.$typePart.$namePart"
    }

    fun buildStructuralJavaFallback(
        classDef: ClassDef,
        resourceMap: Map<Int, String> = emptyMap()
    ): String {
        val sb = StringBuilder(2048)
        val fullName = descriptorToJavaType(classDef.type)
        val lastDot = fullName.lastIndexOf('.')
        if (lastDot > 0) {
            sb.append("package ").append(fullName.substring(0, lastDot)).append(";\n\n")
        }
        val simpleName = if (lastDot > 0) fullName.substring(lastDot + 1) else fullName
        val mods = formatAccessModifiers(classDef.accessFlags, isClass = true)
        val kind = when {
            (classDef.accessFlags and AccessFlags.INTERFACE.value) != 0 -> "interface"
            (classDef.accessFlags and AccessFlags.ENUM.value) != 0 -> "enum"
            else -> "class"
        }
        sb.append("// JaDec Dalvik-to-Java Statement Recovery\n")
        sb.append(mods).append(kind).append(" ").append(simpleName)
        classDef.superclass?.takeIf { it != "Ljava/lang/Object;" }?.let { sup ->
            sb.append(" extends ").append(descriptorToJavaType(sup))
        }
        if (classDef.interfaces.isNotEmpty()) {
            sb.append(" implements ")
                .append(classDef.interfaces.joinToString(", ") { descriptorToJavaType(it) })
        }
        sb.append(" {\n\n")

        for (field in classDef.fields) {
            sb.append("    ")
                .append(formatAccessModifiers(field.accessFlags, isClass = false))
                .append(descriptorToJavaType(field.type))
                .append(" ")
                .append(field.name)
                .append(";\n")
        }
        if (classDef.fields.any()) sb.append("\n")

        for (method in classDef.methods) {
            val mMods = formatAccessModifiers(method.accessFlags, isClass = false)
            val ret = descriptorToJavaType(method.returnType)
            val paramsList = method.parameters.toList()
            val params = method.parameterTypes.mapIndexed { idx, p ->
                val pName = paramsList.getOrNull(idx)?.name?.takeIf { it.isNotBlank() } ?: "arg$idx"
                "${descriptorToJavaType(p.toString())} $pName"
            }.joinToString(", ")

            sb.append("    ").append(mMods)
            if (method.name == "<init>") {
                sb.append(simpleName)
            } else if (method.name == "<clinit>") {
                sb.append("static")
            } else {
                sb.append(ret).append(" ").append(method.name)
            }
            if (method.name != "<clinit>") {
                sb.append("(").append(params).append(")")
            }
            val impl = method.implementation
            if (impl == null) {
                sb.append(";\n\n")
            } else {
                sb.append(" {\n")
                val stmtLines = recoverMethodStatements(method, "        ", resourceMap)
                for (line in stmtLines) {
                    sb.append(line).append('\n')
                }
                sb.append("    }\n\n")
            }
        }
        sb.append("}\n")
        return sb.toString()
    }

    /**
     * Reconstructs readable Java statements directly from Dalvik instructions when CFR cannot
     * structure an obfuscated/malformed method body.
     */
    private fun recoverMethodStatements(
        method: Method,
        indent: String,
        resourceMap: Map<Int, String>
    ): List<String> {
        val impl = method.implementation ?: return emptyList()
        val insns = runCatching { impl.instructions.toList() }.getOrDefault(emptyList())
        if (insns.isEmpty()) return listOf("${indent}// metode kosong")

        val out = ArrayList<String>(insns.size + 4)
        val isStatic = (method.accessFlags and AccessFlags.STATIC.value) != 0
        val paramTypes = method.parameterTypes.map { it.toString() }
        val paramWidth = paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 } + if (isStatic) 0 else 1
        val regCount = impl.registerCount.coerceAtLeast(paramWidth.coerceAtLeast(1))
        val firstParamReg = (regCount - paramWidth).coerceAtLeast(0)

        val regExpr = HashMap<Int, String>(regCount * 2)
        val pendingNews = HashMap<Int, String>(4)
        val declaredVars = HashSet<String>()

        var pReg = firstParamReg
        if (!isStatic) {
            regExpr[pReg] = "this"
            pReg++
        }
        val paramsList = method.parameters.toList()
        paramTypes.forEachIndexed { idx, pType ->
            val pName = paramsList.getOrNull(idx)?.name?.takeIf { it.isNotBlank() } ?: "arg$idx"
            regExpr[pReg] = pName
            pReg += if (pType == "J" || pType == "D") 2 else 1
        }

        fun exprOf(reg: Int): String = regExpr[reg] ?: "v$reg"
        fun varName(reg: Int): String = "v$reg"

        val indexToOffset = IntArray(insns.size)
        var cursor = 0
        for (i in insns.indices) {
            indexToOffset[i] = cursor
            cursor += insns[i].codeUnits
        }
        val jumpTargets = HashSet<Int>()
        for (i in insns.indices) {
            val insn = insns[i]
            if (insn is OffsetInstruction &&
                insn.opcode != Opcode.PACKED_SWITCH &&
                insn.opcode != Opcode.SPARSE_SWITCH &&
                insn.opcode != Opcode.FILL_ARRAY_DATA
            ) {
                jumpTargets.add(indexToOffset[i] + insn.codeOffset)
            }
        }

        var lastInvokeExpr = "/* invoke */"
        var lastResultType = "Ljava/lang/Object;"

        for (i in insns.indices) {
            if (out.size >= 450) {
                out.add("$indent// ... (${insns.size - i} instruksi tersisa di tab Smali)")
                break
            }
            val off = indexToOffset[i]
            if (off in jumpTargets) {
                out.add("${indent}label_$off:")
            }

            val insn = insns[i]
            val op = insn.opcode

            when (op) {
                Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as NarrowLiteralInstruction).narrowLiteral
                    val rRef = formatResourceRef(resourceMap[lit])
                    regExpr[r.registerA] = rRef ?: lit.toString()
                }
                Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as WideLiteralInstruction).wideLiteral
                    regExpr[r.registerA] = "${lit}L"
                }
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val r = insn as OneRegisterInstruction
                    val raw = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string.orEmpty()
                    val esc = raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").take(140)
                    regExpr[r.registerA] = "\"$esc\""
                }
                Opcode.CONST_CLASS -> {
                    val r = insn as OneRegisterInstruction
                    val t = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    regExpr[r.registerA] = "${shortJavaType(t)}.class"
                }
                Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16,
                Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16,
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val pNew = pendingNews[r.registerB]
                    if (pNew != null) {
                        pendingNews[r.registerA] = pNew
                    } else {
                        regExpr[r.registerA] = exprOf(r.registerB)
                    }
                }
                Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_RESULT_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    val v = varName(r.registerA)
                    val jType = shortJavaType(lastResultType)
                    val decl = if (declaredVars.add(v)) "$jType $v" else v
                    out.add("$indent$decl = $lastInvokeExpr;")
                    regExpr[r.registerA] = v
                }
                Opcode.MOVE_EXCEPTION -> {
                    val r = insn as OneRegisterInstruction
                    val v = varName(r.registerA)
                    out.add("$indent// catch (Throwable $v)")
                    regExpr[r.registerA] = v
                }
                Opcode.NEW_INSTANCE -> {
                    val r = insn as OneRegisterInstruction
                    val t = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    pendingNews[r.registerA] = shortJavaType(t)
                }
                Opcode.NEW_ARRAY -> {
                    val r = insn as TwoRegisterInstruction
                    val t = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                    val elem = shortJavaType(t.removePrefix("["))
                    regExpr[r.registerA] = "new $elem[${exprOf(r.registerB)}]"
                }
                Opcode.CHECK_CAST -> {
                    val r = insn as OneRegisterInstruction
                    val t = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    regExpr[r.registerA] = "((${shortJavaType(t)}) ${exprOf(r.registerA)})"
                }
                Opcode.INSTANCE_OF -> {
                    val r = insn as TwoRegisterInstruction
                    val t = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    regExpr[r.registerA] = "(${exprOf(r.registerB)} instanceof ${shortJavaType(t)})"
                }
                Opcode.ARRAY_LENGTH -> {
                    val r = insn as TwoRegisterInstruction
                    regExpr[r.registerA] = "${exprOf(r.registerB)}.length"
                }
                Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
                Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val rhs = "${exprOf(r.registerB)}.${f.name}"
                        regExpr[r.registerA] = rhs
                    }
                }
                Opcode.IPUT, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT, Opcode.IPUT_BOOLEAN,
                Opcode.IPUT_BYTE, Opcode.IPUT_CHAR, Opcode.IPUT_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        out.add("$indent${exprOf(r.registerB)}.${f.name} = ${exprOf(r.registerA)};")
                    }
                }
                Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT, Opcode.SGET_BOOLEAN,
                Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        regExpr[r.registerA] = "${shortJavaType(f.definingClass)}.${f.name}"
                    }
                }
                Opcode.SPUT, Opcode.SPUT_WIDE, Opcode.SPUT_OBJECT, Opcode.SPUT_BOOLEAN,
                Opcode.SPUT_BYTE, Opcode.SPUT_CHAR, Opcode.SPUT_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        out.add("$indent${shortJavaType(f.definingClass)}.${f.name} = ${exprOf(r.registerA)};")
                    }
                }
                Opcode.AGET, Opcode.AGET_WIDE, Opcode.AGET_OBJECT, Opcode.AGET_BOOLEAN,
                Opcode.AGET_BYTE, Opcode.AGET_CHAR, Opcode.AGET_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    regExpr[r.registerA] = "${exprOf(r.registerB)}[${exprOf(r.registerC)}]"
                }
                Opcode.APUT, Opcode.APUT_WIDE, Opcode.APUT_OBJECT, Opcode.APUT_BOOLEAN,
                Opcode.APUT_BYTE, Opcode.APUT_CHAR, Opcode.APUT_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    out.add("$indent${exprOf(r.registerB)}[${exprOf(r.registerC)}] = ${exprOf(r.registerA)};")
                }
                Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_SUPER, Opcode.INVOKE_DIRECT,
                Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE,
                Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_SUPER_RANGE, Opcode.INVOKE_DIRECT_RANGE,
                Opcode.INVOKE_STATIC_RANGE, Opcode.INVOKE_INTERFACE_RANGE -> {
                    val m = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    if (m != null) {
                        val isStaticCall = op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE
                        val regs = extractRegs(insn)
                        val receiverReg = if (!isStaticCall && regs.isNotEmpty()) regs[0] else -1
                        val args = formatCallArgs(regs, isStaticCall, m.parameterTypes.map { it.toString() }, ::exprOf)
                        val pendingType = if (m.name == "<init>") pendingNews.remove(receiverReg) else null
                        if (pendingType != null) {
                            val ctorExpr = "new $pendingType($args)"
                            val v = varName(receiverReg)
                            val decl = if (declaredVars.add(v)) "$pendingType $v" else v
                            out.add("$indent$decl = $ctorExpr;")
                            regExpr[receiverReg] = v
                        } else if (m.name == "<init>") {
                            val prefix = if (receiverReg >= 0 && exprOf(receiverReg) == "this") "super" else exprOf(receiverReg)
                            out.add("$indent$prefix($args);")
                        } else {
                            val ownerOrRecv = if (isStaticCall) shortJavaType(m.definingClass) else exprOf(receiverReg)
                            val callExpr = "$ownerOrRecv.${m.name}($args)"
                            if (m.returnType == "V") {
                                out.add("$indent$callExpr;")
                            } else {
                                val nextOp = insns.getOrNull(i + 1)?.opcode
                                val consumedByMoveResult = nextOp == Opcode.MOVE_RESULT ||
                                    nextOp == Opcode.MOVE_RESULT_WIDE || nextOp == Opcode.MOVE_RESULT_OBJECT
                                if (consumedByMoveResult) {
                                    lastInvokeExpr = callExpr
                                    lastResultType = m.returnType
                                } else {
                                    out.add("$indent$callExpr;")
                                }
                            }
                        }
                    }
                }
                Opcode.INVOKE_CUSTOM, Opcode.INVOKE_CUSTOM_RANGE -> {
                    val cs = (insn as? ReferenceInstruction)?.reference as? CallSiteReference
                    if (cs != null) {
                        val regs = extractRegs(insn)
                        val args = regs.joinToString(", ") { exprOf(it) }
                        lastInvokeExpr = "/* invokedynamic ${cs.methodName} */ ($args)"
                        lastResultType = cs.methodProto.returnType
                        if (cs.methodProto.returnType == "V") {
                            out.add("$indent$lastInvokeExpr;")
                        }
                    }
                }
                Opcode.IF_EQ, Opcode.IF_NE, Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE -> {
                    val r = insn as TwoRegisterInstruction
                    val sym = when (op) {
                        Opcode.IF_EQ -> "=="
                        Opcode.IF_NE -> "!="
                        Opcode.IF_LT -> "<"
                        Opcode.IF_GE -> ">="
                        Opcode.IF_GT -> ">"
                        else -> "<="
                    }
                    val target = off + (insn as OffsetInstruction).codeOffset
                    out.add("${indent}if (${exprOf(r.registerA)} $sym ${exprOf(r.registerB)}) { /* goto label_$target */ }")
                }
                Opcode.IF_EQZ, Opcode.IF_NEZ, Opcode.IF_LTZ, Opcode.IF_GEZ, Opcode.IF_GTZ, Opcode.IF_LEZ -> {
                    val r = insn as OneRegisterInstruction
                    val sym = when (op) {
                        Opcode.IF_EQZ -> "== 0"
                        Opcode.IF_NEZ -> "!= 0"
                        Opcode.IF_LTZ -> "< 0"
                        Opcode.IF_GEZ -> ">= 0"
                        Opcode.IF_GTZ -> "> 0"
                        else -> "<= 0"
                    }
                    val target = off + (insn as OffsetInstruction).codeOffset
                    out.add("${indent}if (${exprOf(r.registerA)} $sym) { /* goto label_$target */ }")
                }
                Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32 -> {
                    val target = off + (insn as OffsetInstruction).codeOffset
                    out.add("$indent// goto label_$target;")
                }
                Opcode.THROW -> {
                    val r = insn as OneRegisterInstruction
                    out.add("${indent}throw ${exprOf(r.registerA)};")
                }
                Opcode.RETURN_VOID -> out.add("${indent}return;")
                Opcode.RETURN, Opcode.RETURN_WIDE, Opcode.RETURN_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    val retVal = exprOf(r.registerA)
                    val formatted = if (op == Opcode.RETURN_OBJECT && retVal == "0") "null" else retVal
                    out.add("${indent}return $formatted;")
                }
                else -> {
                    if (insn is ThreeRegisterInstruction) {
                        val sym = binarySymbol(op)
                        if (sym != null) {
                            regExpr[insn.registerA] = "(${exprOf(insn.registerB)} $sym ${exprOf(insn.registerC)})"
                        }
                    } else if (insn is TwoRegisterInstruction && insn is NarrowLiteralInstruction) {
                        val sym = binarySymbol(op)
                        if (sym != null) {
                            regExpr[insn.registerA] = "(${exprOf(insn.registerB)} $sym ${insn.narrowLiteral})"
                        }
                    } else if (insn is TwoRegisterInstruction) {
                        val sym = binarySymbol(op)
                        if (sym != null) {
                            regExpr[insn.registerA] = "(${exprOf(insn.registerA)} $sym ${exprOf(insn.registerB)})"
                        }
                    }
                }
            }
        }
        return out
    }

    private fun extractRegs(insn: Instruction): IntArray = when (insn) {
        is Instruction35c -> IntArray(insn.registerCount).also { arr ->
            if (insn.registerCount > 0) arr[0] = insn.registerC
            if (insn.registerCount > 1) arr[1] = insn.registerD
            if (insn.registerCount > 2) arr[2] = insn.registerE
            if (insn.registerCount > 3) arr[3] = insn.registerF
            if (insn.registerCount > 4) arr[4] = insn.registerG
        }
        is Instruction3rc -> IntArray(insn.registerCount) { idx -> insn.startRegister + idx }
        else -> IntArray(0)
    }

    private fun formatCallArgs(
        regs: IntArray,
        isStatic: Boolean,
        paramTypes: List<String>,
        exprOf: (Int) -> String
    ): String {
        val start = if (isStatic) 0 else 1
        val items = ArrayList<String>(paramTypes.size)
        var rIdx = start
        for (pType in paramTypes) {
            if (rIdx >= regs.size) break
            items.add(exprOf(regs[rIdx]))
            rIdx += if (pType == "J" || pType == "D") 2 else 1
        }
        return items.joinToString(", ")
    }

    private fun binarySymbol(op: Opcode): String? = when (op) {
        Opcode.ADD_INT, Opcode.ADD_INT_2ADDR, Opcode.ADD_INT_LIT8, Opcode.ADD_INT_LIT16,
        Opcode.ADD_LONG, Opcode.ADD_LONG_2ADDR, Opcode.ADD_FLOAT, Opcode.ADD_FLOAT_2ADDR,
        Opcode.ADD_DOUBLE, Opcode.ADD_DOUBLE_2ADDR -> "+"
        Opcode.SUB_INT, Opcode.SUB_INT_2ADDR, Opcode.SUB_LONG, Opcode.SUB_LONG_2ADDR,
        Opcode.SUB_FLOAT, Opcode.SUB_FLOAT_2ADDR, Opcode.SUB_DOUBLE, Opcode.SUB_DOUBLE_2ADDR -> "-"
        Opcode.MUL_INT, Opcode.MUL_INT_2ADDR, Opcode.MUL_INT_LIT8, Opcode.MUL_INT_LIT16,
        Opcode.MUL_LONG, Opcode.MUL_LONG_2ADDR, Opcode.MUL_FLOAT, Opcode.MUL_FLOAT_2ADDR,
        Opcode.MUL_DOUBLE, Opcode.MUL_DOUBLE_2ADDR -> "*"
        Opcode.DIV_INT, Opcode.DIV_INT_2ADDR, Opcode.DIV_INT_LIT8, Opcode.DIV_INT_LIT16,
        Opcode.DIV_LONG, Opcode.DIV_LONG_2ADDR, Opcode.DIV_FLOAT, Opcode.DIV_FLOAT_2ADDR,
        Opcode.DIV_DOUBLE, Opcode.DIV_DOUBLE_2ADDR -> "/"
        Opcode.REM_INT, Opcode.REM_INT_2ADDR, Opcode.REM_INT_LIT8, Opcode.REM_INT_LIT16,
        Opcode.REM_LONG, Opcode.REM_LONG_2ADDR, Opcode.REM_FLOAT, Opcode.REM_FLOAT_2ADDR,
        Opcode.REM_DOUBLE, Opcode.REM_DOUBLE_2ADDR -> "%"
        Opcode.AND_INT, Opcode.AND_INT_2ADDR, Opcode.AND_INT_LIT8, Opcode.AND_INT_LIT16,
        Opcode.AND_LONG, Opcode.AND_LONG_2ADDR -> "&"
        Opcode.OR_INT, Opcode.OR_INT_2ADDR, Opcode.OR_INT_LIT8, Opcode.OR_INT_LIT16,
        Opcode.OR_LONG, Opcode.OR_LONG_2ADDR -> "|"
        Opcode.XOR_INT, Opcode.XOR_INT_2ADDR, Opcode.XOR_INT_LIT8, Opcode.XOR_INT_LIT16,
        Opcode.XOR_LONG, Opcode.XOR_LONG_2ADDR -> "^"
        Opcode.SHL_INT, Opcode.SHL_INT_2ADDR, Opcode.SHL_INT_LIT8, Opcode.SHL_LONG, Opcode.SHL_LONG_2ADDR -> "<<"
        Opcode.SHR_INT, Opcode.SHR_INT_2ADDR, Opcode.SHR_INT_LIT8, Opcode.SHR_LONG, Opcode.SHR_LONG_2ADDR -> ">>"
        Opcode.USHR_INT, Opcode.USHR_INT_2ADDR, Opcode.USHR_INT_LIT8, Opcode.USHR_LONG, Opcode.USHR_LONG_2ADDR -> ">>>"
        else -> null
    }

    private fun shortJavaType(desc: String): String =
        descriptorToJavaType(desc).substringAfterLast('.')

    private fun formatAccessModifiers(flags: Int, isClass: Boolean): String {
        val parts = ArrayList<String>()
        if ((flags and AccessFlags.PUBLIC.value) != 0) parts.add("public")
        if ((flags and AccessFlags.PRIVATE.value) != 0) parts.add("private")
        if ((flags and AccessFlags.PROTECTED.value) != 0) parts.add("protected")
        if ((flags and AccessFlags.STATIC.value) != 0) parts.add("static")
        if ((flags and AccessFlags.FINAL.value) != 0) parts.add("final")
        if ((flags and AccessFlags.ABSTRACT.value) != 0 && !isClass) parts.add("abstract")
        if ((flags and AccessFlags.SYNCHRONIZED.value) != 0) parts.add("synchronized")
        if ((flags and AccessFlags.NATIVE.value) != 0) parts.add("native")
        return if (parts.isEmpty()) "" else parts.joinToString(" ") + " "
    }

    private fun descriptorToJavaType(desc: String): String {
        var arrayDepth = 0
        var idx = 0
        while (idx < desc.length && desc[idx] == '[') {
            arrayDepth++
            idx++
        }
        val base = when (val core = desc.substring(idx)) {
            "V" -> "void"
            "Z" -> "boolean"
            "B" -> "byte"
            "S" -> "short"
            "C" -> "char"
            "I" -> "int"
            "J" -> "long"
            "F" -> "float"
            "D" -> "double"
            else -> if (core.startsWith("L") && core.endsWith(";")) {
                core.substring(1, core.length - 1).replace('/', '.')
            } else {
                core.replace('/', '.')
            }
        }
        return base + "[]".repeat(arrayDepth)
    }
}
