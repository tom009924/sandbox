package com.example.impact

import java.io.File
import kotlin.system.measureTimeMillis

class AsmImpactAnalyzer(
    private val rules: ImpactRules = ImpactRules.DEFAULT,
    private val classScanner: ModuleClassScanner = ModuleClassScanner(),
) {
    private val graphBuilder = CallGraphBuilder(rules)

    fun discoverClasses(rootDir: File): List<ClassFileInput> =
        classScanner.scan(rootDir)

    fun analyze(inputs: List<ClassFileInput>, request: ImpactRequest): ImpactReport {
        val depClassToCoord = buildDepClassLookup(request.dependencies)
        lateinit var graph: CallGraph
        val graphBuildMs = measureTimeMillis {
            graph = graphBuilder.build(inputs, depClassToCoord)
        }

        val seeds = collectSeeds(graph, request)
        val impactedMethods = linkedSetOf<MethodId>()
        val bfsMs = measureTimeMillis {
            propagateReverseCallers(graph, seeds, impactedMethods)
        }

        return buildReport(
            metrics = ExecutionMetrics(inputs.size, graphBuildMs, bfsMs),
            graph = graph,
            request = request,
            impactedMethods = impactedMethods,
        )
    }

    private data class ExecutionMetrics(
        val scannedClasses: Int,
        val graphBuildMs: Long,
        val bfsMs: Long,
    )

    private fun buildDepClassLookup(dependencies: List<DependencyArtifact>): Map<String, String> =
        buildMap {
            for (dep in dependencies) {
                for (className in dep.classNames) {
                    put(className, dep.coordinate)
                }
            }
        }

    private fun collectSeeds(graph: CallGraph, request: ImpactRequest): Set<MethodId> {
        val seeds = linkedSetOf<MethodId>()
        for (dep in request.dependencies) {
            seeds.addAll(graph.directDepCallers[dep.coordinate].orEmpty())
        }
        collectLineDiffSeeds(graph, request.diffChanges, seeds)
        collectTargetPatternSeeds(graph, request.targetPatterns, seeds)
        return seeds
    }

    private fun collectLineDiffSeeds(
        graph: CallGraph,
        diffChanges: GitDiffChanges,
        seeds: MutableSet<MethodId>,
    ) {
        if (diffChanges.changedLinesBySource.isEmpty()) return
        for (meta in graph.methods.values) {
            val sourceFile = meta.sourceFile
            if (!meta.isTest && sourceFile != null) {
                val matchedChange = diffChanges.changedLinesBySource.entries.any { (key, lines) ->
                    key.matches(meta.module, sourceFile) && meta.containsChangedLines(lines)
                }
                if (matchedChange) {
                    seeds.add(meta.id)
                }
            }
        }
    }

    private fun collectTargetPatternSeeds(
        graph: CallGraph,
        targetPatterns: List<String>,
        seeds: MutableSet<MethodId>,
    ) {
        for (pattern in targetPatterns) {
            graph.methods.values
                .filter { meta ->
                    !meta.isTest && "${meta.id.owner.replace('/', '.')}.${meta.id.name}".contains(pattern)
                }
                .forEach { seeds.add(it.id) }
        }
    }

    private fun propagateReverseCallers(
        graph: CallGraph,
        seeds: Set<MethodId>,
        impactedMethods: MutableSet<MethodId>,
    ) {
        val queue = ArrayDeque<MethodId>()
        seeds.forEach { seed ->
            if (impactedMethods.add(seed)) queue.add(seed)
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (caller in graph.callersOf[current].orEmpty()) {
                if (impactedMethods.add(caller)) queue.add(caller)
            }
            enqueueLambdaHostMethods(graph, current, impactedMethods, queue)
        }
    }

    private fun enqueueLambdaHostMethods(
        graph: CallGraph,
        current: MethodId,
        impactedMethods: MutableSet<MethodId>,
        queue: ArrayDeque<MethodId>,
    ) {
        if (!current.name.contains(ImpactRules.LAMBDA_MARKER)) return
        val hostMethodName = current.name.substringBefore(ImpactRules.LAMBDA_MARKER)
        graph.methodsByOwner[current.owner]
            .orEmpty()
            .filter { it.name == hostMethodName }
            .forEach { hostMethod ->
                if (impactedMethods.add(hostMethod)) queue.add(hostMethod)
            }
    }

    private fun buildReport(
        metrics: ExecutionMetrics,
        graph: CallGraph,
        request: ImpactRequest,
        impactedMethods: Set<MethodId>,
    ): ImpactReport {
        val impactedMeta = impactedMethods.mapNotNull(graph.methods::get)

        val endpoints = impactedMeta
            .mapNotNull { meta -> meta.endpointKind?.let { kind -> ImpactedEndpoint(meta.module, kind, meta.id) } }
            .sortedWith(compareBy({ it.module }, { it.kind.label }, { it.method.shortLabel() }))

        val tests = impactedMeta
            .filter(MethodMetadata::isTest)
            .map { ImpactedTestClass(it.module, it.id.owner.substringBefore('$').replace('/', '.')) }
            .distinct()
            .sortedWith(compareBy({ it.module }, { it.className }))

        val services = impactedMeta
            .map(MethodMetadata::module)
            .filter { it.startsWith(ImpactRules.SERVICE_MODULE_PREFIX) }
            .distinct()
            .sorted()

        val depSummaries = request.dependencies.map { dep ->
            val callers = graph.directDepCallers[dep.coordinate].orEmpty()
            val sample = callers
                .sortedBy(MethodId::shortLabel)
                .take(MAX_SAMPLE_DEP_CALLERS)
                .map { CallerReference(graph.methods[it]?.module, it) }
            DependencyImpactSummary(dep, callers.size, sample)
        }

        return ImpactReport(
            scannedClasses = metrics.scannedClasses,
            graphBuildMs = metrics.graphBuildMs,
            bfsMs = metrics.bfsMs,
            dependencies = depSummaries,
            fallbackFiles = request.diffChanges.fallbackFiles,
            impactedServices = services,
            impactedEndpoints = endpoints,
            impactedTests = tests,
        )
    }

    companion object {
        private const val MAX_SAMPLE_DEP_CALLERS = 10
    }
}
