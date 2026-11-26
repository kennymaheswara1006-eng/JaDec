package com.jadec.shinuan.ecc.engine

import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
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
            "recover" to "true",
            "silent" to "true"
        )
    }

    suspend fun decompileClass(
        apkFile: File,
        dexEntryName: String,
        descriptor: String,
        format: DecompileFormat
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
            DecompileFormat.JAVA -> decompileToJava(classDef)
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

    fun decompileToJava(classDef: ClassDef): String {
        val internalPath = classDef.type.removePrefix("L").removeSuffix(";") + ".class"

        val cfrAttempt = runCatching {
            val classBytes = SingleClassDexToJvmEmitter.emitClassBytes(classDef)
            runCfrOnSingleClass(internalPath, classBytes)
        }.getOrNull()

        if (!cfrAttempt.isNullOrBlank() && !cfrAttempt.contains("Could not load")) {
            return cleanCfrBanner(cfrAttempt)
        }

        // Resilient structural fallback if obfuscated/corrupted bytecode prevents CFR pass
        return buildStructuralJavaFallback(classDef)
    }

    /**
     * Decompiles a batch of classes using ONE CfrDriver instance instead of rebuilding
     * CFR's analysis engine per class (10x-20x faster for ZIP export).
     */
    fun decompileBatchToJava(classes: List<ClassDef>): Map<String, String> {
        if (classes.isEmpty()) return emptyMap()
        val classBytesByInternal = LinkedHashMap<String, ByteArray>(classes.size)
        val descriptorByInternal = LinkedHashMap<String, String>(classes.size)
        val paths = ArrayList<String>(classes.size)

        for (cls in classes) {
            val internalPath = cls.type.removePrefix("L").removeSuffix(";") + ".class"
            val emitted = runCatching { SingleClassDexToJvmEmitter.emitClassBytes(cls) }.getOrNull()
                ?: continue
            classBytesByInternal[internalPath] = emitted
            descriptorByInternal[internalPath] = cls.type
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
                                val pkg = sinkable.packageName.orEmpty()
                                val clsName = sinkable.className.orEmpty()
                                val internal = if (pkg.isBlank()) {
                                    "$clsName.class"
                                } else {
                                    "${pkg.replace('.', '/')}/$clsName.class"
                                }
                                val desc = descriptorByInternal[internal]
                                val javaText = cleanCfrBanner(sinkable.java)
                                if (desc != null && javaText.isNotBlank() &&
                                    !javaText.contains("Could not load")
                                ) {
                                    results[desc] = javaText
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

        for (cls in classes) {
            if (!results.containsKey(cls.type)) {
                results[cls.type] = buildStructuralJavaFallback(cls)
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
        maxConcurrency: Int
    ): Map<String, String> {
        if (classes.isEmpty()) return emptyMap()
        if (maxConcurrency <= 1 || classes.size <= 24) {
            return decompileBatchToJava(classes)
        }
        val semaphore = Semaphore(maxConcurrency.coerceIn(1, 4))
        val chunkSize = (classes.size / maxConcurrency).coerceIn(20, 48)
        val chunks = classes.chunked(chunkSize)
        val combined = LinkedHashMap<String, String>(classes.size)
        coroutineScope {
            val maps = chunks.map { chunk ->
                async(Dispatchers.Default) {
                    semaphore.withPermit {
                        decompileBatchToJava(chunk)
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

    fun buildStructuralJavaFallback(classDef: ClassDef): String {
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
        sb.append("// JaDec Structural Recovery (lihat tab Smali untuk bytecode lengkap)\n")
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
            val params = method.parameterTypes.mapIndexed { idx, p ->
                "${descriptorToJavaType(p.toString())} arg$idx"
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
                val insns = runCatching { impl.instructions.toList() }.getOrDefault(emptyList())
                sb.append("        // Register Dalvik: ").append(impl.registerCount)
                    .append(", Instruksi: ").append(insns.size).append("\n")

                val recoveredStrings = LinkedHashSet<String>()
                val recoveredCalls = LinkedHashSet<String>()
                for (insn in insns) {
                    val op = insn.opcode
                    if ((op == Opcode.CONST_STRING || op == Opcode.CONST_STRING_JUMBO) && recoveredStrings.size < 8) {
                        val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string
                        if (!s.isNullOrBlank()) {
                            val clean = s.replace("\n", "\\n").replace("\"", "\\\"").take(96)
                            recoveredStrings.add(clean)
                        }
                    } else if (insn is ReferenceInstruction && recoveredCalls.size < 10) {
                        val mRef = insn.reference as? MethodReference
                        if (mRef != null) {
                            val ownerShort = descriptorToJavaType(mRef.definingClass).substringAfterLast('.')
                            recoveredCalls.add("$ownerShort.${mRef.name}(...)")
                        }
                    }
                    if (recoveredStrings.size >= 8 && recoveredCalls.size >= 10) break
                }

                if (recoveredStrings.isNotEmpty()) {
                    sb.append("        // Konstanta string: ")
                        .append(recoveredStrings.joinToString(", ") { "\"$it\"" })
                        .append("\n")
                }
                if (recoveredCalls.isNotEmpty()) {
                    sb.append("        // Panggilan metode: ")
                        .append(recoveredCalls.joinToString("; "))
                        .append("\n")
                }
                sb.append("        // Detail instruksi lengkap tersedia di tab Smali.\n")
                sb.append("    }\n\n")
            }
        }
        sb.append("}\n")
        return sb.toString()
    }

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
