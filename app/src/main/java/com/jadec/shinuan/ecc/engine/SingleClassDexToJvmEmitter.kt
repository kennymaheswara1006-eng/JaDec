package com.jadec.shinuan.ecc.engine

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.MethodHandleType
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.ExceptionHandler
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.TryBlock
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.formats.ArrayPayload
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.instruction.formats.PackedSwitchPayload
import com.android.tools.smali.dexlib2.iface.instruction.formats.SparseSwitchPayload
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodHandleReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue
import com.android.tools.smali.dexlib2.iface.value.BooleanEncodedValue
import com.android.tools.smali.dexlib2.iface.value.ByteEncodedValue
import com.android.tools.smali.dexlib2.iface.value.CharEncodedValue
import com.android.tools.smali.dexlib2.iface.value.DoubleEncodedValue
import com.android.tools.smali.dexlib2.iface.value.EncodedValue
import com.android.tools.smali.dexlib2.iface.value.EnumEncodedValue
import com.android.tools.smali.dexlib2.iface.value.FloatEncodedValue
import com.android.tools.smali.dexlib2.iface.value.IntEncodedValue
import com.android.tools.smali.dexlib2.iface.value.LongEncodedValue
import com.android.tools.smali.dexlib2.iface.value.MethodHandleEncodedValue
import com.android.tools.smali.dexlib2.iface.value.MethodTypeEncodedValue
import com.android.tools.smali.dexlib2.iface.value.ShortEncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import com.android.tools.smali.dexlib2.iface.value.TypeEncodedValue
import com.android.tools.smali.dexlib2.AnnotationVisibility
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes as JvmOpcodes
import org.objectweb.asm.Type as AsmType

/**
 * Translates a single Dalvik [ClassDef] into an in-memory JVM `.class` byte array
 * with typed local slots, CFG register-type inference, deferred `new`+<init> synthesis,
 * invokedynamic lambdas/string-concat support, and per-method COMPUTE_MAXS isolation.
 */
object SingleClassDexToJvmEmitter {

    private enum class RegKind(val bit: Int, val slotOffset: Int) {
        OBJECT(BIT_OBJECT, 0),
        INT(BIT_INT, 1),
        FLOAT(BIT_FLOAT, 2),
        LONG(BIT_LONG, 3),
        DOUBLE(BIT_DOUBLE, 5)
    }

    private const val SLOTS_PER_REG = 7

    private const val BIT_INT = 1
    private const val BIT_FLOAT = 2
    private const val BIT_LONG = 4
    private const val BIT_DOUBLE = 8
    private const val BIT_OBJECT = 16
    private const val BIT_ZERO = 32
    private const val BIT_INT_LIT = 64
    private const val BIT_LONG_LIT = 128

    private const val ELEM_UNKNOWN = 0
    private const val ELEM_INT = 1
    private const val ELEM_FLOAT = 2
    private const val ELEM_LONG = 3
    private const val ELEM_DOUBLE = 4
    private const val ELEM_OBJECT = 5
    private const val ELEM_BYTE = 6
    private const val ELEM_CHAR = 7
    private const val ELEM_SHORT = 8

    private data class PendingNew(val id: Int, val internalType: String)

    private fun localSlot(reg: Int, kind: RegKind): Int = reg * SLOTS_PER_REG + kind.slotOffset

    fun emitClassBytes(classDef: ClassDef): ByteArray {
        return runCatching {
            emitClassBytesInternal(classDef, computeMaxs = true)
        }.getOrElse {
            emitClassBytesInternal(classDef, computeMaxs = false)
        }
    }

    private fun emitClassBytesInternal(classDef: ClassDef, computeMaxs: Boolean): ByteArray {
        val cw = ClassWriter(if (computeMaxs) ClassWriter.COMPUTE_MAXS else 0)
        val internalName = toInternalName(classDef.type)
        val superInternal = classDef.superclass?.let { toInternalName(it) } ?: "java/lang/Object"
        val interfaces = classDef.interfaces.map { toInternalName(it) }.distinct().toTypedArray()
        val classSig = extractGenericSignature(classDef.annotations)

        val classAccess = mapClassAccessFlags(classDef.accessFlags)
        cw.visit(
            JvmOpcodes.V1_8,
            classAccess,
            internalName,
            classSig,
            superInternal,
            interfaces
        )

        classDef.sourceFile?.let { cw.visitSource(it, null) }
        emitUserAnnotations(classDef.annotations) { desc, visible -> cw.visitAnnotation(desc, visible) }

        val seenFields = HashSet<String>()
        for (field in classDef.fields) {
            if (!seenFields.add("${field.name}:${field.type}")) continue
            val initVal: Any? = when (val v = field.initialValue) {
                is IntEncodedValue -> v.value
                is BooleanEncodedValue -> if (v.value) 1 else 0
                is ByteEncodedValue -> v.value.toInt()
                is ShortEncodedValue -> v.value.toInt()
                is CharEncodedValue -> v.value.code
                is LongEncodedValue -> v.value
                is FloatEncodedValue -> v.value
                is DoubleEncodedValue -> v.value
                is StringEncodedValue -> v.value
                else -> null
            }
            val fieldSig = extractGenericSignature(field.annotations)
            val fv = cw.visitField(
                mapMemberAccessFlags(field.accessFlags),
                field.name,
                field.type,
                fieldSig,
                initVal
            )
            emitUserAnnotations(field.annotations) { desc, visible -> fv.visitAnnotation(desc, visible) }
            fv.visitEnd()
        }

        val seenMethods = HashSet<String>()
        for (method in classDef.methods) {
            val desc = buildMethodDescriptor(method.parameterTypes.map { it.toString() }, method.returnType)
            if (!seenMethods.add("${method.name}$desc")) continue
            emitMethod(cw, method, desc, computeMaxs)
        }

        cw.visitEnd()
        return cw.toByteArray()
    }

    private class RecordingMethodVisitor : MethodVisitor(JvmOpcodes.ASM9) {
        val ops = ArrayList<(MethodVisitor) -> Unit>(64)

        override fun visitCode() { ops.add { it.visitCode() } }
        override fun visitInsn(opcode: Int) { ops.add { it.visitInsn(opcode) } }
        override fun visitIntInsn(opcode: Int, operand: Int) { ops.add { it.visitIntInsn(opcode, operand) } }
        override fun visitVarInsn(opcode: Int, varIndex: Int) { ops.add { it.visitVarInsn(opcode, varIndex) } }
        override fun visitTypeInsn(opcode: Int, type: String) { ops.add { it.visitTypeInsn(opcode, type) } }
        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
            ops.add { it.visitFieldInsn(opcode, owner, name, descriptor) }
        }
        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
            ops.add { it.visitMethodInsn(opcode, owner, name, descriptor, isInterface) }
        }
        override fun visitInvokeDynamicInsn(
            name: String,
            descriptor: String,
            bootstrapMethodHandle: Handle,
            vararg bootstrapMethodArguments: Any
        ) {
            val argsCopy = bootstrapMethodArguments.copyOf()
            ops.add { it.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, *argsCopy) }
        }
        override fun visitJumpInsn(opcode: Int, label: Label) { ops.add { it.visitJumpInsn(opcode, label) } }
        override fun visitLabel(label: Label) { ops.add { it.visitLabel(label) } }
        override fun visitLdcInsn(value: Any) { ops.add { it.visitLdcInsn(value) } }
        override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label, vararg labels: Label) {
            val copy = labels.copyOf()
            ops.add { it.visitTableSwitchInsn(min, max, dflt, *copy) }
        }
        override fun visitLookupSwitchInsn(dflt: Label, keys: IntArray, labels: Array<out Label>) {
            val keysCopy = keys.copyOf()
            val labelsCopy = labels.copyOf()
            ops.add { it.visitLookupSwitchInsn(dflt, keysCopy, labelsCopy) }
        }
        override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
            ops.add { it.visitTryCatchBlock(start, end, handler, type) }
        }
        fun replay(target: MethodVisitor) {
            for (op in ops) op(target)
        }
    }

    private fun emitMethod(cw: ClassWriter, method: Method, desc: String, computeMaxs: Boolean) {
        val access = mapMemberAccessFlags(method.accessFlags)
        val methodSig = extractGenericSignature(method.annotations)
        val methodThrows = extractThrowsExceptions(method.annotations)
        val impl = method.implementation
        if (impl == null || (access and (JvmOpcodes.ACC_ABSTRACT or JvmOpcodes.ACC_NATIVE)) != 0) {
            val mv = cw.visitMethod(access, method.name, desc, methodSig, methodThrows)
            emitMethodMetadata(mv, method)
            mv.visitEnd()
            return
        }

        val registerCount = impl.registerCount.coerceAtLeast(1)
        val instructions = impl.instructions.toList()
        val tryBlocks = impl.tryBlocks.toList()

        val recorder = RecordingMethodVisitor()
        recorder.visitCode()
        val translatedOk = runCatching {
            translateMethodBody(
                mv = recorder,
                method = method,
                registerCount = registerCount,
                instructions = instructions,
                tryBlocks = tryBlocks
            )
        }.isSuccess

        // Per-method isolation: probe COMPUTE_MAXS on a scratch ClassWriter so one malformed method
        // never forces the entire class to drop COMPUTE_MAXS.
        val validBytecode = translatedOk && (
            !computeMaxs || probeMethodMaxs(access, method.name, desc, methodSig, methodThrows, recorder)
        )

        val mv = cw.visitMethod(access, method.name, desc, methodSig, methodThrows)
        emitMethodMetadata(mv, method)
        if (!validBytecode) {
            mv.visitCode()
            emitUnsupportedStub(mv)
            mv.visitMaxs(4, (registerCount + 8) * SLOTS_PER_REG + 8)
            mv.visitEnd()
            return
        }

        recorder.replay(mv)
        if (computeMaxs) {
            mv.visitMaxs(0, 0)
        } else {
            mv.visitMaxs(32, (registerCount + 8) * SLOTS_PER_REG + 8)
        }
        mv.visitEnd()
    }

    private fun probeMethodMaxs(
        access: Int,
        name: String,
        desc: String,
        methodSig: String?,
        methodThrows: Array<String>?,
        recorder: RecordingMethodVisitor
    ): Boolean {
        return runCatching {
            val probeCw = ClassWriter(ClassWriter.COMPUTE_MAXS)
            probeCw.visit(JvmOpcodes.V1_8, JvmOpcodes.ACC_PUBLIC, "JaDecProbe", null, "java/lang/Object", null)
            val pmv = probeCw.visitMethod(access, name, desc, methodSig, methodThrows)
            recorder.replay(pmv)
            pmv.visitMaxs(0, 0)
            pmv.visitEnd()
            probeCw.visitEnd()
        }.isSuccess
    }

    private fun emitMethodMetadata(mv: MethodVisitor, method: Method) {
        for (param in method.parameters) {
            val name = param.name?.takeIf { it.isNotBlank() }
            if (name != null) {
                mv.visitParameter(name, 0)
            }
        }
        emitUserAnnotations(method.annotations) { desc, visible -> mv.visitAnnotation(desc, visible) }
    }

    private fun extractGenericSignature(annotations: Set<Annotation>): String? {
        val sigAnn = annotations.firstOrNull { it.type == "Ldalvik/annotation/Signature;" } ?: return null
        val arr = sigAnn.elements.firstOrNull { it.name == "value" }?.value as? ArrayEncodedValue ?: return null
        val joined = arr.value.mapNotNull { (it as? StringEncodedValue)?.value }.joinToString("")
        return joined.takeIf { it.isNotBlank() }
    }

    private fun extractThrowsExceptions(annotations: Set<Annotation>): Array<String>? {
        val throwsAnn = annotations.firstOrNull { it.type == "Ldalvik/annotation/Throws;" } ?: return null
        val arr = throwsAnn.elements.firstOrNull { it.name == "value" }?.value as? ArrayEncodedValue ?: return null
        val list = arr.value.mapNotNull { (it as? TypeEncodedValue)?.value?.let { desc -> toInternalName(desc) } }
        return if (list.isEmpty()) null else list.distinct().toTypedArray()
    }

    private fun emitUserAnnotations(
        annotations: Set<Annotation>,
        visitorFactory: (String, Boolean) -> AnnotationVisitor?
    ) {
        for (ann in annotations) {
            if (ann.type.startsWith("Ldalvik/annotation/")) continue
            if (ann.visibility == AnnotationVisibility.SYSTEM) continue
            val visible = ann.visibility == AnnotationVisibility.RUNTIME
            runCatching {
                val av = visitorFactory(ann.type, visible) ?: return@runCatching
                for (el in ann.elements) {
                    writeAnnotationValue(av, el.name, el.value)
                }
                av.visitEnd()
            }
        }
    }

    private fun writeAnnotationValue(av: AnnotationVisitor, name: String?, value: EncodedValue) {
        when (value) {
            is StringEncodedValue -> av.visit(name, value.value)
            is IntEncodedValue -> av.visit(name, value.value)
            is BooleanEncodedValue -> av.visit(name, value.value)
            is ByteEncodedValue -> av.visit(name, value.value)
            is ShortEncodedValue -> av.visit(name, value.value)
            is CharEncodedValue -> av.visit(name, value.value)
            is LongEncodedValue -> av.visit(name, value.value)
            is FloatEncodedValue -> av.visit(name, value.value)
            is DoubleEncodedValue -> av.visit(name, value.value)
            is TypeEncodedValue -> runCatching { av.visit(name, AsmType.getType(value.value)) }
            is EnumEncodedValue -> av.visitEnum(name, value.value.definingClass, value.value.name)
            is ArrayEncodedValue -> {
                val sub = av.visitArray(name)
                if (sub != null) {
                    for (item in value.value) {
                        writeAnnotationValue(sub, null, item)
                    }
                    sub.visitEnd()
                }
            }
            else -> Unit
        }
    }

    private class CfgAnalysis(
        val successors: Array<IntArray>,
        val inTypes: Array<IntArray>,
        val arrayElems: Array<IntArray>
    )

    private fun buildCfgAndInferTypes(
        method: Method,
        instructions: List<Instruction>,
        tryBlocks: List<TryBlock<out ExceptionHandler>>,
        indexToOffset: IntArray,
        offsetToIndex: Map<Int, Int>,
        snapOffset: (Int) -> Int,
        packedPayloads: Map<Int, PackedSwitchPayload>,
        sparsePayloads: Map<Int, SparseSwitchPayload>,
        regCapacity: Int,
        firstParamReg: Int,
        isStatic: Boolean,
        paramTypes: List<String>
    ): CfgAnalysis {
        val n = instructions.size
        val successors = Array(n) { IntArray(0) }
        if (n == 0) {
            return CfgAnalysis(successors, emptyArray(), emptyArray())
        }

        // Precompute try-block handler instruction indices per instruction
        val tryHandlersPerInsn = Array<ArrayList<Int>?>(n) { null }
        for (tb in tryBlocks) {
            val startOff = snapOffset(tb.startCodeAddress)
            val endOff = snapOffset(tb.startCodeAddress + tb.codeUnitCount)
            if (startOff >= endOff) continue
            val handlerIndices = tb.exceptionHandlers.mapNotNull { h ->
                offsetToIndex[snapOffset(h.handlerCodeAddress)]
            }.distinct()
            if (handlerIndices.isEmpty()) continue
            for (i in 0 until n) {
                val off = indexToOffset[i]
                if (off in startOff until endOff) {
                    val list = tryHandlersPerInsn[i] ?: ArrayList<Int>(2).also { tryHandlersPerInsn[i] = it }
                    for (hIdx in handlerIndices) {
                        if (!list.contains(hIdx)) list.add(hIdx)
                    }
                }
            }
        }

        fun nextNonPayload(fromIdx: Int): Int? {
            var k = fromIdx + 1
            while (k < n) {
                val insn = instructions[k]
                if (insn !is PackedSwitchPayload && insn !is SparseSwitchPayload &&
                    insn !is ArrayPayload && insn.opcode != Opcode.ARRAY_PAYLOAD
                ) {
                    return k
                }
                k++
            }
            return null
        }

        for (i in 0 until n) {
            val insn = instructions[i]
            val op = insn.opcode
            if (insn is PackedSwitchPayload || insn is SparseSwitchPayload ||
                insn is ArrayPayload || op == Opcode.ARRAY_PAYLOAD
            ) {
                continue
            }
            val off = indexToOffset[i]
            val succList = ArrayList<Int>(4)
            when (op) {
                Opcode.RETURN_VOID, Opcode.RETURN, Opcode.RETURN_WIDE, Opcode.RETURN_OBJECT, Opcode.THROW -> Unit
                Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32 -> {
                    val tOff = snapOffset(off + (insn as OffsetInstruction).codeOffset)
                    offsetToIndex[tOff]?.let { succList.add(it) }
                }
                Opcode.IF_EQ, Opcode.IF_NE, Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE,
                Opcode.IF_EQZ, Opcode.IF_NEZ, Opcode.IF_LTZ, Opcode.IF_GEZ, Opcode.IF_GTZ, Opcode.IF_LEZ -> {
                    nextNonPayload(i)?.let { succList.add(it) }
                    val tOff = snapOffset(off + (insn as OffsetInstruction).codeOffset)
                    offsetToIndex[tOff]?.let { if (!succList.contains(it)) succList.add(it) }
                }
                Opcode.PACKED_SWITCH -> {
                    nextNonPayload(i)?.let { succList.add(it) }
                    val payload = packedPayloads[off + (insn as OffsetInstruction).codeOffset]
                    payload?.switchElements?.forEach { el ->
                        offsetToIndex[snapOffset(off + el.offset)]?.let {
                            if (!succList.contains(it)) succList.add(it)
                        }
                    }
                }
                Opcode.SPARSE_SWITCH -> {
                    nextNonPayload(i)?.let { succList.add(it) }
                    val payload = sparsePayloads[off + (insn as OffsetInstruction).codeOffset]
                    payload?.switchElements?.forEach { el ->
                        offsetToIndex[snapOffset(off + el.offset)]?.let {
                            if (!succList.contains(it)) succList.add(it)
                        }
                    }
                }
                else -> nextNonPayload(i)?.let { succList.add(it) }
            }
            tryHandlersPerInsn[i]?.forEach { hIdx ->
                if (!succList.contains(hIdx)) succList.add(hIdx)
            }
            successors[i] = succList.toIntArray()
        }

        val inTypes = Array(n) { IntArray(regCapacity) }
        val arrayElems = Array(n) { IntArray(regCapacity) }
        val visited = BooleanArray(n)

        // Seed entry parameters at instruction 0
        var pReg = firstParamReg
        if (!isStatic) {
            if (pReg in 0 until regCapacity) {
                inTypes[0][pReg] = BIT_OBJECT
            }
            pReg += 1
        }
        for (pType in paramTypes) {
            val kind = typeToKind(pType)
            if (pReg in 0 until regCapacity) {
                inTypes[0][pReg] = kind.bit
                if (pType.startsWith("[")) {
                    arrayElems[0][pReg] = descriptorToElemKind(pType.removePrefix("["))
                }
            }
            pReg += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
        }

        val queue = ArrayDeque<Int>(n.coerceAtMost(256))
        visited[0] = true
        queue.addLast(0)

        val outTypeBuf = IntArray(regCapacity)
        val outElemBuf = IntArray(regCapacity)
        var lastResultBit = BIT_OBJECT
        var lastResultElem = ELEM_UNKNOWN

        // Track last invoke result bit per instruction via simple sequential scan before fixed-point
        val moveResultBit = IntArray(n) { BIT_INT }
        val moveResultElem = IntArray(n) { ELEM_UNKNOWN }
        run {
            var curBit = BIT_OBJECT
            var curElem = ELEM_UNKNOWN
            for (i in 0 until n) {
                val insn = instructions[i]
                when (insn.opcode) {
                    Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_SUPER, Opcode.INVOKE_DIRECT,
                    Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE,
                    Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_SUPER_RANGE, Opcode.INVOKE_DIRECT_RANGE,
                    Opcode.INVOKE_STATIC_RANGE, Opcode.INVOKE_INTERFACE_RANGE -> {
                        val m = (insn as? ReferenceInstruction)?.reference as? MethodReference
                        if (m != null && m.returnType != "V") {
                            curBit = typeToKind(m.returnType).bit
                            curElem = if (m.returnType.startsWith("[")) {
                                descriptorToElemKind(m.returnType.removePrefix("["))
                            } else ELEM_UNKNOWN
                        }
                    }
                    Opcode.INVOKE_CUSTOM, Opcode.INVOKE_CUSTOM_RANGE -> {
                        val cs = (insn as? ReferenceInstruction)?.reference as? CallSiteReference
                        if (cs != null && cs.methodProto.returnType != "V") {
                            val rt = cs.methodProto.returnType
                            curBit = typeToKind(rt).bit
                            curElem = if (rt.startsWith("[")) descriptorToElemKind(rt.removePrefix("[")) else ELEM_UNKNOWN
                        }
                    }
                    Opcode.FILLED_NEW_ARRAY, Opcode.FILLED_NEW_ARRAY_RANGE -> {
                        val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                        curBit = BIT_OBJECT
                        curElem = descriptorToElemKind(typeDesc.removePrefix("["))
                    }
                    Opcode.INVOKE_POLYMORPHIC, Opcode.INVOKE_POLYMORPHIC_RANGE -> {
                        curBit = BIT_OBJECT
                        curElem = ELEM_UNKNOWN
                    }
                    Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_RESULT_OBJECT -> {
                        moveResultBit[i] = curBit
                        moveResultElem[i] = curElem
                    }
                    else -> Unit
                }
            }
        }

        val maxSteps = (n * 10).coerceIn(64, 50_000)
        var steps = 0
        while (queue.isNotEmpty() && steps < maxSteps) {
            steps++
            val i = queue.removeFirst()
            val curIn = inTypes[i]
            val curElems = arrayElems[i]
            System.arraycopy(curIn, 0, outTypeBuf, 0, regCapacity)
            System.arraycopy(curElems, 0, outElemBuf, 0, regCapacity)

            val insn = instructions[i]
            val op = insn.opcode

            fun setOut(reg: Int, bit: Int, elem: Int = ELEM_UNKNOWN) {
                if (reg in 0 until regCapacity) {
                    outTypeBuf[reg] = bit
                    outElemBuf[reg] = elem
                }
            }

            when (op) {
                Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val bBit = if (r.registerB in 0 until regCapacity) curIn[r.registerB] else BIT_INT
                    val bElem = if (r.registerB in 0 until regCapacity) curElems[r.registerB] else ELEM_UNKNOWN
                    setOut(r.registerA, if (bBit != 0) bBit else BIT_INT, bElem)
                }
                Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val bBit = if (r.registerB in 0 until regCapacity) curIn[r.registerB] else BIT_LONG
                    setOut(r.registerA, if (bBit != 0) bBit else BIT_LONG)
                }
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val bElem = if (r.registerB in 0 until regCapacity) curElems[r.registerB] else ELEM_UNKNOWN
                    setOut(r.registerA, BIT_OBJECT, bElem)
                }
                Opcode.MOVE_RESULT -> {
                    val r = insn as OneRegisterInstruction
                    val b = if ((moveResultBit[i] and (BIT_INT or BIT_FLOAT)) != 0) moveResultBit[i] else BIT_INT
                    setOut(r.registerA, b)
                }
                Opcode.MOVE_RESULT_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    val b = if ((moveResultBit[i] and (BIT_LONG or BIT_DOUBLE)) != 0) moveResultBit[i] else BIT_LONG
                    setOut(r.registerA, b)
                }
                Opcode.MOVE_RESULT_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    setOut(r.registerA, BIT_OBJECT, moveResultElem[i])
                }
                Opcode.MOVE_EXCEPTION -> {
                    val r = insn as OneRegisterInstruction
                    setOut(r.registerA, BIT_OBJECT)
                }
                Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as NarrowLiteralInstruction).narrowLiteral
                    setOut(r.registerA, if (lit == 0) BIT_ZERO else BIT_INT_LIT)
                }
                Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as WideLiteralInstruction).wideLiteral
                    setOut(r.registerA, if (lit == 0L) BIT_ZERO else BIT_LONG_LIT)
                }
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO, Opcode.CONST_CLASS, Opcode.NEW_INSTANCE -> {
                    val r = insn as OneRegisterInstruction
                    setOut(r.registerA, BIT_OBJECT)
                }
                Opcode.CHECK_CAST -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: ""
                    val elem = if (typeDesc.startsWith("[")) descriptorToElemKind(typeDesc.removePrefix("[")) else ELEM_UNKNOWN
                    setOut(r.registerA, BIT_OBJECT, elem)
                }
                Opcode.NEW_ARRAY -> {
                    val r = insn as TwoRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: ""
                    val elem = if (typeDesc.startsWith("[")) descriptorToElemKind(typeDesc.removePrefix("[")) else ELEM_UNKNOWN
                    setOut(r.registerA, BIT_OBJECT, elem)
                }
                Opcode.INSTANCE_OF, Opcode.ARRAY_LENGTH -> {
                    val r = insn as TwoRegisterInstruction
                    setOut(r.registerA, BIT_INT)
                }
                Opcode.AGET -> {
                    val r = insn as ThreeRegisterInstruction
                    val arrElem = if (r.registerB in 0 until regCapacity) curElems[r.registerB] else ELEM_UNKNOWN
                    setOut(r.registerA, if (arrElem == ELEM_FLOAT) BIT_FLOAT else BIT_INT)
                }
                Opcode.AGET_WIDE -> {
                    val r = insn as ThreeRegisterInstruction
                    val arrElem = if (r.registerB in 0 until regCapacity) curElems[r.registerB] else ELEM_UNKNOWN
                    setOut(r.registerA, if (arrElem == ELEM_DOUBLE) BIT_DOUBLE else BIT_LONG)
                }
                Opcode.AGET_OBJECT -> {
                    val r = insn as ThreeRegisterInstruction
                    setOut(r.registerA, BIT_OBJECT)
                }
                Opcode.AGET_BOOLEAN, Opcode.AGET_BYTE, Opcode.AGET_CHAR, Opcode.AGET_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    setOut(r.registerA, BIT_INT)
                }
                Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
                Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val elem = if (f.type.startsWith("[")) descriptorToElemKind(f.type.removePrefix("[")) else ELEM_UNKNOWN
                        setOut(r.registerA, typeToKind(f.type).bit, elem)
                    }
                }
                Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT, Opcode.SGET_BOOLEAN,
                Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val elem = if (f.type.startsWith("[")) descriptorToElemKind(f.type.removePrefix("[")) else ELEM_UNKNOWN
                        setOut(r.registerA, typeToKind(f.type).bit, elem)
                    }
                }
                Opcode.CMPL_FLOAT, Opcode.CMPG_FLOAT, Opcode.CMPL_DOUBLE, Opcode.CMPG_DOUBLE, Opcode.CMP_LONG -> {
                    val r = insn as ThreeRegisterInstruction
                    setOut(r.registerA, BIT_INT)
                }
                Opcode.NEG_INT, Opcode.NOT_INT, Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT,
                Opcode.LONG_TO_INT, Opcode.FLOAT_TO_INT, Opcode.DOUBLE_TO_INT -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_INT)
                }
                Opcode.INT_TO_LONG, Opcode.NEG_LONG, Opcode.NOT_LONG, Opcode.FLOAT_TO_LONG, Opcode.DOUBLE_TO_LONG -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_LONG)
                }
                Opcode.INT_TO_FLOAT, Opcode.LONG_TO_FLOAT, Opcode.NEG_FLOAT, Opcode.DOUBLE_TO_FLOAT -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_FLOAT)
                }
                Opcode.INT_TO_DOUBLE, Opcode.LONG_TO_DOUBLE, Opcode.FLOAT_TO_DOUBLE, Opcode.NEG_DOUBLE -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_DOUBLE)
                }
                Opcode.ADD_INT, Opcode.SUB_INT, Opcode.MUL_INT, Opcode.DIV_INT, Opcode.REM_INT,
                Opcode.AND_INT, Opcode.OR_INT, Opcode.XOR_INT, Opcode.SHL_INT, Opcode.SHR_INT, Opcode.USHR_INT -> {
                    setOut((insn as ThreeRegisterInstruction).registerA, BIT_INT)
                }
                Opcode.ADD_LONG, Opcode.SUB_LONG, Opcode.MUL_LONG, Opcode.DIV_LONG, Opcode.REM_LONG,
                Opcode.AND_LONG, Opcode.OR_LONG, Opcode.XOR_LONG, Opcode.SHL_LONG, Opcode.SHR_LONG, Opcode.USHR_LONG -> {
                    setOut((insn as ThreeRegisterInstruction).registerA, BIT_LONG)
                }
                Opcode.ADD_FLOAT, Opcode.SUB_FLOAT, Opcode.MUL_FLOAT, Opcode.DIV_FLOAT, Opcode.REM_FLOAT -> {
                    setOut((insn as ThreeRegisterInstruction).registerA, BIT_FLOAT)
                }
                Opcode.ADD_DOUBLE, Opcode.SUB_DOUBLE, Opcode.MUL_DOUBLE, Opcode.DIV_DOUBLE, Opcode.REM_DOUBLE -> {
                    setOut((insn as ThreeRegisterInstruction).registerA, BIT_DOUBLE)
                }
                Opcode.ADD_INT_2ADDR, Opcode.SUB_INT_2ADDR, Opcode.MUL_INT_2ADDR, Opcode.DIV_INT_2ADDR,
                Opcode.REM_INT_2ADDR, Opcode.AND_INT_2ADDR, Opcode.OR_INT_2ADDR, Opcode.XOR_INT_2ADDR,
                Opcode.SHL_INT_2ADDR, Opcode.SHR_INT_2ADDR, Opcode.USHR_INT_2ADDR -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_INT)
                }
                Opcode.ADD_LONG_2ADDR, Opcode.SUB_LONG_2ADDR, Opcode.MUL_LONG_2ADDR, Opcode.DIV_LONG_2ADDR,
                Opcode.REM_LONG_2ADDR, Opcode.AND_LONG_2ADDR, Opcode.OR_LONG_2ADDR, Opcode.XOR_LONG_2ADDR,
                Opcode.SHL_LONG_2ADDR, Opcode.SHR_LONG_2ADDR, Opcode.USHR_LONG_2ADDR -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_LONG)
                }
                Opcode.ADD_FLOAT_2ADDR, Opcode.SUB_FLOAT_2ADDR, Opcode.MUL_FLOAT_2ADDR, Opcode.DIV_FLOAT_2ADDR, Opcode.REM_FLOAT_2ADDR -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_FLOAT)
                }
                Opcode.ADD_DOUBLE_2ADDR, Opcode.SUB_DOUBLE_2ADDR, Opcode.MUL_DOUBLE_2ADDR, Opcode.DIV_DOUBLE_2ADDR, Opcode.REM_DOUBLE_2ADDR -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_DOUBLE)
                }
                Opcode.ADD_INT_LIT16, Opcode.RSUB_INT, Opcode.MUL_INT_LIT16, Opcode.DIV_INT_LIT16,
                Opcode.REM_INT_LIT16, Opcode.AND_INT_LIT16, Opcode.OR_INT_LIT16, Opcode.XOR_INT_LIT16,
                Opcode.ADD_INT_LIT8, Opcode.RSUB_INT_LIT8, Opcode.MUL_INT_LIT8, Opcode.DIV_INT_LIT8,
                Opcode.REM_INT_LIT8, Opcode.AND_INT_LIT8, Opcode.OR_INT_LIT8, Opcode.XOR_INT_LIT8,
                Opcode.SHL_INT_LIT8, Opcode.SHR_INT_LIT8, Opcode.USHR_INT_LIT8 -> {
                    setOut((insn as TwoRegisterInstruction).registerA, BIT_INT)
                }
                else -> Unit
            }

            for (succ in successors[i]) {
                var changed = !visited[succ]
                visited[succ] = true
                val sIn = inTypes[succ]
                val sElems = arrayElems[succ]
                for (r in 0 until regCapacity) {
                    val merged = sIn[r] or outTypeBuf[r]
                    if (merged != sIn[r]) {
                        sIn[r] = merged
                        changed = true
                    }
                    if (sElems[r] == ELEM_UNKNOWN && outElemBuf[r] != ELEM_UNKNOWN) {
                        sElems[r] = outElemBuf[r]
                        changed = true
                    }
                }
                if (changed) {
                    queue.addLast(succ)
                }
            }
        }

        // Ignore unused variable warning
        @Suppress("UNUSED_VALUE")
        lastResultBit = 0
        @Suppress("UNUSED_VALUE")
        lastResultElem = 0

        return CfgAnalysis(successors, inTypes, arrayElems)
    }

    /**
     * Walks forward along CFG edges from [startIdx] (before [reg] is overwritten) to determine
     * all concrete [RegKind] bits that downstream instructions read [reg] as.
     */
    private fun collectReachableReadKinds(
        startIdx: Int,
        targetReg: Int,
        method: Method,
        instructions: List<Instruction>,
        cfg: CfgAnalysis
    ): Int {
        val n = instructions.size
        if (n == 0) return 0
        val visited = BooleanArray(n)
        val queue = ArrayDeque<Int>(32)
        for (succ in cfg.successors[startIdx]) {
            if (!visited[succ]) {
                visited[succ] = true
                queue.addLast(succ)
            }
        }

        var readMask = 0
        while (queue.isNotEmpty()) {
            val k = queue.removeFirst()
            val insn = instructions[k]
            val op = insn.opcode
            var overwritten = false

            when (op) {
                Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) {
                        val kinds = cfg.inTypes[k][r.registerB]
                        if ((kinds and BIT_FLOAT) != 0) readMask = readMask or BIT_FLOAT
                        if ((kinds and BIT_OBJECT) != 0) readMask = readMask or BIT_OBJECT
                        readMask = readMask or BIT_INT
                    }
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) {
                        val kinds = cfg.inTypes[k][r.registerB]
                        if ((kinds and BIT_DOUBLE) != 0) readMask = readMask or BIT_DOUBLE
                        readMask = readMask or BIT_LONG
                    }
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16 -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_RESULT_OBJECT, Opcode.MOVE_EXCEPTION,
                Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16,
                Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16,
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO, Opcode.CONST_CLASS,
                Opcode.NEW_INSTANCE, Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT,
                Opcode.SGET_BOOLEAN, Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.RETURN -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) {
                        readMask = readMask or if (method.returnType == "F") BIT_FLOAT else BIT_INT
                    }
                }
                Opcode.RETURN_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) {
                        readMask = readMask or if (method.returnType == "D") BIT_DOUBLE else BIT_LONG
                    }
                }
                Opcode.RETURN_OBJECT, Opcode.THROW, Opcode.MONITOR_ENTER, Opcode.MONITOR_EXIT -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) readMask = readMask or BIT_OBJECT
                }
                Opcode.CHECK_CAST -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) readMask = readMask or BIT_OBJECT
                }
                Opcode.INSTANCE_OF, Opcode.ARRAY_LENGTH -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.NEW_ARRAY -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_INT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.FILLED_NEW_ARRAY, Opcode.FILLED_NEW_ARRAY_RANGE -> {
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                    val elemBit = typeToKind(typeDesc.removePrefix("[")).bit
                    val args = extractInvokeRegs(insn)
                    if (args.any { it == targetReg }) readMask = readMask or elemBit
                }
                Opcode.FILL_ARRAY_DATA -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) readMask = readMask or BIT_OBJECT
                }
                Opcode.PACKED_SWITCH, Opcode.SPARSE_SWITCH -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) readMask = readMask or BIT_INT
                }
                Opcode.IF_EQ, Opcode.IF_NE -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerA == targetReg || r.registerB == targetReg) {
                        val otherReg = if (r.registerA == targetReg) r.registerB else r.registerA
                        val otherKinds = if (otherReg in cfg.inTypes[k].indices) cfg.inTypes[k][otherReg] else 0
                        readMask = readMask or if ((otherKinds and BIT_OBJECT) != 0) BIT_OBJECT else BIT_INT
                    }
                }
                Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerA == targetReg || r.registerB == targetReg) readMask = readMask or BIT_INT
                }
                Opcode.IF_EQZ, Opcode.IF_NEZ -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) {
                        val kinds = cfg.inTypes[k][r.registerA]
                        if ((kinds and BIT_OBJECT) != 0) readMask = readMask or BIT_OBJECT
                        if ((kinds and (BIT_INT or BIT_INT_LIT or BIT_ZERO)) != 0) readMask = readMask or BIT_INT
                    }
                }
                Opcode.IF_LTZ, Opcode.IF_GEZ, Opcode.IF_GTZ, Opcode.IF_LEZ -> {
                    val r = insn as OneRegisterInstruction
                    if (r.registerA == targetReg) readMask = readMask or BIT_INT
                }
                Opcode.AGET, Opcode.AGET_WIDE, Opcode.AGET_OBJECT, Opcode.AGET_BOOLEAN,
                Opcode.AGET_BYTE, Opcode.AGET_CHAR, Opcode.AGET_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerC == targetReg) readMask = readMask or BIT_INT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.APUT, Opcode.APUT_WIDE, Opcode.APUT_OBJECT, Opcode.APUT_BOOLEAN,
                Opcode.APUT_BYTE, Opcode.APUT_CHAR, Opcode.APUT_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerC == targetReg) readMask = readMask or BIT_INT
                    if (r.registerA == targetReg) {
                        val arrElem = if (r.registerB in cfg.arrayElems[k].indices) cfg.arrayElems[k][r.registerB] else ELEM_UNKNOWN
                        val valBit = when (op) {
                            Opcode.APUT_OBJECT -> BIT_OBJECT
                            Opcode.APUT_WIDE -> if (arrElem == ELEM_DOUBLE) BIT_DOUBLE else BIT_LONG
                            Opcode.APUT -> if (arrElem == ELEM_FLOAT) BIT_FLOAT else BIT_INT
                            else -> BIT_INT
                        }
                        readMask = readMask or valBit
                    }
                }
                Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
                Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.IPUT, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT, Opcode.IPUT_BOOLEAN,
                Opcode.IPUT_BYTE, Opcode.IPUT_CHAR, Opcode.IPUT_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (r.registerB == targetReg) readMask = readMask or BIT_OBJECT
                    if (r.registerA == targetReg && f != null) readMask = readMask or typeToKind(f.type).bit
                }
                Opcode.SPUT, Opcode.SPUT_WIDE, Opcode.SPUT_OBJECT, Opcode.SPUT_BOOLEAN,
                Opcode.SPUT_BYTE, Opcode.SPUT_CHAR, Opcode.SPUT_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (r.registerA == targetReg && f != null) readMask = readMask or typeToKind(f.type).bit
                }
                Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_SUPER, Opcode.INVOKE_DIRECT,
                Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE,
                Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_SUPER_RANGE, Opcode.INVOKE_DIRECT_RANGE,
                Opcode.INVOKE_STATIC_RANGE, Opcode.INVOKE_INTERFACE_RANGE -> {
                    val m = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    if (m != null) {
                        val isStaticCall = op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE
                        val argRegs = extractInvokeRegs(insn)
                        var regIdx = 0
                        if (!isStaticCall && regIdx < argRegs.size) {
                            if (argRegs[regIdx] == targetReg) readMask = readMask or BIT_OBJECT
                            regIdx++
                        }
                        for (pType in m.parameterTypes) {
                            val kind = typeToKind(pType.toString())
                            if (regIdx < argRegs.size) {
                                if (argRegs[regIdx] == targetReg) readMask = readMask or kind.bit
                                regIdx += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
                            }
                        }
                    }
                }
                Opcode.INVOKE_CUSTOM, Opcode.INVOKE_CUSTOM_RANGE -> {
                    val cs = (insn as? ReferenceInstruction)?.reference as? CallSiteReference
                    if (cs != null) {
                        val argRegs = extractInvokeRegs(insn)
                        var regIdx = 0
                        for (pType in cs.methodProto.parameterTypes) {
                            val kind = typeToKind(pType.toString())
                            if (regIdx < argRegs.size) {
                                if (argRegs[regIdx] == targetReg) readMask = readMask or kind.bit
                                regIdx += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
                            }
                        }
                    }
                }
                Opcode.CMPL_FLOAT, Opcode.CMPG_FLOAT -> {
                    val r = insn as ThreeRegisterInstruction
                    if (r.registerB == targetReg || r.registerC == targetReg) readMask = readMask or BIT_FLOAT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.CMPL_DOUBLE, Opcode.CMPG_DOUBLE -> {
                    val r = insn as ThreeRegisterInstruction
                    if (r.registerB == targetReg || r.registerC == targetReg) readMask = readMask or BIT_DOUBLE
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.CMP_LONG -> {
                    val r = insn as ThreeRegisterInstruction
                    if (r.registerB == targetReg || r.registerC == targetReg) readMask = readMask or BIT_LONG
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.NEG_INT, Opcode.NOT_INT, Opcode.INT_TO_LONG, Opcode.INT_TO_FLOAT, Opcode.INT_TO_DOUBLE,
                Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_INT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.NEG_LONG, Opcode.NOT_LONG, Opcode.LONG_TO_INT, Opcode.LONG_TO_FLOAT, Opcode.LONG_TO_DOUBLE -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_LONG
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.NEG_FLOAT, Opcode.FLOAT_TO_INT, Opcode.FLOAT_TO_LONG, Opcode.FLOAT_TO_DOUBLE -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_FLOAT
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.NEG_DOUBLE, Opcode.DOUBLE_TO_INT, Opcode.DOUBLE_TO_LONG, Opcode.DOUBLE_TO_FLOAT -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_DOUBLE
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.ADD_INT, Opcode.SUB_INT, Opcode.MUL_INT, Opcode.DIV_INT, Opcode.REM_INT,
                Opcode.AND_INT, Opcode.OR_INT, Opcode.XOR_INT, Opcode.SHL_INT, Opcode.SHR_INT, Opcode.USHR_INT,
                Opcode.ADD_LONG, Opcode.SUB_LONG, Opcode.MUL_LONG, Opcode.DIV_LONG, Opcode.REM_LONG,
                Opcode.AND_LONG, Opcode.OR_LONG, Opcode.XOR_LONG, Opcode.SHL_LONG, Opcode.SHR_LONG, Opcode.USHR_LONG,
                Opcode.ADD_FLOAT, Opcode.SUB_FLOAT, Opcode.MUL_FLOAT, Opcode.DIV_FLOAT, Opcode.REM_FLOAT,
                Opcode.ADD_DOUBLE, Opcode.SUB_DOUBLE, Opcode.MUL_DOUBLE, Opcode.DIV_DOUBLE, Opcode.REM_DOUBLE -> {
                    val r = insn as ThreeRegisterInstruction
                    val (leftK, rightK, _) = binaryOpSpec(op)
                    if (r.registerB == targetReg) readMask = readMask or leftK.bit
                    if (r.registerC == targetReg) readMask = readMask or rightK.bit
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.ADD_INT_2ADDR, Opcode.SUB_INT_2ADDR, Opcode.MUL_INT_2ADDR, Opcode.DIV_INT_2ADDR,
                Opcode.REM_INT_2ADDR, Opcode.AND_INT_2ADDR, Opcode.OR_INT_2ADDR, Opcode.XOR_INT_2ADDR,
                Opcode.SHL_INT_2ADDR, Opcode.SHR_INT_2ADDR, Opcode.USHR_INT_2ADDR,
                Opcode.ADD_LONG_2ADDR, Opcode.SUB_LONG_2ADDR, Opcode.MUL_LONG_2ADDR, Opcode.DIV_LONG_2ADDR,
                Opcode.REM_LONG_2ADDR, Opcode.AND_LONG_2ADDR, Opcode.OR_LONG_2ADDR, Opcode.XOR_LONG_2ADDR,
                Opcode.SHL_LONG_2ADDR, Opcode.SHR_LONG_2ADDR, Opcode.USHR_LONG_2ADDR,
                Opcode.ADD_FLOAT_2ADDR, Opcode.SUB_FLOAT_2ADDR, Opcode.MUL_FLOAT_2ADDR, Opcode.DIV_FLOAT_2ADDR, Opcode.REM_FLOAT_2ADDR,
                Opcode.ADD_DOUBLE_2ADDR, Opcode.SUB_DOUBLE_2ADDR, Opcode.MUL_DOUBLE_2ADDR, Opcode.DIV_DOUBLE_2ADDR, Opcode.REM_DOUBLE_2ADDR -> {
                    val r = insn as TwoRegisterInstruction
                    val (leftK, rightK, _) = binaryOpSpec(toBaseBinaryOp(op))
                    if (r.registerA == targetReg) readMask = readMask or leftK.bit
                    if (r.registerB == targetReg) readMask = readMask or rightK.bit
                    if (r.registerA == targetReg) overwritten = true
                }
                Opcode.ADD_INT_LIT16, Opcode.RSUB_INT, Opcode.MUL_INT_LIT16, Opcode.DIV_INT_LIT16,
                Opcode.REM_INT_LIT16, Opcode.AND_INT_LIT16, Opcode.OR_INT_LIT16, Opcode.XOR_INT_LIT16,
                Opcode.ADD_INT_LIT8, Opcode.RSUB_INT_LIT8, Opcode.MUL_INT_LIT8, Opcode.DIV_INT_LIT8,
                Opcode.REM_INT_LIT8, Opcode.AND_INT_LIT8, Opcode.OR_INT_LIT8, Opcode.XOR_INT_LIT8,
                Opcode.SHL_INT_LIT8, Opcode.SHR_INT_LIT8, Opcode.USHR_INT_LIT8 -> {
                    val r = insn as TwoRegisterInstruction
                    if (r.registerB == targetReg) readMask = readMask or BIT_INT
                    if (r.registerA == targetReg) overwritten = true
                }
                else -> Unit
            }

            if (!overwritten) {
                for (succ in cfg.successors[k]) {
                    if (!visited[succ]) {
                        visited[succ] = true
                        queue.addLast(succ)
                    }
                }
            }
        }
        return readMask
    }

    private fun translateMethodBody(
        mv: MethodVisitor,
        method: Method,
        registerCount: Int,
        instructions: List<Instruction>,
        tryBlocks: List<TryBlock<out ExceptionHandler>>
    ) {
        val offsetToIndex = HashMap<Int, Int>(instructions.size)
        val indexToOffset = IntArray(instructions.size)
        var cursor = 0
        for (i in instructions.indices) {
            offsetToIndex[cursor] = i
            indexToOffset[i] = cursor
            cursor += instructions[i].codeUnits
        }

        val packedPayloads = HashMap<Int, PackedSwitchPayload>()
        val sparsePayloads = HashMap<Int, SparseSwitchPayload>()
        val arrayPayloads = HashMap<Int, ArrayPayload>()
        for (i in instructions.indices) {
            val insn = instructions[i]
            if (insn is PackedSwitchPayload) packedPayloads[indexToOffset[i]] = insn
            if (insn is SparseSwitchPayload) sparsePayloads[indexToOffset[i]] = insn
            if (insn is ArrayPayload) arrayPayloads[indexToOffset[i]] = insn
        }

        val labels = HashMap<Int, Label>()
        fun snapOffset(rawOffset: Int): Int {
            if (rawOffset == cursor || offsetToIndex.containsKey(rawOffset)) return rawOffset
            if (rawOffset <= 0) return 0
            if (rawOffset > cursor) return cursor
            var best = cursor
            for (off in indexToOffset) {
                if (off >= rawOffset) {
                    best = off
                    break
                }
            }
            return best
        }
        fun labelAt(rawOffset: Int): Label = labels.getOrPut(snapOffset(rawOffset)) { Label() }

        for (i in instructions.indices) {
            val insn = instructions[i]
            if (insn is OffsetInstruction &&
                insn.opcode != Opcode.PACKED_SWITCH &&
                insn.opcode != Opcode.SPARSE_SWITCH &&
                insn.opcode != Opcode.FILL_ARRAY_DATA
            ) {
                labelAt(indexToOffset[i] + insn.codeOffset)
            }
        }
        for (tb in tryBlocks) {
            val start = snapOffset(tb.startCodeAddress)
            val end = snapOffset(tb.startCodeAddress + tb.codeUnitCount)
            if (start < end) {
                labelAt(start)
                labelAt(end)
                for (h in tb.exceptionHandlers) {
                    labelAt(h.handlerCodeAddress)
                }
            }
        }

        val handlerTrampolines = ArrayList<Pair<Label, Label>>()
        for (tb in tryBlocks) {
            val startOff = snapOffset(tb.startCodeAddress)
            val endOff = snapOffset(tb.startCodeAddress + tb.codeUnitCount)
            if (startOff >= endOff) continue
            val startLabel = labelAt(startOff)
            val endLabel = labelAt(endOff)
            for (handler in tb.exceptionHandlers) {
                val snappedHandlerOff = snapOffset(handler.handlerCodeAddress)
                val targetLabel = labelAt(snappedHandlerOff)
                val firstHandlerInsn = offsetToIndex[snappedHandlerOff]?.let { instructions.getOrNull(it) }
                val effectiveHandlerLabel = if (firstHandlerInsn?.opcode == Opcode.MOVE_EXCEPTION) {
                    targetLabel
                } else {
                    Label().also { tramp -> handlerTrampolines.add(tramp to targetLabel) }
                }
                val exInternal = handler.exceptionType?.let { toInternalName(it) }
                mv.visitTryCatchBlock(startLabel, endLabel, effectiveHandlerLabel, exInternal)
            }
        }

        val isStatic = (method.accessFlags and AccessFlags.STATIC.value) != 0
        val paramTypes = method.parameterTypes.map { it.toString() }
        val paramWidth = paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 } + if (isStatic) 0 else 1
        val firstParamReg = (registerCount - paramWidth).coerceAtLeast(0)
        val regCapacity = (registerCount + 8).coerceAtLeast(16)

        val cfg = buildCfgAndInferTypes(
            method = method,
            instructions = instructions,
            tryBlocks = tryBlocks,
            indexToOffset = indexToOffset,
            offsetToIndex = offsetToIndex,
            snapOffset = ::snapOffset,
            packedPayloads = packedPayloads,
            sparsePayloads = sparsePayloads,
            regCapacity = regCapacity,
            firstParamReg = firstParamReg,
            isStatic = isStatic,
            paramTypes = paramTypes
        )

        val liveKinds = Array(regCapacity) { RegKind.OBJECT }
        val pendingNews = arrayOfNulls<PendingNew>(regCapacity)
        var nextPendingId = 1

        fun clearRegState(reg: Int) {
            if (reg in pendingNews.indices) {
                pendingNews[reg] = null
            }
        }

        fun setLiveKind(reg: Int, kind: RegKind) {
            if (reg in liveKinds.indices) {
                liveKinds[reg] = kind
                pendingNews[reg] = null
            }
        }

        fun materializePendingNew(reg: Int) {
            if (reg !in pendingNews.indices) return
            val pending = pendingNews[reg] ?: return
            mv.visitTypeInsn(JvmOpcodes.NEW, pending.internalType)
            mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(reg, RegKind.OBJECT))
            pendingNews[reg] = null
            liveKinds[reg] = RegKind.OBJECT
        }

        fun pushObjectReg(reg: Int, insnIdx: Int) {
            if (reg in pendingNews.indices && pendingNews[reg] != null) {
                materializePendingNew(reg)
            }
            val cfgBits = if (insnIdx in cfg.inTypes.indices && reg in cfg.inTypes[insnIdx].indices) {
                cfg.inTypes[insnIdx][reg]
            } else 0
            if ((cfgBits and BIT_OBJECT) == 0 && (cfgBits and BIT_ZERO) != 0) {
                mv.visitInsn(JvmOpcodes.ACONST_NULL)
            } else {
                mv.visitVarInsn(JvmOpcodes.ALOAD, localSlot(reg, RegKind.OBJECT))
            }
        }

        fun pushTypedReg(reg: Int, expectedKind: RegKind, insnIdx: Int) {
            if (expectedKind == RegKind.OBJECT) {
                pushObjectReg(reg, insnIdx)
            } else {
                mv.visitVarInsn(loadOpcode(expectedKind), localSlot(reg, expectedKind))
            }
        }

        // Move incoming JVM parameters in REVERSE order so higher writes never clobber unread lower JVM slots
        data class ParamMove(val jvmSlot: Int, val dstReg: Int, val kind: RegKind)
        val paramMoves = ArrayList<ParamMove>(paramTypes.size + 1)
        var jvmParamSlot = 0
        var dalvikReg = firstParamReg
        if (!isStatic) {
            paramMoves.add(ParamMove(jvmParamSlot, dalvikReg, RegKind.OBJECT))
            jvmParamSlot += 1
            dalvikReg += 1
        }
        for (pType in paramTypes) {
            val kind = typeToKind(pType)
            val width = if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
            paramMoves.add(ParamMove(jvmParamSlot, dalvikReg, kind))
            jvmParamSlot += width
            dalvikReg += width
        }
        for (idx in paramMoves.indices.reversed()) {
            val pm = paramMoves[idx]
            val targetSlot = localSlot(pm.dstReg, pm.kind)
            if (targetSlot != pm.jvmSlot) {
                mv.visitVarInsn(loadOpcode(pm.kind), pm.jvmSlot)
                mv.visitVarInsn(storeOpcode(pm.kind), targetSlot)
            }
            setLiveKind(pm.dstReg, pm.kind)
        }

        val scratchSlot = (regCapacity + 2) * SLOTS_PER_REG
        val resultSlot = scratchSlot + 4
        var lastResultKind = RegKind.OBJECT

        for (i in instructions.indices) {
            val offset = indexToOffset[i]
            labels[offset]?.let { mv.visitLabel(it) }

            val insn = instructions[i]
            val op = insn.opcode

            if (insn is PackedSwitchPayload || insn is SparseSwitchPayload ||
                insn is ArrayPayload || op == Opcode.NOP || op == Opcode.ARRAY_PAYLOAD
            ) {
                continue
            }

            when (op) {
                Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    clearRegState(r.registerA)
                    val cfgSrc = if (r.registerB in cfg.inTypes[i].indices) cfg.inTypes[i][r.registerB] else 0
                    val wantedDst = collectReachableReadKinds(i, r.registerA, method, instructions, cfg)
                    var copied = false
                    if ((cfgSrc and BIT_FLOAT) != 0 || (wantedDst and BIT_FLOAT) != 0) {
                        if ((cfgSrc and (BIT_FLOAT or BIT_INT_LIT or BIT_ZERO)) != 0 || (wantedDst and BIT_FLOAT) != 0) {
                            mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                            mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                            setLiveKind(r.registerA, RegKind.FLOAT)
                            copied = true
                        }
                    }
                    if ((cfgSrc and BIT_OBJECT) != 0 && (cfgSrc and (BIT_INT or BIT_INT_LIT or BIT_ZERO)) == 0) {
                        pushObjectReg(r.registerB, i)
                        mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                        setLiveKind(r.registerA, RegKind.OBJECT)
                        copied = true
                    }
                    if (!copied || (cfgSrc and (BIT_INT or BIT_INT_LIT or BIT_ZERO)) != 0 || (wantedDst and BIT_INT) != 0) {
                        mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                        mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                        if (!copied) setLiveKind(r.registerA, RegKind.INT)
                    }
                }
                Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    clearRegState(r.registerA)
                    val cfgSrc = if (r.registerB in cfg.inTypes[i].indices) cfg.inTypes[i][r.registerB] else 0
                    val wantedDst = collectReachableReadKinds(i, r.registerA, method, instructions, cfg)
                    var copied = false
                    if ((cfgSrc and BIT_DOUBLE) != 0 || (wantedDst and BIT_DOUBLE) != 0) {
                        mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                        mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                        setLiveKind(r.registerA, RegKind.DOUBLE)
                        copied = true
                    }
                    if (!copied || (cfgSrc and (BIT_LONG or BIT_LONG_LIT or BIT_ZERO)) != 0 || (wantedDst and BIT_LONG) != 0) {
                        mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                        mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                        if (!copied) setLiveKind(r.registerA, RegKind.LONG)
                    }
                }
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val srcPending = if (r.registerB in pendingNews.indices) pendingNews[r.registerB] else null
                    if (srcPending != null && r.registerA in pendingNews.indices) {
                        pendingNews[r.registerA] = srcPending
                        liveKinds[r.registerA] = RegKind.OBJECT
                    } else {
                        pushObjectReg(r.registerB, i)
                        mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                        setLiveKind(r.registerA, RegKind.OBJECT)
                    }
                }
                Opcode.MOVE_RESULT -> {
                    val r = insn as OneRegisterInstruction
                    val kind = if (lastResultKind == RegKind.FLOAT) RegKind.FLOAT else RegKind.INT
                    mv.visitVarInsn(loadOpcode(kind), resultSlot)
                    mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
                    setLiveKind(r.registerA, kind)
                }
                Opcode.MOVE_RESULT_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    val kind = if (lastResultKind == RegKind.DOUBLE) RegKind.DOUBLE else RegKind.LONG
                    mv.visitVarInsn(loadOpcode(kind), resultSlot)
                    mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
                    setLiveKind(r.registerA, kind)
                }
                Opcode.MOVE_RESULT_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.ALOAD, resultSlot)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.MOVE_EXCEPTION -> {
                    val r = insn as OneRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.RETURN_VOID -> mv.visitInsn(JvmOpcodes.RETURN)
                Opcode.RETURN -> {
                    val r = insn as OneRegisterInstruction
                    val retKind = if (method.returnType == "F") RegKind.FLOAT else RegKind.INT
                    mv.visitVarInsn(loadOpcode(retKind), localSlot(r.registerA, retKind))
                    mv.visitInsn(returnOpcode(retKind))
                }
                Opcode.RETURN_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    val retKind = if (method.returnType == "D") RegKind.DOUBLE else RegKind.LONG
                    mv.visitVarInsn(loadOpcode(retKind), localSlot(r.registerA, retKind))
                    mv.visitInsn(returnOpcode(retKind))
                }
                Opcode.RETURN_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA, i)
                    mv.visitInsn(JvmOpcodes.ARETURN)
                }
                Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as NarrowLiteralInstruction).narrowLiteral
                    clearRegState(r.registerA)
                    val wanted = collectReachableReadKinds(i, r.registerA, method, instructions, cfg)
                    var emittedAny = false
                    if (lit == 0 && (wanted and BIT_OBJECT) != 0) {
                        mv.visitInsn(JvmOpcodes.ACONST_NULL)
                        mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                        setLiveKind(r.registerA, RegKind.OBJECT)
                        emittedAny = true
                    }
                    if ((wanted and BIT_FLOAT) != 0) {
                        val fVal = java.lang.Float.intBitsToFloat(lit)
                        mv.visitLdcInsn(fVal)
                        mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                        setLiveKind(r.registerA, RegKind.FLOAT)
                        emittedAny = true
                    }
                    if ((wanted and BIT_INT) != 0 || !emittedAny) {
                        pushInt(mv, lit)
                        mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                        if (!emittedAny) setLiveKind(r.registerA, RegKind.INT)
                    }
                }
                Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as WideLiteralInstruction).wideLiteral
                    clearRegState(r.registerA)
                    val wanted = collectReachableReadKinds(i, r.registerA, method, instructions, cfg)
                    var emittedAny = false
                    if ((wanted and BIT_DOUBLE) != 0) {
                        val dVal = java.lang.Double.longBitsToDouble(lit)
                        mv.visitLdcInsn(dVal)
                        mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                        setLiveKind(r.registerA, RegKind.DOUBLE)
                        emittedAny = true
                    }
                    if ((wanted and BIT_LONG) != 0 || !emittedAny) {
                        mv.visitLdcInsn(lit)
                        mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                        if (!emittedAny) setLiveKind(r.registerA, RegKind.LONG)
                    }
                }
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val r = insn as OneRegisterInstruction
                    val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string ?: ""
                    mv.visitLdcInsn(s)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.CONST_CLASS -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    val asmType = runCatching { AsmType.getType(typeDesc) }
                        .getOrElse { AsmType.getObjectType("java/lang/Object") }
                    mv.visitLdcInsn(asmType)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.MONITOR_ENTER -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA, i)
                    mv.visitInsn(JvmOpcodes.MONITORENTER)
                }
                Opcode.MONITOR_EXIT -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA, i)
                    mv.visitInsn(JvmOpcodes.MONITOREXIT)
                }
                Opcode.CHECK_CAST -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    pushObjectReg(r.registerA, i)
                    mv.visitTypeInsn(JvmOpcodes.CHECKCAST, toInternalName(typeDesc))
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.INSTANCE_OF -> {
                    val r = insn as TwoRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    pushObjectReg(r.registerB, i)
                    mv.visitTypeInsn(JvmOpcodes.INSTANCEOF, toInternalName(typeDesc))
                    mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                    setLiveKind(r.registerA, RegKind.INT)
                }
                Opcode.ARRAY_LENGTH -> {
                    val r = insn as TwoRegisterInstruction
                    pushObjectReg(r.registerB, i)
                    mv.visitInsn(JvmOpcodes.ARRAYLENGTH)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                    setLiveKind(r.registerA, RegKind.INT)
                }
                Opcode.NEW_INSTANCE -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    if (r.registerA in pendingNews.indices) {
                        pendingNews[r.registerA] = PendingNew(nextPendingId++, toInternalName(typeDesc))
                        liveKinds[r.registerA] = RegKind.OBJECT
                    }
                }
                Opcode.NEW_ARRAY -> {
                    val r = insn as TwoRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                    mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                    emitNewArray(mv, typeDesc)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(r.registerA, RegKind.OBJECT))
                    setLiveKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.FILLED_NEW_ARRAY, Opcode.FILLED_NEW_ARRAY_RANGE -> {
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                    val argRegs = extractInvokeRegs(insn)
                    pushInt(mv, argRegs.size)
                    emitNewArray(mv, typeDesc)
                    val elem = typeDesc.removePrefix("[")
                    val elemKind = typeToKind(elem)
                    val arrStore = when (elem) {
                        "J" -> JvmOpcodes.LASTORE
                        "F" -> JvmOpcodes.FASTORE
                        "D" -> JvmOpcodes.DASTORE
                        "Z", "B" -> JvmOpcodes.BASTORE
                        "C" -> JvmOpcodes.CASTORE
                        "S" -> JvmOpcodes.SASTORE
                        "I" -> JvmOpcodes.IASTORE
                        else -> JvmOpcodes.AASTORE
                    }
                    argRegs.forEachIndexed { idx, reg ->
                        mv.visitInsn(JvmOpcodes.DUP)
                        pushInt(mv, idx)
                        pushTypedReg(reg, elemKind, i)
                        mv.visitInsn(arrStore)
                    }
                    mv.visitVarInsn(JvmOpcodes.ASTORE, resultSlot)
                    lastResultKind = RegKind.OBJECT
                }
                Opcode.FILL_ARRAY_DATA -> {
                    val r = insn as OneRegisterInstruction
                    val payloadOffset = offset + (insn as OffsetInstruction).codeOffset
                    val payload = arrayPayloads[payloadOffset]
                    if (payload != null && payload.arrayElements.isNotEmpty() && payload.arrayElements.size <= 1024) {
                        val width = payload.elementWidth
                        val elemType = if (r.registerA in cfg.arrayElems[i].indices) cfg.arrayElems[i][r.registerA] else ELEM_UNKNOWN
                        val arrStore = when {
                            elemType == ELEM_FLOAT && width == 4 -> JvmOpcodes.FASTORE
                            elemType == ELEM_DOUBLE && width == 8 -> JvmOpcodes.DASTORE
                            elemType == ELEM_CHAR && width == 2 -> JvmOpcodes.CASTORE
                            width == 1 -> JvmOpcodes.BASTORE
                            width == 2 -> JvmOpcodes.SASTORE
                            width == 8 -> JvmOpcodes.LASTORE
                            else -> JvmOpcodes.IASTORE
                        }
                        payload.arrayElements.forEachIndexed { idx, num ->
                            pushObjectReg(r.registerA, i)
                            pushInt(mv, idx)
                            when (arrStore) {
                                JvmOpcodes.FASTORE -> mv.visitLdcInsn(java.lang.Float.intBitsToFloat(num.toInt()))
                                JvmOpcodes.DASTORE -> mv.visitLdcInsn(java.lang.Double.longBitsToDouble(num.toLong()))
                                JvmOpcodes.LASTORE -> mv.visitLdcInsn(num.toLong())
                                else -> pushInt(mv, num.toInt())
                            }
                            mv.visitInsn(arrStore)
                        }
                    }
                }
                Opcode.THROW -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA, i)
                    mv.visitInsn(JvmOpcodes.ATHROW)
                }
                Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32 -> {
                    val target = offset + (insn as OffsetInstruction).codeOffset
                    mv.visitJumpInsn(JvmOpcodes.GOTO, labelAt(target))
                }
                Opcode.PACKED_SWITCH -> {
                    val r = insn as OneRegisterInstruction
                    val payloadOffset = offset + (insn as OffsetInstruction).codeOffset
                    val payload = packedPayloads[payloadOffset]
                    if (payload != null && payload.switchElements.isNotEmpty()) {
                        val elems = payload.switchElements
                        val minKey = elems.first().key
                        val maxKey = elems.last().key
                        val span = maxKey.toLong() - minKey.toLong() + 1L
                        val dflt = labelAt(offset + insn.codeUnits)
                        if (span in 1L..4096L) {
                            val caseLabels = Array(span.toInt()) { dflt }
                            for (el in elems) {
                                val idx = el.key - minKey
                                if (idx in caseLabels.indices) {
                                    caseLabels[idx] = labelAt(offset + el.offset)
                                }
                            }
                            mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerA, RegKind.INT))
                            mv.visitTableSwitchInsn(minKey, maxKey, dflt, *caseLabels)
                        }
                    }
                }
                Opcode.SPARSE_SWITCH -> {
                    val r = insn as OneRegisterInstruction
                    val payloadOffset = offset + (insn as OffsetInstruction).codeOffset
                    val payload = sparsePayloads[payloadOffset]
                    if (payload != null && payload.switchElements.isNotEmpty()) {
                        val elems = payload.switchElements.sortedBy { it.key }
                        val keys = elems.map { it.key }.toIntArray()
                        val caseLabels = elems.map { labelAt(offset + it.offset) }.toTypedArray()
                        val dflt = labelAt(offset + insn.codeUnits)
                        mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerA, RegKind.INT))
                        mv.visitLookupSwitchInsn(dflt, keys, caseLabels)
                    }
                }
                Opcode.IF_EQ, Opcode.IF_NE, Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE -> {
                    val r = insn as TwoRegisterInstruction
                    val target = offset + (insn as OffsetInstruction).codeOffset
                    val tA = if (r.registerA in cfg.inTypes[i].indices) cfg.inTypes[i][r.registerA] else 0
                    val tB = if (r.registerB in cfg.inTypes[i].indices) cfg.inTypes[i][r.registerB] else 0
                    val aObjOnly = (tA and BIT_OBJECT) != 0 && (tA and (BIT_INT or BIT_INT_LIT)) == 0
                    val bObjOnly = (tB and BIT_OBJECT) != 0 && (tB and (BIT_INT or BIT_INT_LIT)) == 0
                    val aZeroOnly = (tA and BIT_ZERO) != 0 && (tA and (BIT_INT or BIT_INT_LIT)) == 0
                    val bZeroOnly = (tB and BIT_ZERO) != 0 && (tB and (BIT_INT or BIT_INT_LIT)) == 0
                    val useObjectCmp = (op == Opcode.IF_EQ || op == Opcode.IF_NE) &&
                        ((aObjOnly && (bObjOnly || bZeroOnly)) || (bObjOnly && (aObjOnly || aZeroOnly)) ||
                            (liveKinds.getOrNull(r.registerA) == RegKind.OBJECT && liveKinds.getOrNull(r.registerB) == RegKind.OBJECT))
                    if (useObjectCmp) {
                        pushObjectReg(r.registerA, i)
                        pushObjectReg(r.registerB, i)
                        mv.visitJumpInsn(
                            if (op == Opcode.IF_EQ) JvmOpcodes.IF_ACMPEQ else JvmOpcodes.IF_ACMPNE,
                            labelAt(target)
                        )
                    } else {
                        mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerA, RegKind.INT))
                        mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                        val jvmIf = when (op) {
                            Opcode.IF_EQ -> JvmOpcodes.IF_ICMPEQ
                            Opcode.IF_NE -> JvmOpcodes.IF_ICMPNE
                            Opcode.IF_LT -> JvmOpcodes.IF_ICMPLT
                            Opcode.IF_GE -> JvmOpcodes.IF_ICMPGE
                            Opcode.IF_GT -> JvmOpcodes.IF_ICMPGT
                            else -> JvmOpcodes.IF_ICMPLE
                        }
                        mv.visitJumpInsn(jvmIf, labelAt(target))
                    }
                }
                Opcode.IF_EQZ, Opcode.IF_NEZ, Opcode.IF_LTZ, Opcode.IF_GEZ, Opcode.IF_GTZ, Opcode.IF_LEZ -> {
                    val r = insn as OneRegisterInstruction
                    val target = offset + (insn as OffsetInstruction).codeOffset
                    val tA = if (r.registerA in cfg.inTypes[i].indices) cfg.inTypes[i][r.registerA] else 0
                    val definitivelyObj = (tA and BIT_OBJECT) != 0 && (tA and (BIT_INT or BIT_INT_LIT)) == 0
                    val liveObj = (tA and BIT_OBJECT) != 0 && liveKinds.getOrNull(r.registerA) == RegKind.OBJECT
                    val isObj = (op == Opcode.IF_EQZ || op == Opcode.IF_NEZ) && (definitivelyObj || liveObj)
                    if (isObj) {
                        pushObjectReg(r.registerA, i)
                        mv.visitJumpInsn(
                            if (op == Opcode.IF_EQZ) JvmOpcodes.IFNULL else JvmOpcodes.IFNONNULL,
                            labelAt(target)
                        )
                    } else {
                        mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerA, RegKind.INT))
                        val jvmIf = when (op) {
                            Opcode.IF_EQZ -> JvmOpcodes.IFEQ
                            Opcode.IF_NEZ -> JvmOpcodes.IFNE
                            Opcode.IF_LTZ -> JvmOpcodes.IFLT
                            Opcode.IF_GEZ -> JvmOpcodes.IFGE
                            Opcode.IF_GTZ -> JvmOpcodes.IFGT
                            else -> JvmOpcodes.IFLE
                        }
                        mv.visitJumpInsn(jvmIf, labelAt(target))
                    }
                }
                Opcode.AGET, Opcode.AGET_WIDE, Opcode.AGET_OBJECT, Opcode.AGET_BOOLEAN,
                Opcode.AGET_BYTE, Opcode.AGET_CHAR, Opcode.AGET_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    val arrElem = if (r.registerB in cfg.arrayElems[i].indices) cfg.arrayElems[i][r.registerB] else ELEM_UNKNOWN
                    pushObjectReg(r.registerB, i)
                    mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerC, RegKind.INT))
                    val (arrLoad, storeKind) = when (op) {
                        Opcode.AGET_WIDE -> if (arrElem == ELEM_DOUBLE) JvmOpcodes.DALOAD to RegKind.DOUBLE else JvmOpcodes.LALOAD to RegKind.LONG
                        Opcode.AGET_OBJECT -> JvmOpcodes.AALOAD to RegKind.OBJECT
                        Opcode.AGET_BOOLEAN, Opcode.AGET_BYTE -> JvmOpcodes.BALOAD to RegKind.INT
                        Opcode.AGET_CHAR -> JvmOpcodes.CALOAD to RegKind.INT
                        Opcode.AGET_SHORT -> JvmOpcodes.SALOAD to RegKind.INT
                        else -> if (arrElem == ELEM_FLOAT) JvmOpcodes.FALOAD to RegKind.FLOAT else JvmOpcodes.IALOAD to RegKind.INT
                    }
                    mv.visitInsn(arrLoad)
                    mv.visitVarInsn(storeOpcode(storeKind), localSlot(r.registerA, storeKind))
                    setLiveKind(r.registerA, storeKind)
                }
                Opcode.APUT, Opcode.APUT_WIDE, Opcode.APUT_OBJECT, Opcode.APUT_BOOLEAN,
                Opcode.APUT_BYTE, Opcode.APUT_CHAR, Opcode.APUT_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    val arrElem = if (r.registerB in cfg.arrayElems[i].indices) cfg.arrayElems[i][r.registerB] else ELEM_UNKNOWN
                    pushObjectReg(r.registerB, i)
                    mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerC, RegKind.INT))
                    val (loadKind, arrStore) = when (op) {
                        Opcode.APUT_WIDE -> if (arrElem == ELEM_DOUBLE) RegKind.DOUBLE to JvmOpcodes.DASTORE else RegKind.LONG to JvmOpcodes.LASTORE
                        Opcode.APUT_OBJECT -> RegKind.OBJECT to JvmOpcodes.AASTORE
                        Opcode.APUT_BOOLEAN, Opcode.APUT_BYTE -> RegKind.INT to JvmOpcodes.BASTORE
                        Opcode.APUT_CHAR -> RegKind.INT to JvmOpcodes.CASTORE
                        Opcode.APUT_SHORT -> RegKind.INT to JvmOpcodes.SASTORE
                        else -> if (arrElem == ELEM_FLOAT) RegKind.FLOAT to JvmOpcodes.FASTORE else RegKind.INT to JvmOpcodes.IASTORE
                    }
                    pushTypedReg(r.registerA, loadKind, i)
                    mv.visitInsn(arrStore)
                }
                Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
                Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        pushObjectReg(r.registerB, i)
                        mv.visitFieldInsn(JvmOpcodes.GETFIELD, toInternalName(f.definingClass), f.name, f.type)
                        mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
                        setLiveKind(r.registerA, kind)
                    }
                }
                Opcode.IPUT, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT, Opcode.IPUT_BOOLEAN,
                Opcode.IPUT_BYTE, Opcode.IPUT_CHAR, Opcode.IPUT_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        pushObjectReg(r.registerB, i)
                        pushTypedReg(r.registerA, kind, i)
                        mv.visitFieldInsn(JvmOpcodes.PUTFIELD, toInternalName(f.definingClass), f.name, f.type)
                    }
                }
                Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT, Opcode.SGET_BOOLEAN,
                Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        mv.visitFieldInsn(JvmOpcodes.GETSTATIC, toInternalName(f.definingClass), f.name, f.type)
                        mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
                        setLiveKind(r.registerA, kind)
                    }
                }
                Opcode.SPUT, Opcode.SPUT_WIDE, Opcode.SPUT_OBJECT, Opcode.SPUT_BOOLEAN,
                Opcode.SPUT_BYTE, Opcode.SPUT_CHAR, Opcode.SPUT_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        pushTypedReg(r.registerA, kind, i)
                        mv.visitFieldInsn(JvmOpcodes.PUTSTATIC, toInternalName(f.definingClass), f.name, f.type)
                    }
                }
                Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_SUPER, Opcode.INVOKE_DIRECT,
                Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE,
                Opcode.INVOKE_VIRTUAL_RANGE, Opcode.INVOKE_SUPER_RANGE, Opcode.INVOKE_DIRECT_RANGE,
                Opcode.INVOKE_STATIC_RANGE, Opcode.INVOKE_INTERFACE_RANGE -> {
                    val m = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    if (m != null) {
                        val isStaticCall = op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE
                        val argRegs = extractInvokeRegs(insn)
                        val mDesc = buildMethodDescriptor(m.parameterTypes.map { it.toString() }, m.returnType)
                        val ownerInternal = toInternalName(m.definingClass)

                        val receiverReg = if (!isStaticCall && argRegs.isNotEmpty()) argRegs[0] else -1
                        val pending = if (m.name == "<init>" && receiverReg in pendingNews.indices) pendingNews[receiverReg] else null

                        if (pending != null) {
                            mv.visitTypeInsn(JvmOpcodes.NEW, ownerInternal)
                            mv.visitInsn(JvmOpcodes.DUP)
                            var regIdx = 1
                            for (pType in m.parameterTypes) {
                                val kind = typeToKind(pType.toString())
                                if (regIdx < argRegs.size) {
                                    pushTypedReg(argRegs[regIdx], kind, i)
                                    regIdx += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
                                }
                            }
                            mv.visitMethodInsn(JvmOpcodes.INVOKESPECIAL, ownerInternal, "<init>", mDesc, false)
                            val aliasRegs = (0 until regCapacity).filter { pendingNews[it]?.id == pending.id }
                            for (idx in aliasRegs.indices) {
                                val aReg = aliasRegs[idx]
                                if (idx < aliasRegs.lastIndex) mv.visitInsn(JvmOpcodes.DUP)
                                mv.visitVarInsn(JvmOpcodes.ASTORE, localSlot(aReg, RegKind.OBJECT))
                                pendingNews[aReg] = null
                                liveKinds[aReg] = RegKind.OBJECT
                            }
                        } else {
                            var regIdx = 0
                            if (!isStaticCall && regIdx < argRegs.size) {
                                pushObjectReg(argRegs[regIdx], i)
                                regIdx++
                            }
                            for (pType in m.parameterTypes) {
                                val kind = typeToKind(pType.toString())
                                if (regIdx < argRegs.size) {
                                    pushTypedReg(argRegs[regIdx], kind, i)
                                    regIdx += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
                                }
                            }
                            val jvmInvoke = when (op) {
                                Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> JvmOpcodes.INVOKESTATIC
                                Opcode.INVOKE_DIRECT, Opcode.INVOKE_SUPER,
                                Opcode.INVOKE_DIRECT_RANGE, Opcode.INVOKE_SUPER_RANGE -> JvmOpcodes.INVOKESPECIAL
                                Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE -> JvmOpcodes.INVOKEINTERFACE
                                else -> JvmOpcodes.INVOKEVIRTUAL
                            }
                            mv.visitMethodInsn(
                                jvmInvoke,
                                ownerInternal,
                                m.name,
                                mDesc,
                                jvmInvoke == JvmOpcodes.INVOKEINTERFACE
                            )
                            if (m.returnType != "V") {
                                val rKind = typeToKind(m.returnType)
                                mv.visitVarInsn(storeOpcode(rKind), resultSlot)
                                lastResultKind = rKind
                            }
                        }
                    }
                }
                Opcode.INVOKE_CUSTOM, Opcode.INVOKE_CUSTOM_RANGE -> {
                    val cs = (insn as? ReferenceInstruction)?.reference as? CallSiteReference
                    if (cs != null) {
                        val argRegs = extractInvokeRegs(insn)
                        var regIdx = 0
                        for (pType in cs.methodProto.parameterTypes) {
                            val kind = typeToKind(pType.toString())
                            if (regIdx < argRegs.size) {
                                pushTypedReg(argRegs[regIdx], kind, i)
                                regIdx += if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
                            }
                        }
                        val callDesc = buildMethodDescriptor(
                            cs.methodProto.parameterTypes.map { it.toString() },
                            cs.methodProto.returnType
                        )
                        val bsmHandle = toAsmHandle(cs.methodHandle)
                        val bsmArgs = cs.extraArguments.mapNotNull { toAsmBsmArg(it) }.toTypedArray()
                        if (bsmHandle != null) {
                            mv.visitInvokeDynamicInsn(cs.methodName, callDesc, bsmHandle, *bsmArgs)
                            val retType = cs.methodProto.returnType
                            if (retType != "V") {
                                val rKind = typeToKind(retType)
                                mv.visitVarInsn(storeOpcode(rKind), resultSlot)
                                lastResultKind = rKind
                            }
                        } else {
                            // Pop pushed args if handle missing
                            for (pType in cs.methodProto.parameterTypes.reversed()) {
                                val k = typeToKind(pType.toString())
                                mv.visitInsn(if (k == RegKind.LONG || k == RegKind.DOUBLE) JvmOpcodes.POP2 else JvmOpcodes.POP)
                            }
                            val retType = cs.methodProto.returnType
                            if (retType != "V") {
                                emitDefaultPush(mv, retType)
                                val rKind = typeToKind(retType)
                                mv.visitVarInsn(storeOpcode(rKind), resultSlot)
                                lastResultKind = rKind
                            }
                        }
                    }
                }
                Opcode.INVOKE_POLYMORPHIC, Opcode.INVOKE_POLYMORPHIC_RANGE -> {
                    mv.visitInsn(JvmOpcodes.ACONST_NULL)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, resultSlot)
                    lastResultKind = RegKind.OBJECT
                }
                Opcode.CMPL_FLOAT, Opcode.CMPG_FLOAT -> {
                    val r = insn as ThreeRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                    mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerC, RegKind.FLOAT))
                    mv.visitInsn(if (op == Opcode.CMPL_FLOAT) JvmOpcodes.FCMPL else JvmOpcodes.FCMPG)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                    setLiveKind(r.registerA, RegKind.INT)
                }
                Opcode.CMPL_DOUBLE, Opcode.CMPG_DOUBLE -> {
                    val r = insn as ThreeRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                    mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerC, RegKind.DOUBLE))
                    mv.visitInsn(if (op == Opcode.CMPL_DOUBLE) JvmOpcodes.DCMPL else JvmOpcodes.DCMPG)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                    setLiveKind(r.registerA, RegKind.INT)
                }
                Opcode.CMP_LONG -> {
                    val r = insn as ThreeRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                    mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerC, RegKind.LONG))
                    mv.visitInsn(JvmOpcodes.LCMP)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                    setLiveKind(r.registerA, RegKind.INT)
                }
                Opcode.NEG_INT, Opcode.NOT_INT, Opcode.INT_TO_LONG, Opcode.INT_TO_FLOAT, Opcode.INT_TO_DOUBLE,
                Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT,
                Opcode.NEG_LONG, Opcode.NOT_LONG, Opcode.LONG_TO_INT, Opcode.LONG_TO_FLOAT, Opcode.LONG_TO_DOUBLE,
                Opcode.NEG_FLOAT, Opcode.FLOAT_TO_INT, Opcode.FLOAT_TO_LONG, Opcode.FLOAT_TO_DOUBLE,
                Opcode.NEG_DOUBLE, Opcode.DOUBLE_TO_INT, Opcode.DOUBLE_TO_LONG, Opcode.DOUBLE_TO_FLOAT -> {
                    val r = insn as TwoRegisterInstruction
                    emitUnaryOp(mv, op, r, ::setLiveKind)
                }
                Opcode.ADD_INT, Opcode.SUB_INT, Opcode.MUL_INT, Opcode.DIV_INT, Opcode.REM_INT,
                Opcode.AND_INT, Opcode.OR_INT, Opcode.XOR_INT, Opcode.SHL_INT, Opcode.SHR_INT, Opcode.USHR_INT,
                Opcode.ADD_LONG, Opcode.SUB_LONG, Opcode.MUL_LONG, Opcode.DIV_LONG, Opcode.REM_LONG,
                Opcode.AND_LONG, Opcode.OR_LONG, Opcode.XOR_LONG, Opcode.SHL_LONG, Opcode.SHR_LONG, Opcode.USHR_LONG,
                Opcode.ADD_FLOAT, Opcode.SUB_FLOAT, Opcode.MUL_FLOAT, Opcode.DIV_FLOAT, Opcode.REM_FLOAT,
                Opcode.ADD_DOUBLE, Opcode.SUB_DOUBLE, Opcode.MUL_DOUBLE, Opcode.DIV_DOUBLE, Opcode.REM_DOUBLE -> {
                    emitBinary3Reg(mv, op, insn as ThreeRegisterInstruction, ::setLiveKind)
                }
                Opcode.ADD_INT_2ADDR, Opcode.SUB_INT_2ADDR, Opcode.MUL_INT_2ADDR, Opcode.DIV_INT_2ADDR,
                Opcode.REM_INT_2ADDR, Opcode.AND_INT_2ADDR, Opcode.OR_INT_2ADDR, Opcode.XOR_INT_2ADDR,
                Opcode.SHL_INT_2ADDR, Opcode.SHR_INT_2ADDR, Opcode.USHR_INT_2ADDR,
                Opcode.ADD_LONG_2ADDR, Opcode.SUB_LONG_2ADDR, Opcode.MUL_LONG_2ADDR, Opcode.DIV_LONG_2ADDR,
                Opcode.REM_LONG_2ADDR, Opcode.AND_LONG_2ADDR, Opcode.OR_LONG_2ADDR, Opcode.XOR_LONG_2ADDR,
                Opcode.SHL_LONG_2ADDR, Opcode.SHR_LONG_2ADDR, Opcode.USHR_LONG_2ADDR,
                Opcode.ADD_FLOAT_2ADDR, Opcode.SUB_FLOAT_2ADDR, Opcode.MUL_FLOAT_2ADDR, Opcode.DIV_FLOAT_2ADDR, Opcode.REM_FLOAT_2ADDR,
                Opcode.ADD_DOUBLE_2ADDR, Opcode.SUB_DOUBLE_2ADDR, Opcode.MUL_DOUBLE_2ADDR, Opcode.DIV_DOUBLE_2ADDR, Opcode.REM_DOUBLE_2ADDR -> {
                    emitBinary2Addr(mv, op, insn as TwoRegisterInstruction, ::setLiveKind)
                }
                Opcode.ADD_INT_LIT16, Opcode.RSUB_INT, Opcode.MUL_INT_LIT16, Opcode.DIV_INT_LIT16,
                Opcode.REM_INT_LIT16, Opcode.AND_INT_LIT16, Opcode.OR_INT_LIT16, Opcode.XOR_INT_LIT16,
                Opcode.ADD_INT_LIT8, Opcode.RSUB_INT_LIT8, Opcode.MUL_INT_LIT8, Opcode.DIV_INT_LIT8,
                Opcode.REM_INT_LIT8, Opcode.AND_INT_LIT8, Opcode.OR_INT_LIT8, Opcode.XOR_INT_LIT8,
                Opcode.SHL_INT_LIT8, Opcode.SHR_INT_LIT8, Opcode.USHR_INT_LIT8 -> {
                    emitBinaryLit(mv, op, insn as TwoRegisterInstruction, (insn as NarrowLiteralInstruction).narrowLiteral, ::setLiveKind)
                }
                else -> Unit
            }
        }

        // Visit any end-of-method label (try/catch blocks extending to total code units)
        labels[cursor]?.let { mv.visitLabel(it) }

        val lastOp = instructions.lastOrNull {
            it !is PackedSwitchPayload && it !is SparseSwitchPayload &&
                it !is ArrayPayload && it.opcode != Opcode.ARRAY_PAYLOAD
        }?.opcode
        val endsWithTerminator = lastOp == Opcode.RETURN_VOID || lastOp == Opcode.RETURN ||
            lastOp == Opcode.RETURN_WIDE || lastOp == Opcode.RETURN_OBJECT ||
            lastOp == Opcode.THROW || lastOp == Opcode.GOTO ||
            lastOp == Opcode.GOTO_16 || lastOp == Opcode.GOTO_32
        val needsEndReturn = !endsWithTerminator || labels.containsKey(cursor)

        if (handlerTrampolines.isNotEmpty()) {
            val afterTrampolines = Label()
            if (needsEndReturn) {
                mv.visitJumpInsn(JvmOpcodes.GOTO, afterTrampolines)
            }
            for ((trampolineLabel, targetLabel) in handlerTrampolines) {
                mv.visitLabel(trampolineLabel)
                mv.visitInsn(JvmOpcodes.POP)
                mv.visitJumpInsn(JvmOpcodes.GOTO, targetLabel)
            }
            if (needsEndReturn) {
                mv.visitLabel(afterTrampolines)
                emitDefaultReturn(mv, method.returnType)
            }
        } else if (needsEndReturn) {
            emitDefaultReturn(mv, method.returnType)
        }
    }

    private fun toAsmHandle(mh: MethodHandleReference?): Handle? {
        mh ?: return null
        val tag = when (mh.methodHandleType) {
            MethodHandleType.STATIC_PUT -> JvmOpcodes.H_PUTSTATIC
            MethodHandleType.STATIC_GET -> JvmOpcodes.H_GETSTATIC
            MethodHandleType.INSTANCE_PUT -> JvmOpcodes.H_PUTFIELD
            MethodHandleType.INSTANCE_GET -> JvmOpcodes.H_GETFIELD
            MethodHandleType.INVOKE_STATIC -> JvmOpcodes.H_INVOKESTATIC
            MethodHandleType.INVOKE_INSTANCE -> JvmOpcodes.H_INVOKEVIRTUAL
            MethodHandleType.INVOKE_CONSTRUCTOR -> JvmOpcodes.H_NEWINVOKESPECIAL
            MethodHandleType.INVOKE_DIRECT -> JvmOpcodes.H_INVOKESPECIAL
            MethodHandleType.INVOKE_INTERFACE -> JvmOpcodes.H_INVOKEINTERFACE
            else -> return null
        }
        return when (val member = mh.memberReference) {
            is MethodReference -> Handle(
                tag,
                toInternalName(member.definingClass),
                member.name,
                buildMethodDescriptor(member.parameterTypes.map { it.toString() }, member.returnType),
                tag == JvmOpcodes.H_INVOKEINTERFACE
            )
            is FieldReference -> Handle(
                tag,
                toInternalName(member.definingClass),
                member.name,
                member.type,
                false
            )
            else -> null
        }
    }

    private fun toAsmBsmArg(ev: EncodedValue): Any? {
        return when (ev) {
            is StringEncodedValue -> ev.value
            is IntEncodedValue -> ev.value
            is FloatEncodedValue -> ev.value
            is LongEncodedValue -> ev.value
            is DoubleEncodedValue -> ev.value
            is TypeEncodedValue -> runCatching { AsmType.getType(ev.value) }.getOrNull()
            is MethodTypeEncodedValue -> runCatching {
                val p = ev.value
                AsmType.getMethodType(buildMethodDescriptor(p.parameterTypes.map { it.toString() }, p.returnType))
            }.getOrNull()
            is MethodHandleEncodedValue -> toAsmHandle(ev.value)
            else -> null
        }
    }

    private fun emitDefaultPush(mv: MethodVisitor, desc: String) {
        when (desc) {
            "J" -> mv.visitInsn(JvmOpcodes.LCONST_0)
            "F" -> mv.visitInsn(JvmOpcodes.FCONST_0)
            "D" -> mv.visitInsn(JvmOpcodes.DCONST_0)
            "Z", "B", "S", "C", "I" -> mv.visitInsn(JvmOpcodes.ICONST_0)
            else -> mv.visitInsn(JvmOpcodes.ACONST_NULL)
        }
    }

    private fun emitDefaultReturn(mv: MethodVisitor, returnType: String) {
        when (returnType) {
            "V" -> mv.visitInsn(JvmOpcodes.RETURN)
            "J" -> {
                mv.visitInsn(JvmOpcodes.LCONST_0)
                mv.visitInsn(JvmOpcodes.LRETURN)
            }
            "F" -> {
                mv.visitInsn(JvmOpcodes.FCONST_0)
                mv.visitInsn(JvmOpcodes.FRETURN)
            }
            "D" -> {
                mv.visitInsn(JvmOpcodes.DCONST_0)
                mv.visitInsn(JvmOpcodes.DRETURN)
            }
            "Z", "B", "S", "C", "I" -> {
                mv.visitInsn(JvmOpcodes.ICONST_0)
                mv.visitInsn(JvmOpcodes.IRETURN)
            }
            else -> {
                mv.visitInsn(JvmOpcodes.ACONST_NULL)
                mv.visitInsn(JvmOpcodes.ARETURN)
            }
        }
    }

    private fun extractInvokeRegs(insn: Instruction): IntArray {
        return when (insn) {
            is Instruction35c -> {
                val arr = IntArray(insn.registerCount)
                if (insn.registerCount > 0) arr[0] = insn.registerC
                if (insn.registerCount > 1) arr[1] = insn.registerD
                if (insn.registerCount > 2) arr[2] = insn.registerE
                if (insn.registerCount > 3) arr[3] = insn.registerF
                if (insn.registerCount > 4) arr[4] = insn.registerG
                arr
            }
            is Instruction3rc -> IntArray(insn.registerCount) { idx -> insn.startRegister + idx }
            else -> IntArray(0)
        }
    }

    private fun emitUnaryOp(
        mv: MethodVisitor,
        op: Opcode,
        r: TwoRegisterInstruction,
        setKind: (Int, RegKind) -> Unit
    ) {
        when (op) {
            Opcode.NEG_INT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(JvmOpcodes.INEG)
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.NOT_INT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(JvmOpcodes.ICONST_M1)
                mv.visitInsn(JvmOpcodes.IXOR)
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.INT_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(JvmOpcodes.I2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                setKind(r.registerA, RegKind.LONG)
            }
            Opcode.INT_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(JvmOpcodes.I2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                setKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.INT_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(JvmOpcodes.I2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                setKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
                mv.visitInsn(
                    when (op) {
                        Opcode.INT_TO_BYTE -> JvmOpcodes.I2B
                        Opcode.INT_TO_CHAR -> JvmOpcodes.I2C
                        else -> JvmOpcodes.I2S
                    }
                )
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.NEG_LONG -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                mv.visitInsn(JvmOpcodes.LNEG)
                mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                setKind(r.registerA, RegKind.LONG)
            }
            Opcode.NOT_LONG -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                mv.visitLdcInsn(-1L)
                mv.visitInsn(JvmOpcodes.LXOR)
                mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                setKind(r.registerA, RegKind.LONG)
            }
            Opcode.LONG_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                mv.visitInsn(JvmOpcodes.L2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.LONG_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                mv.visitInsn(JvmOpcodes.L2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                setKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.LONG_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, localSlot(r.registerB, RegKind.LONG))
                mv.visitInsn(JvmOpcodes.L2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                setKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.NEG_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                mv.visitInsn(JvmOpcodes.FNEG)
                mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                setKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.FLOAT_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                mv.visitInsn(JvmOpcodes.F2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.FLOAT_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                mv.visitInsn(JvmOpcodes.F2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                setKind(r.registerA, RegKind.LONG)
            }
            Opcode.FLOAT_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, localSlot(r.registerB, RegKind.FLOAT))
                mv.visitInsn(JvmOpcodes.F2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                setKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.NEG_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                mv.visitInsn(JvmOpcodes.DNEG)
                mv.visitVarInsn(JvmOpcodes.DSTORE, localSlot(r.registerA, RegKind.DOUBLE))
                setKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.DOUBLE_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                mv.visitInsn(JvmOpcodes.D2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
                setKind(r.registerA, RegKind.INT)
            }
            Opcode.DOUBLE_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                mv.visitInsn(JvmOpcodes.D2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, localSlot(r.registerA, RegKind.LONG))
                setKind(r.registerA, RegKind.LONG)
            }
            Opcode.DOUBLE_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, localSlot(r.registerB, RegKind.DOUBLE))
                mv.visitInsn(JvmOpcodes.D2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, localSlot(r.registerA, RegKind.FLOAT))
                setKind(r.registerA, RegKind.FLOAT)
            }
            else -> Unit
        }
    }

    private fun emitBinary3Reg(
        mv: MethodVisitor,
        op: Opcode,
        r: ThreeRegisterInstruction,
        setKind: (Int, RegKind) -> Unit
    ) {
        val (kind, rightKind, jvmOp) = binaryOpSpec(op)
        mv.visitVarInsn(loadOpcode(kind), localSlot(r.registerB, kind))
        mv.visitVarInsn(loadOpcode(rightKind), localSlot(r.registerC, rightKind))
        mv.visitInsn(jvmOp)
        mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
        setKind(r.registerA, kind)
    }

    private fun toBaseBinaryOp(op: Opcode): Opcode = when (op) {
        Opcode.ADD_INT_2ADDR -> Opcode.ADD_INT
        Opcode.SUB_INT_2ADDR -> Opcode.SUB_INT
        Opcode.MUL_INT_2ADDR -> Opcode.MUL_INT
        Opcode.DIV_INT_2ADDR -> Opcode.DIV_INT
        Opcode.REM_INT_2ADDR -> Opcode.REM_INT
        Opcode.AND_INT_2ADDR -> Opcode.AND_INT
        Opcode.OR_INT_2ADDR -> Opcode.OR_INT
        Opcode.XOR_INT_2ADDR -> Opcode.XOR_INT
        Opcode.SHL_INT_2ADDR -> Opcode.SHL_INT
        Opcode.SHR_INT_2ADDR -> Opcode.SHR_INT
        Opcode.USHR_INT_2ADDR -> Opcode.USHR_INT
        Opcode.ADD_LONG_2ADDR -> Opcode.ADD_LONG
        Opcode.SUB_LONG_2ADDR -> Opcode.SUB_LONG
        Opcode.MUL_LONG_2ADDR -> Opcode.MUL_LONG
        Opcode.DIV_LONG_2ADDR -> Opcode.DIV_LONG
        Opcode.REM_LONG_2ADDR -> Opcode.REM_LONG
        Opcode.AND_LONG_2ADDR -> Opcode.AND_LONG
        Opcode.OR_LONG_2ADDR -> Opcode.OR_LONG
        Opcode.XOR_LONG_2ADDR -> Opcode.XOR_LONG
        Opcode.SHL_LONG_2ADDR -> Opcode.SHL_LONG
        Opcode.SHR_LONG_2ADDR -> Opcode.SHR_LONG
        Opcode.USHR_LONG_2ADDR -> Opcode.USHR_LONG
        Opcode.ADD_FLOAT_2ADDR -> Opcode.ADD_FLOAT
        Opcode.SUB_FLOAT_2ADDR -> Opcode.SUB_FLOAT
        Opcode.MUL_FLOAT_2ADDR -> Opcode.MUL_FLOAT
        Opcode.DIV_FLOAT_2ADDR -> Opcode.DIV_FLOAT
        Opcode.REM_FLOAT_2ADDR -> Opcode.REM_FLOAT
        Opcode.ADD_DOUBLE_2ADDR -> Opcode.ADD_DOUBLE
        Opcode.SUB_DOUBLE_2ADDR -> Opcode.SUB_DOUBLE
        Opcode.MUL_DOUBLE_2ADDR -> Opcode.MUL_DOUBLE
        Opcode.DIV_DOUBLE_2ADDR -> Opcode.DIV_DOUBLE
        else -> Opcode.REM_DOUBLE
    }

    private fun emitBinary2Addr(
        mv: MethodVisitor,
        op: Opcode,
        r: TwoRegisterInstruction,
        setKind: (Int, RegKind) -> Unit
    ) {
        val (kind, rightKind, jvmOp) = binaryOpSpec(toBaseBinaryOp(op))
        mv.visitVarInsn(loadOpcode(kind), localSlot(r.registerA, kind))
        mv.visitVarInsn(loadOpcode(rightKind), localSlot(r.registerB, rightKind))
        mv.visitInsn(jvmOp)
        mv.visitVarInsn(storeOpcode(kind), localSlot(r.registerA, kind))
        setKind(r.registerA, kind)
    }

    private fun emitBinaryLit(
        mv: MethodVisitor,
        op: Opcode,
        r: TwoRegisterInstruction,
        lit: Int,
        setKind: (Int, RegKind) -> Unit
    ) {
        if (op == Opcode.RSUB_INT || op == Opcode.RSUB_INT_LIT8) {
            pushInt(mv, lit)
            mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
            mv.visitInsn(JvmOpcodes.ISUB)
        } else {
            mv.visitVarInsn(JvmOpcodes.ILOAD, localSlot(r.registerB, RegKind.INT))
            pushInt(mv, lit)
            val jvmOp = when (op) {
                Opcode.ADD_INT_LIT16, Opcode.ADD_INT_LIT8 -> JvmOpcodes.IADD
                Opcode.MUL_INT_LIT16, Opcode.MUL_INT_LIT8 -> JvmOpcodes.IMUL
                Opcode.DIV_INT_LIT16, Opcode.DIV_INT_LIT8 -> JvmOpcodes.IDIV
                Opcode.REM_INT_LIT16, Opcode.REM_INT_LIT8 -> JvmOpcodes.IREM
                Opcode.AND_INT_LIT16, Opcode.AND_INT_LIT8 -> JvmOpcodes.IAND
                Opcode.OR_INT_LIT16, Opcode.OR_INT_LIT8 -> JvmOpcodes.IOR
                Opcode.XOR_INT_LIT16, Opcode.XOR_INT_LIT8 -> JvmOpcodes.IXOR
                Opcode.SHL_INT_LIT8 -> JvmOpcodes.ISHL
                Opcode.SHR_INT_LIT8 -> JvmOpcodes.ISHR
                else -> JvmOpcodes.IUSHR
            }
            mv.visitInsn(jvmOp)
        }
        mv.visitVarInsn(JvmOpcodes.ISTORE, localSlot(r.registerA, RegKind.INT))
        setKind(r.registerA, RegKind.INT)
    }

    private fun binaryOpSpec(op: Opcode): Triple<RegKind, RegKind, Int> {
        return when (op) {
            Opcode.ADD_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IADD)
            Opcode.SUB_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.ISUB)
            Opcode.MUL_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IMUL)
            Opcode.DIV_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IDIV)
            Opcode.REM_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IREM)
            Opcode.AND_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IAND)
            Opcode.OR_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IOR)
            Opcode.XOR_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IXOR)
            Opcode.SHL_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.ISHL)
            Opcode.SHR_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.ISHR)
            Opcode.USHR_INT -> Triple(RegKind.INT, RegKind.INT, JvmOpcodes.IUSHR)

            Opcode.ADD_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LADD)
            Opcode.SUB_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LSUB)
            Opcode.MUL_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LMUL)
            Opcode.DIV_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LDIV)
            Opcode.REM_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LREM)
            Opcode.AND_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LAND)
            Opcode.OR_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LOR)
            Opcode.XOR_LONG -> Triple(RegKind.LONG, RegKind.LONG, JvmOpcodes.LXOR)
            Opcode.SHL_LONG -> Triple(RegKind.LONG, RegKind.INT, JvmOpcodes.LSHL)
            Opcode.SHR_LONG -> Triple(RegKind.LONG, RegKind.INT, JvmOpcodes.LSHR)
            Opcode.USHR_LONG -> Triple(RegKind.LONG, RegKind.INT, JvmOpcodes.LUSHR)

            Opcode.ADD_FLOAT -> Triple(RegKind.FLOAT, RegKind.FLOAT, JvmOpcodes.FADD)
            Opcode.SUB_FLOAT -> Triple(RegKind.FLOAT, RegKind.FLOAT, JvmOpcodes.FSUB)
            Opcode.MUL_FLOAT -> Triple(RegKind.FLOAT, RegKind.FLOAT, JvmOpcodes.FMUL)
            Opcode.DIV_FLOAT -> Triple(RegKind.FLOAT, RegKind.FLOAT, JvmOpcodes.FDIV)
            Opcode.REM_FLOAT -> Triple(RegKind.FLOAT, RegKind.FLOAT, JvmOpcodes.FREM)

            Opcode.ADD_DOUBLE -> Triple(RegKind.DOUBLE, RegKind.DOUBLE, JvmOpcodes.DADD)
            Opcode.SUB_DOUBLE -> Triple(RegKind.DOUBLE, RegKind.DOUBLE, JvmOpcodes.DSUB)
            Opcode.MUL_DOUBLE -> Triple(RegKind.DOUBLE, RegKind.DOUBLE, JvmOpcodes.DMUL)
            Opcode.DIV_DOUBLE -> Triple(RegKind.DOUBLE, RegKind.DOUBLE, JvmOpcodes.DDIV)
            else -> Triple(RegKind.DOUBLE, RegKind.DOUBLE, JvmOpcodes.DREM)
        }
    }

    private fun emitNewArray(mv: MethodVisitor, arrayDescriptor: String) {
        val elem = arrayDescriptor.removePrefix("[")
        when (elem) {
            "Z" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_BOOLEAN)
            "B" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_BYTE)
            "S" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_SHORT)
            "C" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_CHAR)
            "I" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_INT)
            "J" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_LONG)
            "F" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_FLOAT)
            "D" -> mv.visitIntInsn(JvmOpcodes.NEWARRAY, JvmOpcodes.T_DOUBLE)
            else -> mv.visitTypeInsn(JvmOpcodes.ANEWARRAY, toInternalName(elem))
        }
    }

    private fun emitUnsupportedStub(mv: MethodVisitor) {
        mv.visitTypeInsn(JvmOpcodes.NEW, "java/lang/UnsupportedOperationException")
        mv.visitInsn(JvmOpcodes.DUP)
        mv.visitLdcInsn("JaDec: Lihat tab Smali untuk detail instruksi metode ini")
        mv.visitMethodInsn(
            JvmOpcodes.INVOKESPECIAL,
            "java/lang/UnsupportedOperationException",
            "<init>",
            "(Ljava/lang/String;)V",
            false
        )
        mv.visitInsn(JvmOpcodes.ATHROW)
    }

    private fun pushInt(mv: MethodVisitor, value: Int) {
        when (value) {
            in -1..5 -> mv.visitInsn(JvmOpcodes.ICONST_0 + value)
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(JvmOpcodes.BIPUSH, value)
            in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(JvmOpcodes.SIPUSH, value)
            else -> mv.visitLdcInsn(value)
        }
    }

    private fun descriptorToElemKind(elemDesc: String): Int = when (elemDesc) {
        "F" -> ELEM_FLOAT
        "D" -> ELEM_DOUBLE
        "J" -> ELEM_LONG
        "C" -> ELEM_CHAR
        "S" -> ELEM_SHORT
        "Z", "B" -> ELEM_BYTE
        "I" -> ELEM_INT
        else -> if (elemDesc.isNotEmpty()) ELEM_OBJECT else ELEM_UNKNOWN
    }

    private fun typeToKind(desc: String): RegKind = when (desc) {
        "J" -> RegKind.LONG
        "F" -> RegKind.FLOAT
        "D" -> RegKind.DOUBLE
        "Z", "B", "S", "C", "I" -> RegKind.INT
        else -> RegKind.OBJECT
    }

    private fun loadOpcode(kind: RegKind): Int = when (kind) {
        RegKind.INT -> JvmOpcodes.ILOAD
        RegKind.LONG -> JvmOpcodes.LLOAD
        RegKind.FLOAT -> JvmOpcodes.FLOAD
        RegKind.DOUBLE -> JvmOpcodes.DLOAD
        RegKind.OBJECT -> JvmOpcodes.ALOAD
    }

    private fun storeOpcode(kind: RegKind): Int = when (kind) {
        RegKind.INT -> JvmOpcodes.ISTORE
        RegKind.LONG -> JvmOpcodes.LSTORE
        RegKind.FLOAT -> JvmOpcodes.FSTORE
        RegKind.DOUBLE -> JvmOpcodes.DSTORE
        RegKind.OBJECT -> JvmOpcodes.ASTORE
    }

    private fun returnOpcode(kind: RegKind): Int = when (kind) {
        RegKind.INT -> JvmOpcodes.IRETURN
        RegKind.LONG -> JvmOpcodes.LRETURN
        RegKind.FLOAT -> JvmOpcodes.FRETURN
        RegKind.DOUBLE -> JvmOpcodes.DRETURN
        RegKind.OBJECT -> JvmOpcodes.ARETURN
    }

    private fun buildMethodDescriptor(params: List<String>, returnType: String): String =
        params.joinToString(prefix = "(", postfix = ")$returnType", separator = "")

    private fun toInternalName(descriptor: String): String {
        return if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            descriptor.substring(1, descriptor.length - 1)
        } else {
            descriptor
        }
    }

    private fun mapClassAccessFlags(flags: Int): Int {
        var out = JvmOpcodes.ACC_SUPER
        if ((flags and AccessFlags.PUBLIC.value) != 0) out = out or JvmOpcodes.ACC_PUBLIC
        if ((flags and AccessFlags.FINAL.value) != 0) out = out or JvmOpcodes.ACC_FINAL
        if ((flags and AccessFlags.INTERFACE.value) != 0) out = out or JvmOpcodes.ACC_INTERFACE
        if ((flags and AccessFlags.ABSTRACT.value) != 0) out = out or JvmOpcodes.ACC_ABSTRACT
        if ((flags and AccessFlags.SYNTHETIC.value) != 0) out = out or JvmOpcodes.ACC_SYNTHETIC
        if ((flags and AccessFlags.ANNOTATION.value) != 0) out = out or JvmOpcodes.ACC_ANNOTATION
        if ((flags and AccessFlags.ENUM.value) != 0) out = out or JvmOpcodes.ACC_ENUM
        return out
    }

    private fun mapMemberAccessFlags(flags: Int): Int {
        var out = 0
        if ((flags and AccessFlags.PUBLIC.value) != 0) out = out or JvmOpcodes.ACC_PUBLIC
        if ((flags and AccessFlags.PRIVATE.value) != 0) out = out or JvmOpcodes.ACC_PRIVATE
        if ((flags and AccessFlags.PROTECTED.value) != 0) out = out or JvmOpcodes.ACC_PROTECTED
        if ((flags and AccessFlags.STATIC.value) != 0) out = out or JvmOpcodes.ACC_STATIC
        if ((flags and AccessFlags.FINAL.value) != 0) out = out or JvmOpcodes.ACC_FINAL
        if ((flags and AccessFlags.SYNCHRONIZED.value) != 0) out = out or JvmOpcodes.ACC_SYNCHRONIZED
        if ((flags and AccessFlags.VOLATILE.value) != 0) out = out or JvmOpcodes.ACC_VOLATILE
        if ((flags and AccessFlags.TRANSIENT.value) != 0) out = out or JvmOpcodes.ACC_TRANSIENT
        if ((flags and AccessFlags.NATIVE.value) != 0) out = out or JvmOpcodes.ACC_NATIVE
        if ((flags and AccessFlags.ABSTRACT.value) != 0) out = out or JvmOpcodes.ACC_ABSTRACT
        if ((flags and AccessFlags.STRICTFP.value) != 0) out = out or JvmOpcodes.ACC_STRICT
        if ((flags and AccessFlags.SYNTHETIC.value) != 0) out = out or JvmOpcodes.ACC_SYNTHETIC
        return out
    }
}
