package com.example.deadcode.asm

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

internal data class ClassSpec(
    val name: String,
    val access: Int = Opcodes.ACC_PUBLIC,
    val superName: String = "java/lang/Object",
    val interfaces: List<String> = emptyList(),
    val annotations: List<String> = emptyList(),
)

internal data class MethodSpec(
    val name: String,
    val desc: String = "()V",
    val access: Int = Opcodes.ACC_PUBLIC,
    val signature: String? = null,
    val annotations: List<String> = emptyList(),
)

internal object BytecodeTestFixtures {
    private const val DEFAULT_MAX_STACK = 4
    private const val DEFAULT_MAX_LOCALS = 4

    fun buildClass(
        name: String,
        access: Int = Opcodes.ACC_PUBLIC,
        annotations: List<String> = emptyList(),
        block: ClassWriter.() -> Unit = {},
    ): ByteArray = buildClass(ClassSpec(name = name, access = access, annotations = annotations), block)

    fun buildClass(
        spec: ClassSpec,
        block: ClassWriter.() -> Unit = {},
    ): ByteArray {
        val cw = ClassWriter(0)
        val ifaceArray = spec.interfaces.takeIf { it.isNotEmpty() }?.toTypedArray()
        cw.visit(Opcodes.V21, spec.access, spec.name, null, spec.superName, ifaceArray)
        spec.annotations.forEach { cw.visitAnnotation(it, true).visitEnd() }
        cw.block()
        cw.visitEnd()
        return cw.toByteArray()
    }

    fun ClassWriter.addField(
        name: String,
        desc: String,
        access: Int = Opcodes.ACC_PRIVATE,
        signature: String? = null,
        block: FieldVisitor.() -> Unit = {},
    ) {
        val fv = visitField(access, name, desc, signature, null)
        fv.block()
        fv.visitEnd()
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
        val mv = visitMethod(spec.access, spec.name, spec.desc, spec.signature, null)
        spec.annotations.forEach { mv.visitAnnotation(it, true).visitEnd() }
        if ((spec.access and Opcodes.ACC_ABSTRACT) == 0) {
            mv.visitCode()
            mv.body()
            mv.visitInsn(Opcodes.RETURN)
            mv.visitMaxs(DEFAULT_MAX_STACK, DEFAULT_MAX_LOCALS)
        }
        mv.visitEnd()
    }
}
