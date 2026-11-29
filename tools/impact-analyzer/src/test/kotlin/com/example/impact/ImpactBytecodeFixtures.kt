package com.example.impact

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

internal data class ClassSpec(
    val name: String,
    val sourceFile: String? = null,
    val superName: String = "java/lang/Object",
    val interfaces: List<String> = emptyList(),
    val annotations: List<String> = emptyList(),
    val access: Int = Opcodes.ACC_PUBLIC,
)

internal data class MethodSpec(
    val name: String,
    val desc: String = "()V",
    val access: Int = Opcodes.ACC_PUBLIC,
    val annotations: List<String> = emptyList(),
    val exceptions: List<String> = emptyList(),
)

internal object ImpactBytecodeFixtures {
    private const val DEFAULT_MAX_STACK = 4
    private const val DEFAULT_MAX_LOCALS = 4

    fun buildClass(
        name: String,
        sourceFile: String? = null,
        block: ClassWriter.() -> Unit = {},
    ): ByteArray = buildClass(ClassSpec(name = name, sourceFile = sourceFile), block)

    fun buildClass(
        spec: ClassSpec,
        block: ClassWriter.() -> Unit = {},
    ): ByteArray {
        val cw = ClassWriter(0)
        val ifaceArray = spec.interfaces.takeIf { it.isNotEmpty() }?.toTypedArray()
        cw.visit(Opcodes.V21, spec.access, spec.name, null, spec.superName, ifaceArray)
        if (spec.sourceFile != null) {
            cw.visitSource(spec.sourceFile, null)
        }
        spec.annotations.forEach { cw.visitAnnotation(it, true).visitEnd() }
        cw.block()
        cw.visitEnd()
        return cw.toByteArray()
    }

    fun ClassWriter.addField(name: String, desc: String, access: Int = Opcodes.ACC_PRIVATE) {
        visitField(access, name, desc, null, null).visitEnd()
    }

    fun ClassWriter.addMethod(
        name: String,
        desc: String = "()V",
        annotations: List<String> = emptyList(),
        body: MethodVisitor.() -> Unit = {},
    ) {
        addMethod(MethodSpec(name = name, desc = desc, annotations = annotations), body)
    }

    fun ClassWriter.addMethod(
        spec: MethodSpec,
        body: MethodVisitor.() -> Unit = {},
    ) {
        val exArray = spec.exceptions.takeIf { it.isNotEmpty() }?.toTypedArray()
        val mv = visitMethod(spec.access, spec.name, spec.desc, null, exArray)
        spec.annotations.forEach { mv.visitAnnotation(it, true).visitEnd() }
        if ((spec.access and Opcodes.ACC_ABSTRACT) == 0) {
            mv.visitCode()
            mv.body()
            mv.visitInsn(Opcodes.RETURN)
            mv.visitMaxs(DEFAULT_MAX_STACK, DEFAULT_MAX_LOCALS)
        }
        mv.visitEnd()
    }

    fun MethodVisitor.atLine(line: Int) {
        val label = Label()
        visitLabel(label)
        visitLineNumber(line, label)
    }
}
