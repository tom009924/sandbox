package com.example.impact

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

internal class CallGraph {
    val methods = linkedMapOf<MethodId, MethodMetadata>()
    val methodsByOwner = mutableMapOf<String, MutableList<MethodId>>()
    val callersOf = mutableMapOf<MethodId, MutableSet<MethodId>>()
    val supertypes = mutableMapOf<String, MutableSet<String>>()
    val directDepCallers = mutableMapOf<String, MutableSet<MethodId>>()

    fun registerSupertypes(className: String, directSupertypes: List<String>) {
        directSupertypes.forEach { superType ->
            supertypes.computeIfAbsent(className) { mutableSetOf() }.add(superType)
        }
    }

    fun registerMethod(meta: MethodMetadata) {
        methods[meta.id] = meta
        methodsByOwner.computeIfAbsent(meta.id.owner) { mutableListOf() }.add(meta.id)
    }

    fun recordCall(caller: MethodId, callee: MethodId) {
        callersOf.computeIfAbsent(callee) { mutableSetOf() }.add(caller)
    }

    fun recordDependencyUsage(coordinate: String, caller: MethodId) {
        directDepCallers.computeIfAbsent(coordinate) { mutableSetOf() }.add(caller)
    }

    fun linkOverridesToSupertypes(rules: ImpactRules) {
        for (method in methods.keys) {
            if (!rules.isInitializer(method.name)) {
                linkMethodToAncestors(method)
            }
        }
    }

    private fun linkMethodToAncestors(method: MethodId) {
        val queue = ArrayDeque(supertypes[method.owner].orEmpty())
        val visited = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val superType = queue.removeFirst()
            if (visited.add(superType)) {
                recordCall(caller = MethodId(superType, method.signature), callee = method)
                queue.addAll(supertypes[superType].orEmpty())
            }
        }
    }
}

internal class CallGraphBuilder(
    private val rules: ImpactRules,
) {
    fun build(
        inputs: List<ClassFileInput>,
        depClassToCoordinate: Map<String, String>,
    ): CallGraph {
        val graph = CallGraph()
        val scannerContext = ScanContext(rules, depClassToCoordinate, graph)
        for (input in inputs) {
            ClassReader(input.bytes).accept(
                ClassCallVisitor(input.module, input.isTest, scannerContext),
                ClassReader.SKIP_FRAMES,
            )
        }
        graph.linkOverridesToSupertypes(rules)
        return graph
    }

    private class ScanContext(
        val rules: ImpactRules,
        val depClassToCoord: Map<String, String>,
        val graph: CallGraph,
    ) {
        fun recordDepDescriptor(descriptor: String, caller: MethodId, isTest: Boolean) {
            if (isTest || depClassToCoord.isEmpty()) return
            runCatching { recordDepType(Type.getType(descriptor), caller) }
        }

        fun recordDepInternalName(internalName: String, caller: MethodId, isTest: Boolean) {
            if (isTest || depClassToCoord.isEmpty()) return
            depClassToCoord[internalName]?.let { coord ->
                graph.recordDependencyUsage(coord, caller)
            }
        }

        private fun recordDepType(type: Type, caller: MethodId) {
            when (type.sort) {
                Type.OBJECT -> depClassToCoord[type.internalName]?.let { graph.recordDependencyUsage(it, caller) }
                Type.ARRAY -> recordDepType(type.elementType, caller)
                Type.METHOD -> {
                    type.argumentTypes.forEach { recordDepType(it, caller) }
                    recordDepType(type.returnType, caller)
                }
            }
        }
    }

    private class ClassCallVisitor(
        private val module: String,
        private val isTest: Boolean,
        private val ctx: ScanContext,
    ) : ClassVisitor(Opcodes.ASM9) {
        private lateinit var className: String
        private var sourceFile: String? = null
        private var isGrpcImpl = false
        private var isOpenApiImpl = false
        private val classLevelDepTypes = mutableSetOf<String>()

        override fun visit(
            version: Int,
            access: Int,
            name: String,
            signature: String?,
            superName: String?,
            interfaces: Array<out String>?,
        ) {
            className = name
            val supers = buildList {
                if (superName != null && superName != ImpactRules.OBJECT_INTERNAL_NAME) {
                    add(superName)
                }
                interfaces?.let(::addAll)
            }
            ctx.graph.registerSupertypes(name, supers)
            classLevelDepTypes.addAll(supers)
            isGrpcImpl = ctx.rules.isGrpcServiceSupertype(superName)
            isOpenApiImpl = ctx.rules.isOpenApiControllerInterface(interfaces)
        }

        override fun visitSource(source: String?, debug: String?) {
            sourceFile = source
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
            if (!isTest) {
                runCatching { Type.getType(descriptor).internalName }.getOrNull()?.let(classLevelDepTypes::add)
            }
            return null
        }

        override fun visitField(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            value: Any?,
        ): FieldVisitor? {
            if (!isTest) {
                collectObjectNames(descriptor, classLevelDepTypes)
            }
            return null
        }

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            val id = MethodId(className, name, descriptor)
            val inheritedEndpoint = ctx.rules.inferInheritedEndpointKind(
                isGrpcImpl = isGrpcImpl,
                isOpenApiImpl = isOpenApiImpl,
                access = access,
                methodName = name,
                isTest = isTest,
            )
            classLevelDepTypes.forEach { ctx.recordDepInternalName(it, id, isTest) }
            ctx.recordDepDescriptor(descriptor, id, isTest)
            exceptions?.forEach { ctx.recordDepInternalName(it, id, isTest) }

            return MethodCallVisitor(
                methodCtx = MethodContext(
                    id = id,
                    module = module,
                    isTest = isTest,
                    sourceFile = sourceFile,
                    initialEndpointKind = inheritedEndpoint,
                ),
                ctx = ctx,
            )
        }

        private fun collectObjectNames(descriptor: String, sink: MutableSet<String>) {
            runCatching {
                var type = Type.getType(descriptor)
                while (type.sort == Type.ARRAY) {
                    type = type.elementType
                }
                if (type.sort == Type.OBJECT) {
                    sink.add(type.internalName)
                }
            }
        }
    }

    private class MethodContext(
        val id: MethodId,
        val module: String,
        val isTest: Boolean,
        val sourceFile: String?,
        val initialEndpointKind: EndpointKind?,
    )

    private class MethodCallVisitor(
        private val methodCtx: MethodContext,
        private val ctx: ScanContext,
    ) : MethodVisitor(Opcodes.ASM9) {
        private var minLine = Int.MAX_VALUE
        private var maxLine = Int.MIN_VALUE
        private var endpointKind: EndpointKind? = methodCtx.initialEndpointKind

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
            if (!methodCtx.isTest) {
                ctx.rules.inferAnnotationEndpointKind(descriptor)?.let { endpointKind = it }
                ctx.recordDepDescriptor(descriptor, methodCtx.id, methodCtx.isTest)
            }
            return null
        }

        override fun visitLineNumber(line: Int, start: Label) {
            if (line < minLine) minLine = line
            if (line > maxLine) maxLine = line
        }

        override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
            if (type != null) {
                ctx.recordDepInternalName(type, methodCtx.id, methodCtx.isTest)
            }
        }

        override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
            isInterface: Boolean,
        ) {
            ctx.graph.recordCall(caller = methodCtx.id, callee = MethodId(owner, name, descriptor))
            ctx.recordDepInternalName(owner, methodCtx.id, methodCtx.isTest)
            ctx.recordDepDescriptor(descriptor, methodCtx.id, methodCtx.isTest)
        }

        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
            ctx.recordDepInternalName(owner, methodCtx.id, methodCtx.isTest)
            ctx.recordDepDescriptor(descriptor, methodCtx.id, methodCtx.isTest)
        }

        override fun visitTypeInsn(opcode: Int, type: String) {
            if (type.startsWith("[")) {
                ctx.recordDepDescriptor(type, methodCtx.id, methodCtx.isTest)
            } else {
                ctx.recordDepInternalName(type, methodCtx.id, methodCtx.isTest)
            }
        }

        override fun visitLdcInsn(value: Any?) {
            if (value is Type) {
                ctx.recordDepDescriptor(value.descriptor, methodCtx.id, methodCtx.isTest)
            }
        }

        override fun visitInvokeDynamicInsn(
            name: String,
            descriptor: String,
            bootstrapMethodHandle: Handle,
            vararg bootstrapMethodArguments: Any?,
        ) {
            ctx.recordDepDescriptor(descriptor, methodCtx.id, methodCtx.isTest)
            for (arg in bootstrapMethodArguments) {
                when (arg) {
                    is Handle -> {
                        ctx.graph.recordCall(caller = methodCtx.id, callee = MethodId(arg.owner, arg.name, arg.desc))
                        ctx.recordDepInternalName(arg.owner, methodCtx.id, methodCtx.isTest)
                    }
                    is Type -> ctx.recordDepDescriptor(arg.descriptor, methodCtx.id, methodCtx.isTest)
                }
            }
        }

        override fun visitEnd() {
            ctx.graph.registerMethod(
                MethodMetadata(
                    id = methodCtx.id,
                    module = methodCtx.module,
                    isTest = methodCtx.isTest,
                    sourceFile = methodCtx.sourceFile,
                    minLine = minLine,
                    maxLine = maxLine,
                    endpointKind = endpointKind,
                ),
            )
        }
    }
}
