package com.example.impact

import java.io.File
import java.io.PrintStream

data class ImpactCliOptions(
    val rootDir: File,
    val gitDiffRef: String?,
    val targetPatterns: List<String>,
    val depQueries: List<String>,
) {
    val hasAnalysisInput: Boolean
        get() = gitDiffRef != null || targetPatterns.isNotEmpty() || depQueries.isNotEmpty()

    companion object {
        private const val FLAG_GIT_DIFF = "--git-diff"
        private const val FLAG_TARGET = "--target"
        private const val FLAG_DEP = "--dep"

        fun parse(args: List<String>): ImpactCliOptions {
            var rootDirPath: String? = null
            var gitDiffRef: String? = null
            val targets = mutableListOf<String>()
            val deps = mutableListOf<String>()

            var index = 0
            while (index < args.size) {
                when (val token = args[index]) {
                    FLAG_GIT_DIFF -> {
                        index++
                        gitDiffRef = requireOptionValue(args, index, FLAG_GIT_DIFF)
                    }
                    FLAG_TARGET -> {
                        index++
                        targets.add(requireOptionValue(args, index, FLAG_TARGET))
                    }
                    FLAG_DEP -> {
                        index++
                        deps.add(requireOptionValue(args, index, FLAG_DEP))
                    }
                    else -> {
                        require(!token.startsWith("--")) { "Unknown option: $token" }
                        require(rootDirPath == null) { "Unexpected extra argument: $token" }
                        rootDirPath = token
                    }
                }
                index++
            }

            return ImpactCliOptions(
                rootDir = File(rootDirPath ?: "."),
                gitDiffRef = gitDiffRef,
                targetPatterns = targets,
                depQueries = deps,
            )
        }

        private fun requireOptionValue(args: List<String>, valueIndex: Int, flag: String): String {
            val value = args.getOrNull(valueIndex)
            require(!value.isNullOrBlank() && !value.startsWith("--")) {
                "Missing value for $flag"
            }
            return value
        }
    }
}

object ImpactReportFormatter {
    private const val DIVIDER_LENGTH = 60

    fun print(report: ImpactReport, out: PrintStream) {
        val divider = "=".repeat(DIVIDER_LENGTH)
        out.println(divider)
        out.println("ASM Impact Analysis Report")
        out.println(divider)
        out.println("Scanned classes    : ${report.scannedClasses} (main + test)")
        out.println(
            "Analysis time      : ${report.totalElapsedMs} ms " +
                "(graph=${report.graphBuildMs}ms, bfs=${report.bfsMs}ms)",
        )

        printDependenciesSection(report.dependencies, out)
        printFallbackSection(report.fallbackFiles, out)

        out.println()
        val servicesLabel = report.impactedServices.joinToString(", ").ifEmpty { "(none)" }
        out.println("Impacted services (${report.impactedServices.size}): $servicesLabel")

        out.println()
        out.println("Impacted endpoints (${report.impactedEndpoints.size}):")
        report.impactedEndpoints.forEach { endpoint ->
            out.println("  [${endpoint.module}] (${endpoint.kind.label}) ${endpoint.method.shortLabel()}")
        }

        out.println()
        out.println("Impacted test classes (${report.impactedTests.size}):")
        report.impactedTests.forEach { test ->
            out.println("  [${test.module}] ${test.className}")
        }
    }

    private fun printDependenciesSection(dependencies: List<DependencyImpactSummary>, out: PrintStream) {
        if (dependencies.isEmpty()) return
        out.println()
        out.println("Analyzed third-party dependencies (${dependencies.size}):")
        for (summary in dependencies) {
            val dep = summary.artifact
            val warningFlags = buildList {
                if (dep.hasSpringAutoConfig) add("Spring AutoConfig")
                if (dep.hasSpiServices) add("SPI/Driver")
            }
            val warningSuffix = if (warningFlags.isNotEmpty()) {
                " [WARNING: ${warningFlags.joinToString(", ")} -> runtime-wide impact possible]"
            } else {
                ""
            }
            out.println(
                "  * ${dep.coordinate} (${dep.classNames.size} classes, " +
                    "${summary.directCallerCount} direct caller methods)$warningSuffix",
            )
            summary.sampleCallers.forEach { caller ->
                out.println("      <- [${caller.module}] ${caller.method.shortLabel()}")
            }
        }
    }

    private fun printFallbackSection(fallbackFiles: List<String>, out: PrintStream) {
        if (fallbackFiles.isEmpty()) return
        out.println()
        out.println("[WARNING] Global config/schema files changed -> recommend full test run:")
        fallbackFiles.forEach { out.println("  ! $it") }
    }
}

class ImpactCliRunner(
    private val analyzer: AsmImpactAnalyzer = AsmImpactAnalyzer(),
    private val diffParser: GitDiffParser = GitDiffParser(),
    private val dependencyInspector: DependencyInspector = DependencyInspector(),
    private val out: PrintStream = System.out,
    private val err: PrintStream = System.err,
) {
    fun run(args: List<String>): Int {
        val options = runCatching { ImpactCliOptions.parse(args) }.getOrElse { error ->
            err.println("Error: ${error.message}")
            err.println(USAGE)
            return EXIT_USAGE_ERROR
        }

        return if (!options.hasAnalysisInput) {
            out.println(USAGE)
            EXIT_SUCCESS
        } else {
            runCatching { executeAnalysis(options) }.fold(
                onSuccess = { EXIT_SUCCESS },
                onFailure = { error ->
                    err.println("Error: ${error.message}")
                    EXIT_EXECUTION_ERROR
                },
            )
        }
    }

    private fun executeAnalysis(options: ImpactCliOptions) {
        val diffChanges = options.gitDiffRef
            ?.let { diffParser.diffAgainst(options.rootDir, it) }
            ?: GitDiffChanges()

        val coordinates = buildSet {
            addAll(diffChanges.updatedDependencies)
            addAll(dependencyInspector.resolveLockfileCoordinates(options.rootDir, options.depQueries))
        }
        val inspectedDeps = coordinates.mapNotNull(dependencyInspector::inspectFromCache)

        val classInputs = analyzer.discoverClasses(options.rootDir)
        val request = ImpactRequest(
            diffChanges = diffChanges,
            targetPatterns = options.targetPatterns,
            dependencies = inspectedDeps,
        )
        val report = analyzer.analyze(classInputs, request)
        ImpactReportFormatter.print(report, out)
    }

    companion object {
        const val EXIT_SUCCESS = 0
        const val EXIT_EXECUTION_ERROR = 1
        const val EXIT_USAGE_ERROR = 2
        const val USAGE =
            "Usage: impact-analyzer [<rootDir>] [--git-diff <ref>] " +
                "[--target <Pattern>]... [--dep <group:artifact[:ver]>]..."
    }
}
