package com.jadec.shinuan.ecc.engine

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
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
import com.android.tools.smali.dexlib2.iface.instruction.formats.ArrayPayload
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc
import com.android.tools.smali.dexlib2.iface.instruction.formats.PackedSwitchPayload
import com.android.tools.smali.dexlib2.iface.instruction.formats.SparseSwitchPayload
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.AnnotationVisibility
import com.android.tools.smali.dexlib2.iface.Annotation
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
import com.android.tools.smali.dexlib2.iface.value.ShortEncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import com.android.tools.smali.dexlib2.iface.value.TypeEncodedValue
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Type as AsmType
import org.objectweb.asm.Opcodes as JvmOpcodes

/**
 * Translates a single Dalvik [ClassDef] directly into an in-memory JVM `.class` byte array
 * using ASM [ClassWriter.COMPUTE_MAXS] so CFR can decompile one class at a time with <4 MB heap.
 */
object SingleClassDexToJvmEmitter {

    private enum class RegKind {
        INT, LONG, FLOAT, DOUBLE, OBJECT
    }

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

        val recorder = RecordingMethodVisitor()
        recorder.visitCode()
        val translatedOk = runCatching {
            translateMethodBody(
                mv = recorder,
                method = method,
                registerCount = impl.registerCount.coerceAtLeast(1),
                instructions = impl.instructions.toList(),
                tryBlocks = impl.tryBlocks.toList()
            )
        }.isSuccess

        val mv = cw.visitMethod(access, method.name, desc, methodSig, methodThrows)
        emitMethodMetadata(mv, method)
        if (!translatedOk) {
            mv.visitCode()
            emitUnsupportedStub(mv, method.returnType)
            mv.visitMaxs(4, (impl.registerCount + 4) * 2 + 6)
            mv.visitEnd()
            return
        }

        recorder.replay(mv)
        if (computeMaxs) {
            mv.visitMaxs(0, 0)
        } else {
            mv.visitMaxs(24, (impl.registerCount + 8) * 2 + 8)
        }
        mv.visitEnd()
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

    private fun translateMethodBody(
        mv: MethodVisitor,
        method: Method,
        registerCount: Int,
        instructions: List<Instruction>,
        tryBlocks: List<com.android.tools.smali.dexlib2.iface.TryBlock<out com.android.tools.smali.dexlib2.iface.ExceptionHandler>>
    ) {
        // Compute code unit offsets for every instruction
        val offsetToIndex = HashMap<Int, Int>(instructions.size)
        val indexToOffset = IntArray(instructions.size)
        var cursor = 0
        for (i in instructions.indices) {
            offsetToIndex[cursor] = i
            indexToOffset[i] = cursor
            cursor += instructions[i].codeUnits
        }

        // Pre-index switch & array payloads
        val packedPayloads = HashMap<Int, PackedSwitchPayload>()
        val sparsePayloads = HashMap<Int, SparseSwitchPayload>()
        val arrayPayloads = HashMap<Int, ArrayPayload>()
        for (i in instructions.indices) {
            val insn = instructions[i]
            if (insn is PackedSwitchPayload) packedPayloads[indexToOffset[i]] = insn
            if (insn is SparseSwitchPayload) sparsePayloads[indexToOffset[i]] = insn
            if (insn is ArrayPayload) arrayPayloads[indexToOffset[i]] = insn
        }

        // Labels for jump targets & try/catch bounds (snapped to valid visited offsets)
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

        // Emit try-catch table upfront (only valid ranges with start < end).
        // If a catch handler does not begin with MOVE_EXCEPTION (e.g. catch (Exception ignored)),
        // route it through a POP+GOTO trampoline placed after the try body so JVM stack stays balanced.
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

        // Map Dalvik registers to JVM local slots (step 2 per register to avoid 64-bit collisions)
        val isStatic = (method.accessFlags and AccessFlags.STATIC.value) != 0
        val paramTypes = method.parameterTypes.map { it.toString() }
        val paramWidth = paramTypes.sumOf { if (it == "J" || it == "D") 2 else 1 } + if (isStatic) 0 else 1
        val firstParamReg = (registerCount - paramWidth).coerceAtLeast(0)

        // Track known register kinds + zero-literal (potential null) tracking
        val regCapacity = (registerCount + 8).coerceAtLeast(16)
        val regKinds = Array(regCapacity) { RegKind.OBJECT }
        val zeroLiteralRegs = BooleanArray(regCapacity)

        fun setKind(reg: Int, kind: RegKind, isZeroLit: Boolean = false) {
            if (reg in regKinds.indices) {
                regKinds[reg] = kind
                zeroLiteralRegs[reg] = isZeroLit
            }
        }
        fun kindOf(reg: Int, defaultKind: RegKind = RegKind.INT): RegKind =
            if (reg in regKinds.indices) regKinds[reg] else defaultKind
        fun pushObjectReg(reg: Int) {
            if (reg in zeroLiteralRegs.indices && zeroLiteralRegs[reg] && regKinds[reg] != RegKind.OBJECT) {
                mv.visitInsn(JvmOpcodes.ACONST_NULL)
            } else {
                mv.visitVarInsn(JvmOpcodes.ALOAD, reg * 2)
            }
        }

        // Move incoming JVM parameters into our normalized Dalvik local slots (reg * 2)
        var jvmParamSlot = 0
        var dalvikReg = firstParamReg
        if (!isStatic) {
            if (dalvikReg * 2 != jvmParamSlot) {
                mv.visitVarInsn(JvmOpcodes.ALOAD, jvmParamSlot)
                mv.visitVarInsn(JvmOpcodes.ASTORE, dalvikReg * 2)
            }
            setKind(dalvikReg, RegKind.OBJECT)
            jvmParamSlot += 1
            dalvikReg += 1
        }
        for (pType in paramTypes) {
            val kind = typeToKind(pType)
            val width = if (kind == RegKind.LONG || kind == RegKind.DOUBLE) 2 else 1
            if (dalvikReg * 2 != jvmParamSlot) {
                mv.visitVarInsn(loadOpcode(kind), jvmParamSlot)
                mv.visitVarInsn(storeOpcode(kind), dalvikReg * 2)
            }
            setKind(dalvikReg, kind)
            jvmParamSlot += width
            dalvikReg += width
        }

        // Reserve high scratch slots above all possible registers
        val scratchSlot = (regCapacity + 2) * 2
        val resultSlot = scratchSlot + 2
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
                    val kind = kindOf(r.registerB, RegKind.INT)
                    val isZero = r.registerB in zeroLiteralRegs.indices && zeroLiteralRegs[r.registerB]
                    mv.visitVarInsn(loadOpcode(kind), r.registerB * 2)
                    mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                    setKind(r.registerA, kind, isZeroLit = isZero)
                }
                Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16 -> {
                    val r = insn as TwoRegisterInstruction
                    val kind = if (kindOf(r.registerB, RegKind.LONG) == RegKind.DOUBLE) RegKind.DOUBLE else RegKind.LONG
                    mv.visitVarInsn(loadOpcode(kind), r.registerB * 2)
                    mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                    setKind(r.registerA, kind)
                }
                Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16 -> {
                    val r = insn as TwoRegisterInstruction
                    pushObjectReg(r.registerB)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.MOVE_RESULT -> {
                    val r = insn as OneRegisterInstruction
                    val kind = if (lastResultKind == RegKind.FLOAT) RegKind.FLOAT else RegKind.INT
                    mv.visitVarInsn(loadOpcode(kind), resultSlot)
                    mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                    setKind(r.registerA, kind)
                }
                Opcode.MOVE_RESULT_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    val kind = if (lastResultKind == RegKind.DOUBLE) RegKind.DOUBLE else RegKind.LONG
                    mv.visitVarInsn(loadOpcode(kind), resultSlot)
                    mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                    setKind(r.registerA, kind)
                }
                Opcode.MOVE_RESULT_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.ALOAD, resultSlot)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.MOVE_EXCEPTION -> {
                    val r = insn as OneRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.RETURN_VOID -> mv.visitInsn(JvmOpcodes.RETURN)
                Opcode.RETURN -> {
                    val r = insn as OneRegisterInstruction
                    val retKind = typeToKind(method.returnType)
                    val loadKind = if (retKind == RegKind.FLOAT) RegKind.FLOAT else RegKind.INT
                    mv.visitVarInsn(loadOpcode(loadKind), r.registerA * 2)
                    mv.visitInsn(returnOpcode(loadKind))
                }
                Opcode.RETURN_WIDE -> {
                    val r = insn as OneRegisterInstruction
                    val retKind = typeToKind(method.returnType)
                    val loadKind = if (retKind == RegKind.DOUBLE) RegKind.DOUBLE else RegKind.LONG
                    mv.visitVarInsn(loadOpcode(loadKind), r.registerA * 2)
                    mv.visitInsn(returnOpcode(loadKind))
                }
                Opcode.RETURN_OBJECT -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA)
                    mv.visitInsn(JvmOpcodes.ARETURN)
                }
                Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as NarrowLiteralInstruction).narrowLiteral
                    pushInt(mv, lit)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT, isZeroLit = (lit == 0))
                }
                Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16 -> {
                    val r = insn as OneRegisterInstruction
                    val lit = (insn as WideLiteralInstruction).wideLiteral
                    mv.visitLdcInsn(lit)
                    mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.LONG)
                }
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val r = insn as OneRegisterInstruction
                    val s = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string ?: ""
                    mv.visitLdcInsn(s)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.CONST_CLASS -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    val asmType = runCatching { org.objectweb.asm.Type.getType(typeDesc) }
                        .getOrElse { org.objectweb.asm.Type.getObjectType("java/lang/Object") }
                    mv.visitLdcInsn(asmType)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.MONITOR_ENTER -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA)
                    mv.visitInsn(JvmOpcodes.MONITORENTER)
                }
                Opcode.MONITOR_EXIT -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA)
                    mv.visitInsn(JvmOpcodes.MONITOREXIT)
                }
                Opcode.CHECK_CAST -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    pushObjectReg(r.registerA)
                    mv.visitTypeInsn(JvmOpcodes.CHECKCAST, toInternalName(typeDesc))
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.INSTANCE_OF -> {
                    val r = insn as TwoRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    pushObjectReg(r.registerB)
                    mv.visitTypeInsn(JvmOpcodes.INSTANCEOF, toInternalName(typeDesc))
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT)
                }
                Opcode.ARRAY_LENGTH -> {
                    val r = insn as TwoRegisterInstruction
                    pushObjectReg(r.registerB)
                    mv.visitInsn(JvmOpcodes.ARRAYLENGTH)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT)
                }
                Opcode.NEW_INSTANCE -> {
                    val r = insn as OneRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "Ljava/lang/Object;"
                    mv.visitTypeInsn(JvmOpcodes.NEW, toInternalName(typeDesc))
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
                }
                Opcode.NEW_ARRAY -> {
                    val r = insn as TwoRegisterInstruction
                    val typeDesc = ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ?: "[Ljava/lang/Object;"
                    mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                    emitNewArray(mv, typeDesc)
                    mv.visitVarInsn(JvmOpcodes.ASTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.OBJECT)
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
                        if (elemKind == RegKind.OBJECT) pushObjectReg(reg)
                        else mv.visitVarInsn(loadOpcode(elemKind), reg * 2)
                        mv.visitInsn(arrStore)
                    }
                    mv.visitVarInsn(JvmOpcodes.ASTORE, resultSlot)
                    lastResultKind = RegKind.OBJECT
                }
                Opcode.FILL_ARRAY_DATA -> {
                    val r = insn as OneRegisterInstruction
                    val payloadOffset = offset + (insn as OffsetInstruction).codeOffset
                    val payload = arrayPayloads[payloadOffset]
                    if (payload != null && payload.arrayElements.isNotEmpty() && payload.arrayElements.size <= 256) {
                        val width = payload.elementWidth
                        val arrStore = when (width) {
                            1 -> JvmOpcodes.BASTORE
                            2 -> JvmOpcodes.SASTORE
                            8 -> JvmOpcodes.LASTORE
                            else -> JvmOpcodes.IASTORE
                        }
                        payload.arrayElements.forEachIndexed { idx, num ->
                            pushObjectReg(r.registerA)
                            pushInt(mv, idx)
                            if (width == 8) mv.visitLdcInsn(num.toLong()) else pushInt(mv, num.toInt())
                            mv.visitInsn(arrStore)
                        }
                    }
                }
                Opcode.THROW -> {
                    val r = insn as OneRegisterInstruction
                    pushObjectReg(r.registerA)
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
                            mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerA * 2)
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
                        mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerA * 2)
                        mv.visitLookupSwitchInsn(dflt, keys, caseLabels)
                    }
                }
                Opcode.IF_EQ, Opcode.IF_NE, Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE -> {
                    val r = insn as TwoRegisterInstruction
                    val target = offset + (insn as OffsetInstruction).codeOffset
                    val aObj = kindOf(r.registerA, RegKind.INT) == RegKind.OBJECT
                    val bObj = kindOf(r.registerB, RegKind.INT) == RegKind.OBJECT
                    val useObjectCmp = (op == Opcode.IF_EQ || op == Opcode.IF_NE) &&
                        ((aObj && bObj) || (aObj && zeroLiteralRegs.getOrElse(r.registerB) { false }) ||
                            (bObj && zeroLiteralRegs.getOrElse(r.registerA) { false }))
                    if (useObjectCmp) {
                        pushObjectReg(r.registerA)
                        pushObjectReg(r.registerB)
                        mv.visitJumpInsn(
                            if (op == Opcode.IF_EQ) JvmOpcodes.IF_ACMPEQ else JvmOpcodes.IF_ACMPNE,
                            labelAt(target)
                        )
                    } else {
                        mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerA * 2)
                        mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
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
                    val isObj = kindOf(r.registerA, RegKind.INT) == RegKind.OBJECT &&
                        (op == Opcode.IF_EQZ || op == Opcode.IF_NEZ)
                    if (isObj) {
                        pushObjectReg(r.registerA)
                        mv.visitJumpInsn(
                            if (op == Opcode.IF_EQZ) JvmOpcodes.IFNULL else JvmOpcodes.IFNONNULL,
                            labelAt(target)
                        )
                    } else {
                        mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerA * 2)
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
                    pushObjectReg(r.registerB)
                    mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerC * 2)
                    val (arrLoad, storeKind) = when (op) {
                        Opcode.AGET_WIDE -> JvmOpcodes.LALOAD to RegKind.LONG
                        Opcode.AGET_OBJECT -> JvmOpcodes.AALOAD to RegKind.OBJECT
                        Opcode.AGET_BOOLEAN, Opcode.AGET_BYTE -> JvmOpcodes.BALOAD to RegKind.INT
                        Opcode.AGET_CHAR -> JvmOpcodes.CALOAD to RegKind.INT
                        Opcode.AGET_SHORT -> JvmOpcodes.SALOAD to RegKind.INT
                        else -> JvmOpcodes.IALOAD to RegKind.INT
                    }
                    mv.visitInsn(arrLoad)
                    mv.visitVarInsn(storeOpcode(storeKind), r.registerA * 2)
                    setKind(r.registerA, storeKind)
                }
                Opcode.APUT, Opcode.APUT_WIDE, Opcode.APUT_OBJECT, Opcode.APUT_BOOLEAN,
                Opcode.APUT_BYTE, Opcode.APUT_CHAR, Opcode.APUT_SHORT -> {
                    val r = insn as ThreeRegisterInstruction
                    pushObjectReg(r.registerB)
                    mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerC * 2)
                    val (loadKind, arrStore) = when (op) {
                        Opcode.APUT_WIDE -> RegKind.LONG to JvmOpcodes.LASTORE
                        Opcode.APUT_OBJECT -> RegKind.OBJECT to JvmOpcodes.AASTORE
                        Opcode.APUT_BOOLEAN, Opcode.APUT_BYTE -> RegKind.INT to JvmOpcodes.BASTORE
                        Opcode.APUT_CHAR -> RegKind.INT to JvmOpcodes.CASTORE
                        Opcode.APUT_SHORT -> RegKind.INT to JvmOpcodes.SASTORE
                        else -> RegKind.INT to JvmOpcodes.IASTORE
                    }
                    if (loadKind == RegKind.OBJECT) pushObjectReg(r.registerA)
                    else mv.visitVarInsn(loadOpcode(loadKind), r.registerA * 2)
                    mv.visitInsn(arrStore)
                }
                Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
                Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        pushObjectReg(r.registerB)
                        mv.visitFieldInsn(JvmOpcodes.GETFIELD, toInternalName(f.definingClass), f.name, f.type)
                        mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                        setKind(r.registerA, kind)
                    }
                }
                Opcode.IPUT, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT, Opcode.IPUT_BOOLEAN,
                Opcode.IPUT_BYTE, Opcode.IPUT_CHAR, Opcode.IPUT_SHORT -> {
                    val r = insn as TwoRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        pushObjectReg(r.registerB)
                        if (kind == RegKind.OBJECT) pushObjectReg(r.registerA)
                        else mv.visitVarInsn(loadOpcode(kind), r.registerA * 2)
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
                        mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
                        setKind(r.registerA, kind)
                    }
                }
                Opcode.SPUT, Opcode.SPUT_WIDE, Opcode.SPUT_OBJECT, Opcode.SPUT_BOOLEAN,
                Opcode.SPUT_BYTE, Opcode.SPUT_CHAR, Opcode.SPUT_SHORT -> {
                    val r = insn as OneRegisterInstruction
                    val f = (insn as? ReferenceInstruction)?.reference as? FieldReference
                    if (f != null) {
                        val kind = typeToKind(f.type)
                        if (kind == RegKind.OBJECT) pushObjectReg(r.registerA)
                        else mv.visitVarInsn(loadOpcode(kind), r.registerA * 2)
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
                        var regIdx = 0
                        if (!isStaticCall && regIdx < argRegs.size) {
                            pushObjectReg(argRegs[regIdx])
                            regIdx++
                        }
                        for (pType in m.parameterTypes) {
                            val kind = typeToKind(pType.toString())
                            if (regIdx < argRegs.size) {
                                if (kind == RegKind.OBJECT) pushObjectReg(argRegs[regIdx])
                                else mv.visitVarInsn(loadOpcode(kind), argRegs[regIdx] * 2)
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
                        val mDesc = buildMethodDescriptor(m.parameterTypes.map { it.toString() }, m.returnType)
                        mv.visitMethodInsn(
                            jvmInvoke,
                            toInternalName(m.definingClass),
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
                Opcode.INVOKE_CUSTOM, Opcode.INVOKE_CUSTOM_RANGE -> {
                    val cs = (insn as? ReferenceInstruction)?.reference as? CallSiteReference
                    if (cs != null) {
                        val retType = cs.methodProto.returnType
                        if (retType != "V") {
                            if (retType == "Ljava/lang/String;") {
                                mv.visitLdcInsn(cs.methodName)
                                mv.visitVarInsn(JvmOpcodes.ASTORE, resultSlot)
                                lastResultKind = RegKind.OBJECT
                            } else if (typeToKind(retType) == RegKind.OBJECT) {
                                mv.visitInsn(JvmOpcodes.ACONST_NULL)
                                mv.visitVarInsn(JvmOpcodes.ASTORE, resultSlot)
                                lastResultKind = RegKind.OBJECT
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
                    mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerB * 2)
                    mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerC * 2)
                    mv.visitInsn(if (op == Opcode.CMPL_FLOAT) JvmOpcodes.FCMPL else JvmOpcodes.FCMPG)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT)
                }
                Opcode.CMPL_DOUBLE, Opcode.CMPG_DOUBLE -> {
                    val r = insn as ThreeRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerB * 2)
                    mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerC * 2)
                    mv.visitInsn(if (op == Opcode.CMPL_DOUBLE) JvmOpcodes.DCMPL else JvmOpcodes.DCMPG)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT)
                }
                Opcode.CMP_LONG -> {
                    val r = insn as ThreeRegisterInstruction
                    mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                    mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerC * 2)
                    mv.visitInsn(JvmOpcodes.LCMP)
                    mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                    setKind(r.registerA, RegKind.INT)
                }
                Opcode.NEG_INT, Opcode.NOT_INT, Opcode.INT_TO_LONG, Opcode.INT_TO_FLOAT, Opcode.INT_TO_DOUBLE,
                Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT,
                Opcode.NEG_LONG, Opcode.NOT_LONG, Opcode.LONG_TO_INT, Opcode.LONG_TO_FLOAT, Opcode.LONG_TO_DOUBLE,
                Opcode.NEG_FLOAT, Opcode.FLOAT_TO_INT, Opcode.FLOAT_TO_LONG, Opcode.FLOAT_TO_DOUBLE,
                Opcode.NEG_DOUBLE, Opcode.DOUBLE_TO_INT, Opcode.DOUBLE_TO_LONG, Opcode.DOUBLE_TO_FLOAT -> {
                    val r = insn as TwoRegisterInstruction
                    emitUnaryOp(mv, op, r, regKinds, zeroLiteralRegs)
                }
                Opcode.ADD_INT, Opcode.SUB_INT, Opcode.MUL_INT, Opcode.DIV_INT, Opcode.REM_INT,
                Opcode.AND_INT, Opcode.OR_INT, Opcode.XOR_INT, Opcode.SHL_INT, Opcode.SHR_INT, Opcode.USHR_INT,
                Opcode.ADD_LONG, Opcode.SUB_LONG, Opcode.MUL_LONG, Opcode.DIV_LONG, Opcode.REM_LONG,
                Opcode.AND_LONG, Opcode.OR_LONG, Opcode.XOR_LONG, Opcode.SHL_LONG, Opcode.SHR_LONG, Opcode.USHR_LONG,
                Opcode.ADD_FLOAT, Opcode.SUB_FLOAT, Opcode.MUL_FLOAT, Opcode.DIV_FLOAT, Opcode.REM_FLOAT,
                Opcode.ADD_DOUBLE, Opcode.SUB_DOUBLE, Opcode.MUL_DOUBLE, Opcode.DIV_DOUBLE, Opcode.REM_DOUBLE -> {
                    emitBinary3Reg(mv, op, insn as ThreeRegisterInstruction, regKinds, zeroLiteralRegs)
                }
                Opcode.ADD_INT_2ADDR, Opcode.SUB_INT_2ADDR, Opcode.MUL_INT_2ADDR, Opcode.DIV_INT_2ADDR,
                Opcode.REM_INT_2ADDR, Opcode.AND_INT_2ADDR, Opcode.OR_INT_2ADDR, Opcode.XOR_INT_2ADDR,
                Opcode.SHL_INT_2ADDR, Opcode.SHR_INT_2ADDR, Opcode.USHR_INT_2ADDR,
                Opcode.ADD_LONG_2ADDR, Opcode.SUB_LONG_2ADDR, Opcode.MUL_LONG_2ADDR, Opcode.DIV_LONG_2ADDR,
                Opcode.REM_LONG_2ADDR, Opcode.AND_LONG_2ADDR, Opcode.OR_LONG_2ADDR, Opcode.XOR_LONG_2ADDR,
                Opcode.SHL_LONG_2ADDR, Opcode.SHR_LONG_2ADDR, Opcode.USHR_LONG_2ADDR,
                Opcode.ADD_FLOAT_2ADDR, Opcode.SUB_FLOAT_2ADDR, Opcode.MUL_FLOAT_2ADDR, Opcode.DIV_FLOAT_2ADDR, Opcode.REM_FLOAT_2ADDR,
                Opcode.ADD_DOUBLE_2ADDR, Opcode.SUB_DOUBLE_2ADDR, Opcode.MUL_DOUBLE_2ADDR, Opcode.DIV_DOUBLE_2ADDR, Opcode.REM_DOUBLE_2ADDR -> {
                    emitBinary2Addr(mv, op, insn as TwoRegisterInstruction, regKinds, zeroLiteralRegs)
                }
                Opcode.ADD_INT_LIT16, Opcode.RSUB_INT, Opcode.MUL_INT_LIT16, Opcode.DIV_INT_LIT16,
                Opcode.REM_INT_LIT16, Opcode.AND_INT_LIT16, Opcode.OR_INT_LIT16, Opcode.XOR_INT_LIT16,
                Opcode.ADD_INT_LIT8, Opcode.RSUB_INT_LIT8, Opcode.MUL_INT_LIT8, Opcode.DIV_INT_LIT8,
                Opcode.REM_INT_LIT8, Opcode.AND_INT_LIT8, Opcode.OR_INT_LIT8, Opcode.XOR_INT_LIT8,
                Opcode.SHL_INT_LIT8, Opcode.SHR_INT_LIT8, Opcode.USHR_INT_LIT8 -> {
                    emitBinaryLit(mv, op, insn as TwoRegisterInstruction, (insn as NarrowLiteralInstruction).narrowLiteral, regKinds, zeroLiteralRegs)
                }
                else -> Unit
            }
        }

        // Visit any end-of-method label (try/catch blocks extending to total code units)
        labels[cursor]?.let { mv.visitLabel(it) }

        if (handlerTrampolines.isNotEmpty()) {
            val afterTrampolines = Label()
            val lastOp = instructions.lastOrNull()?.opcode
            val endsWithTerminator = lastOp == Opcode.RETURN_VOID || lastOp == Opcode.RETURN ||
                lastOp == Opcode.RETURN_WIDE || lastOp == Opcode.RETURN_OBJECT ||
                lastOp == Opcode.THROW || lastOp == Opcode.GOTO ||
                lastOp == Opcode.GOTO_16 || lastOp == Opcode.GOTO_32
            if (!endsWithTerminator) {
                mv.visitJumpInsn(JvmOpcodes.GOTO, afterTrampolines)
            }
            for ((trampolineLabel, targetLabel) in handlerTrampolines) {
                mv.visitLabel(trampolineLabel)
                mv.visitInsn(JvmOpcodes.POP)
                mv.visitJumpInsn(JvmOpcodes.GOTO, targetLabel)
            }
            if (!endsWithTerminator) {
                mv.visitLabel(afterTrampolines)
                if (method.returnType == "V") {
                    mv.visitInsn(JvmOpcodes.RETURN)
                } else {
                    emitUnsupportedStub(mv, method.returnType)
                }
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
        regKinds: Array<RegKind>,
        zeroLiteralRegs: BooleanArray
    ) {
        fun updateKind(reg: Int, kind: RegKind) {
            if (reg in regKinds.indices) {
                regKinds[reg] = kind
                zeroLiteralRegs[reg] = false
            }
        }
        when (op) {
            Opcode.NEG_INT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.INEG)
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.NOT_INT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.ICONST_M1)
                mv.visitInsn(JvmOpcodes.IXOR)
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.INT_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.I2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.LONG)
            }
            Opcode.INT_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.I2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.INT_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.I2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.INT_TO_BYTE, Opcode.INT_TO_CHAR, Opcode.INT_TO_SHORT -> {
                mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
                mv.visitInsn(
                    when (op) {
                        Opcode.INT_TO_BYTE -> JvmOpcodes.I2B
                        Opcode.INT_TO_CHAR -> JvmOpcodes.I2C
                        else -> JvmOpcodes.I2S
                    }
                )
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.NEG_LONG -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.LNEG)
                mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.LONG)
            }
            Opcode.NOT_LONG -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                mv.visitLdcInsn(-1L)
                mv.visitInsn(JvmOpcodes.LXOR)
                mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.LONG)
            }
            Opcode.LONG_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.L2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.LONG_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.L2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.LONG_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.LLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.L2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.NEG_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.FNEG)
                mv.visitVarInsn(JvmOpcodes.FSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.FLOAT)
            }
            Opcode.FLOAT_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.F2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.FLOAT_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.F2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.LONG)
            }
            Opcode.FLOAT_TO_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.FLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.F2D)
                mv.visitVarInsn(JvmOpcodes.DSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.NEG_DOUBLE -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.DNEG)
                mv.visitVarInsn(JvmOpcodes.DSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.DOUBLE)
            }
            Opcode.DOUBLE_TO_INT -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.D2I)
                mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.INT)
            }
            Opcode.DOUBLE_TO_LONG -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.D2L)
                mv.visitVarInsn(JvmOpcodes.LSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.LONG)
            }
            Opcode.DOUBLE_TO_FLOAT -> {
                mv.visitVarInsn(JvmOpcodes.DLOAD, r.registerB * 2)
                mv.visitInsn(JvmOpcodes.D2F)
                mv.visitVarInsn(JvmOpcodes.FSTORE, r.registerA * 2)
                updateKind(r.registerA, RegKind.FLOAT)
            }
            else -> {}
        }
    }

    private fun emitBinary3Reg(
        mv: MethodVisitor,
        op: Opcode,
        r: ThreeRegisterInstruction,
        regKinds: Array<RegKind>,
        zeroLiteralRegs: BooleanArray
    ) {
        val (kind, rightKind, jvmOp) = binaryOpSpec(op)
        mv.visitVarInsn(loadOpcode(kind), r.registerB * 2)
        mv.visitVarInsn(loadOpcode(rightKind), r.registerC * 2)
        mv.visitInsn(jvmOp)
        mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
        if (r.registerA in regKinds.indices) {
            regKinds[r.registerA] = kind
            zeroLiteralRegs[r.registerA] = false
        }
    }

    private fun emitBinary2Addr(
        mv: MethodVisitor,
        op: Opcode,
        r: TwoRegisterInstruction,
        regKinds: Array<RegKind>,
        zeroLiteralRegs: BooleanArray
    ) {
        val baseOp = when (op) {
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
        val (kind, rightKind, jvmOp) = binaryOpSpec(baseOp)
        mv.visitVarInsn(loadOpcode(kind), r.registerA * 2)
        mv.visitVarInsn(loadOpcode(rightKind), r.registerB * 2)
        mv.visitInsn(jvmOp)
        mv.visitVarInsn(storeOpcode(kind), r.registerA * 2)
        if (r.registerA in regKinds.indices) {
            regKinds[r.registerA] = kind
            zeroLiteralRegs[r.registerA] = false
        }
    }

    private fun emitBinaryLit(
        mv: MethodVisitor,
        op: Opcode,
        r: TwoRegisterInstruction,
        lit: Int,
        regKinds: Array<RegKind>,
        zeroLiteralRegs: BooleanArray
    ) {
        if (op == Opcode.RSUB_INT || op == Opcode.RSUB_INT_LIT8) {
            pushInt(mv, lit)
            mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
            mv.visitInsn(JvmOpcodes.ISUB)
        } else {
            mv.visitVarInsn(JvmOpcodes.ILOAD, r.registerB * 2)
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
        mv.visitVarInsn(JvmOpcodes.ISTORE, r.registerA * 2)
        if (r.registerA in regKinds.indices) {
            regKinds[r.registerA] = RegKind.INT
            zeroLiteralRegs[r.registerA] = false
        }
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

    private fun emitUnsupportedStub(mv: MethodVisitor, returnType: String) {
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
