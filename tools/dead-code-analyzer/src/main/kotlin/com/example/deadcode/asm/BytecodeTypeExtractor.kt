package com.example.deadcode.asm

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.signature.SignatureReader
import org.objectweb.asm.signature.SignatureVisitor

internal object BytecodeTypeExtractor {
    fun extractDescriptorTypes(descriptor: String, sink: MutableSet<String>) {
        runCatching {
            collectType(Type.getType(descriptor), sink)
        }
    }

    fun extractReturnType(methodDescriptor: String): Type? =
        runCatching { Type.getReturnType(methodDescriptor) }.getOrNull()

    fun extractObjectInternalName(type: Type?): String? =
        type?.takeIf { it.sort == Type.OBJECT }?.internalName

    fun extractMethodArgumentsAndExceptions(
        methodDescriptor: String,
        exceptions: Array<out String>?,
        sink: MutableSet<String>,
    ) {
        runCatching {
            Type.getArgumentTypes(methodDescriptor).forEach { argType ->
                collectType(argType, sink)
            }
        }
        exceptions?.forEach(sink::add)
    }

    fun extractGenericSignatureTypes(signature: String?, sink: MutableSet<String>) {
        if (signature == null) return
        runCatching {
            SignatureReader(signature).accept(
                object : SignatureVisitor(Opcodes.ASM9) {
                    override fun visitClassType(name: String) {
                        sink.add(name)
                    }
                },
            )
        }
    }

    fun annotationValueVisitor(sink: MutableSet<String>): AnnotationVisitor =
        object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(name: String?, value: Any?) {
                if (value is Type) {
                    extractDescriptorTypes(value.descriptor, sink)
                }
            }

            override fun visitEnum(name: String?, descriptor: String, value: String) {
                extractDescriptorTypes(descriptor, sink)
            }

            override fun visitArray(name: String?): AnnotationVisitor = this

            override fun visitAnnotation(name: String?, descriptor: String): AnnotationVisitor {
                extractDescriptorTypes(descriptor, sink)
                return this
            }
        }

    private fun collectType(type: Type, sink: MutableSet<String>) {
        when (type.sort) {
            Type.OBJECT -> sink.add(type.internalName)
            Type.ARRAY -> collectType(type.elementType, sink)
            Type.METHOD -> {
                type.argumentTypes.forEach { collectType(it, sink) }
                collectType(type.returnType, sink)
            }
        }
    }
}
