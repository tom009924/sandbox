package com.example.deadcode.asm

internal class ReferenceGraph {
    val classModules = linkedMapOf<String, String>()
    val declaredMethods = linkedMapOf<MethodId, String>()
    val referencedClasses = mutableSetOf<String>()
    val calledMethods = mutableSetOf<MethodId>()
    val calledSignaturesByOwner = mutableMapOf<String, MutableSet<MethodSignature>>()
    val subtypes = mutableMapOf<String, MutableSet<String>>()
    val supertypes = mutableMapOf<String, MutableSet<String>>()
    val diBeanClasses = mutableSetOf<String>()
    val beanFactoryMethods = mutableMapOf<MethodId, String?>()
    val skippedClasses = mutableSetOf<String>()

    fun registerClass(internalName: String, module: String, supertypesList: List<String>) {
        classModules[internalName] = module
        supertypesList.forEach { superType ->
            subtypes.computeIfAbsent(superType) { mutableSetOf() }.add(internalName)
            supertypes.computeIfAbsent(internalName) { mutableSetOf() }.add(superType)
        }
    }

    fun markReferenced(internalName: String) {
        referencedClasses.add(internalName)
    }

    fun markReferencedIfExternalTo(callerClass: String, targetClass: String) {
        if (targetClass != callerClass) {
            referencedClasses.add(targetClass)
        }
    }

    fun markSkipped(internalName: String) {
        skippedClasses.add(internalName)
    }

    fun isSkipped(internalName: String): Boolean = internalName in skippedClasses

    fun markDiBean(internalName: String) {
        diBeanClasses.add(internalName)
    }

    fun registerBeanFactory(method: MethodId, returnInternalName: String?) {
        beanFactoryMethods[method] = returnInternalName
    }

    fun registerDeclaredMethod(method: MethodId, module: String) {
        declaredMethods[method] = module
    }

    fun recordMethodCall(callerClass: String, owner: String, name: String, desc: String) {
        val method = MethodId(owner, name, desc)
        calledMethods.add(method)
        calledSignaturesByOwner.computeIfAbsent(owner) { mutableSetOf() }.add(method.signature)
        markReferencedIfExternalTo(callerClass, owner)
    }
}

internal object ReachabilityResolver {
    fun resolveAndCollect(
        graph: ReferenceGraph,
    ): Pair<List<DeadCodeFinding.DeadClass>, List<DeadCodeFinding.DeadMethod>> {
        propagateDiBeanImplementations(graph)
        resolveBeanFactoryMethods(graph)
        propagatePolymorphicCalls(graph)
        return collectFindings(graph)
    }

    private fun propagateDiBeanImplementations(graph: ReferenceGraph) {
        val queue = ArrayDeque(graph.referencedClasses)
        val visited = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (subtype in graph.subtypes[current].orEmpty()) {
                if (subtype in graph.diBeanClasses && visited.add(subtype)) {
                    graph.referencedClasses.add(subtype)
                    queue.add(subtype)
                }
            }
        }
    }

    private fun resolveBeanFactoryMethods(graph: ReferenceGraph) {
        for ((beanMethod, returnInternalName) in graph.beanFactoryMethods) {
            if (isBeanReturnTypeUsed(graph, returnInternalName)) {
                graph.calledMethods.add(beanMethod)
                if (returnInternalName != null) {
                    graph.referencedClasses.add(returnInternalName)
                }
            }
        }
    }

    private fun isBeanReturnTypeUsed(graph: ReferenceGraph, returnInternalName: String?): Boolean {
        if (returnInternalName == null || returnInternalName !in graph.classModules) return true
        return returnInternalName in graph.referencedClasses ||
            graph.supertypes[returnInternalName].orEmpty().any { superType ->
                superType !in graph.classModules || superType in graph.referencedClasses
            }
    }

    private fun propagatePolymorphicCalls(graph: ReferenceGraph) {
        for ((owner, signatures) in graph.calledSignaturesByOwner) {
            propagateOwnerCallsToSubtypes(graph, owner, signatures)
        }
    }

    private fun propagateOwnerCallsToSubtypes(
        graph: ReferenceGraph,
        owner: String,
        signatures: Set<MethodSignature>,
    ) {
        val queue = ArrayDeque(graph.subtypes[owner].orEmpty())
        val visited = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val subtype = queue.removeFirst()
            if (visited.add(subtype)) {
                signatures.forEach { sig -> graph.calledMethods.add(MethodId(subtype, sig)) }
                queue.addAll(graph.subtypes[subtype].orEmpty())
            }
        }
    }

    private fun collectFindings(
        graph: ReferenceGraph,
    ): Pair<List<DeadCodeFinding.DeadClass>, List<DeadCodeFinding.DeadMethod>> {
        val deadClassMap = graph.classModules.filterKeys { cls ->
            cls !in graph.skippedClasses &&
                cls !in graph.referencedClasses &&
                !cls.endsWith(AnalysisRules.COMPANION_SUFFIX)
        }
        val deadClasses = deadClassMap.entries
            .sortedWith(compareBy({ it.value }, { it.key }))
            .map { (cls, module) ->
                DeadCodeFinding.DeadClass(
                    module = module,
                    internalName = cls,
                    unusedBean = cls in graph.diBeanClasses,
                )
            }

        val deadMethods = graph.declaredMethods
            .filterKeys { method -> method !in graph.calledMethods && method.owner !in deadClassMap }
            .entries
            .sortedWith(compareBy({ it.value }, { it.key.toString() }))
            .map { (method, module) ->
                DeadCodeFinding.DeadMethod(
                    module = module,
                    method = method,
                    unusedBeanFactory = method in graph.beanFactoryMethods,
                )
            }

        return deadClasses to deadMethods
    }
}
