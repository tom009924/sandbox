package com.example.deadcode.asm

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

internal class ClassBytecodeScanner(
    private val rules: AnalysisRules,
) {
    fun scan(input: ClassInput, graph: ReferenceGraph) {
        val visitor = ClassMetadataVisitor(input.module, rules, graph)
        ClassReader(input.bytes).accept(
            visitor,
            ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
    }

    private class MethodHeader(
        val id: MethodId,
        val access: Int,
        val signature: String?,
        val exceptions: Array<out String>?,
    )

    private class ClassMetadataVisitor(
        private val module: String,
        private val rules: AnalysisRules,
        private val graph: ReferenceGraph,
    ) : ClassVisitor(Opcodes.ASM9) {
        private lateinit var className: String
        private var isEnum = false
        private var isDataClass = false
        private var isTableEntity = false
        private var isFrameworkSubtype = false
        private val declaredCandidates = mutableListOf<DeclaredMethodCandidate>()

        override fun visit(
            version: Int,
            access: Int,
            name: String,
            signature: String?,
            superName: String?,
            interfaces: Array<out String>?,
        ) {
            className = name
            isEnum = (access and Opcodes.ACC_ENUM) != 0

            val directSupertypes = buildList {
                if (superName != null && superName != AnalysisRules.OBJECT_INTERNAL_NAME) {
                    add(superName)
                }
                interfaces?.let(::addAll)
            }
            graph.registerClass(name, module, directSupertypes)

            isFrameworkSubtype = directSupertypes.any(rules::isExternalFrameworkType)
            if (isFrameworkSubtype) {
                graph.markReferenced(name)
            }
            if (rules.isSkippedClass(name, module)) {
                graph.markSkipped(name)
            }
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor {
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
            if (descriptor in rules.annotations.entryClassAnnotations) {
                graph.markReferenced(className)
            }
            if (descriptor in rules.annotations.diBeanAnnotations) {
                graph.markDiBean(className)
            }
            if (descriptor == rules.annotations.tableAnnotation) {
                isTableEntity = true
            }
            return BytecodeTypeExtractor.annotationValueVisitor(graph.referencedClasses)
        }

        override fun visitField(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            value: Any?,
        ): FieldVisitor {
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
            BytecodeTypeExtractor.extractGenericSignatureTypes(signature, graph.referencedClasses)
            return FieldReferenceVisitor(graph)
        }

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            if (name == AnalysisRules.MAIN_METHOD) {
                graph.markReferenced(className)
            }
            if (name == AnalysisRules.COPY_METHOD) {
                isDataClass = true
            }

            val header = MethodHeader(
                id = MethodId(className, name, descriptor),
                access = access,
                signature = signature,
                exceptions = exceptions,
            )
            return MethodReferenceVisitor(
                header = header,
                rules = rules,
                graph = graph,
                onMethodScanned = declaredCandidates::add,
            )
        }

        override fun visitEnd() {
            if (rules.isSyntheticOnlyFileFacade(className, declaredCandidates)) {
                graph.markSkipped(className)
            }
            if (graph.isSkipped(className) || isFrameworkSubtype) return

            val context = ClassInspectionContext(
                isEnum = isEnum,
                isDataClass = isDataClass,
                isTableEntity = isTableEntity,
            )
            for (candidate in declaredCandidates) {
                if (!rules.isIgnoredMethod(candidate, context)) {
                    graph.registerDeclaredMethod(candidate.id, module)
                }
            }
        }
    }

    private class FieldReferenceVisitor(
        private val graph: ReferenceGraph,
    ) : FieldVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor {
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
            return BytecodeTypeExtractor.annotationValueVisitor(graph.referencedClasses)
        }
    }

    private class MethodReferenceVisitor(
        private val header: MethodHeader,
        private val rules: AnalysisRules,
        private val graph: ReferenceGraph,
        private val onMethodScanned: (DeclaredMethodCandidate) -> Unit,
    ) : MethodVisitor(Opcodes.ASM9) {
        private val parameterAndExceptionTypes = mutableSetOf<String>()
        private val returnType = BytecodeTypeExtractor.extractReturnType(header.id.desc)
        private var isEntryPointMethod = false
        private var isBeanFactoryMethod = false

        init {
            BytecodeTypeExtractor.extractMethodArgumentsAndExceptions(
                header.id.desc,
                header.exceptions,
                parameterAndExceptionTypes,
            )
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor {
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
            if (descriptor in rules.annotations.entryMethodAnnotations) {
                isEntryPointMethod = true
                graph.markReferenced(header.id.owner)
            }
            if (descriptor == rules.annotations.beanMethodAnnotation) {
                isBeanFactoryMethod = true
            }
            return BytecodeTypeExtractor.annotationValueVisitor(graph.referencedClasses)
        }

        override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
            isInterface: Boolean,
        ) {
            graph.recordMethodCall(header.id.owner, owner, name, descriptor)
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
        }

        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
            graph.markReferencedIfExternalTo(header.id.owner, owner)
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
        }

        override fun visitTypeInsn(opcode: Int, type: String) {
            if (type.startsWith("[")) {
                BytecodeTypeExtractor.extractDescriptorTypes(type, graph.referencedClasses)
            } else {
                graph.markReferencedIfExternalTo(header.id.owner, type)
            }
        }

        override fun visitLdcInsn(value: Any?) {
            if (value is Type) {
                BytecodeTypeExtractor.extractDescriptorTypes(value.descriptor, graph.referencedClasses)
            }
        }

        override fun visitInvokeDynamicInsn(
            name: String,
            descriptor: String,
            bootstrapMethodHandle: Handle,
            vararg bootstrapMethodArguments: Any?,
        ) {
            BytecodeTypeExtractor.extractDescriptorTypes(descriptor, graph.referencedClasses)
            for (arg in bootstrapMethodArguments) {
                when (arg) {
                    is Handle -> graph.recordMethodCall(header.id.owner, arg.owner, arg.name, arg.desc)
                    is Type -> BytecodeTypeExtractor.extractDescriptorTypes(arg.descriptor, graph.referencedClasses)
                }
            }
        }

        override fun visitEnd() {
            graph.referencedClasses.addAll(parameterAndExceptionTypes)
            if (isBeanFactoryMethod) {
                val returnInternalName = BytecodeTypeExtractor.extractObjectInternalName(returnType)
                graph.registerBeanFactory(header.id, returnInternalName)
            } else {
                returnType?.let {
                    BytecodeTypeExtractor.extractDescriptorTypes(it.descriptor, graph.referencedClasses)
                }
                BytecodeTypeExtractor.extractGenericSignatureTypes(header.signature, graph.referencedClasses)
            }
            onMethodScanned(DeclaredMethodCandidate(header.id, header.access, isEntryPointMethod))
        }
    }
}
