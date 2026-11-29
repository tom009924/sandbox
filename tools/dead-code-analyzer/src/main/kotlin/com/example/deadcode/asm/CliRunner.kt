package com.example.deadcode.asm

import java.io.File
import java.io.PrintStream

sealed interface CliMode {
    data object ReportOnly : CliMode

    data class VerifyBaseline(val baselineFile: File) : CliMode

    data class UpdateBaseline(val baselineFile: File) : CliMode
}

data class CliOptions(
    val rootDir: File,
    val mode: CliMode,
) {
    companion object {
        private const val FLAG_BASELINE = "--baseline"
        private const val FLAG_UPDATE_BASELINE = "--update-baseline"

        fun parse(args: List<String>): CliOptions {
            var rootDirPath: String? = null
            var baselinePath: String? = null
            var updateBaselinePath: String? = null

            var index = 0
            while (index < args.size) {
                when (val token = args[index]) {
                    FLAG_BASELINE -> {
                        index++
                        baselinePath = requireOptionValue(args, index, FLAG_BASELINE)
                    }
                    FLAG_UPDATE_BASELINE -> {
                        index++
                        updateBaselinePath = requireOptionValue(args, index, FLAG_UPDATE_BASELINE)
                    }
                    else -> {
                        require(!token.startsWith("--")) { "Unknown option: $token" }
                        require(rootDirPath == null) { "Unexpected extra argument: $token" }
                        rootDirPath = token
                    }
                }
                index++
            }

            require(baselinePath == null || updateBaselinePath == null) {
                "Cannot specify both $FLAG_BASELINE and $FLAG_UPDATE_BASELINE"
            }

            val mode = when {
                updateBaselinePath != null -> CliMode.UpdateBaseline(File(updateBaselinePath))
                baselinePath != null -> CliMode.VerifyBaseline(File(baselinePath))
                else -> CliMode.ReportOnly
            }
            return CliOptions(rootDir = File(rootDirPath ?: "."), mode = mode)
        }

        private fun requireOptionValue(args: List<String>, valueIndex: Int, flag: String): String {
            val value = args.getOrNull(valueIndex)
            require(!value.isNullOrBlank() && !value.startsWith("--")) {
                "Missing file path for $flag"
            }
            return value
        }
    }
}

class DeadCodeCliRunner(
    private val analyzer: AsmDeadCodeAnalyzer = AsmDeadCodeAnalyzer(),
    private val out: PrintStream = System.out,
    private val err: PrintStream = System.err,
) {
    fun run(args: List<String>): Int {
        val options = runCatching { CliOptions.parse(args) }.getOrElse { error ->
            err.println("Error: ${error.message}")
            err.println(USAGE)
            return EXIT_USAGE_ERROR
        }

        val inputs = analyzer.discoverProductionClasses(options.rootDir)
        val report = analyzer.analyze(inputs)
        printHeader(report)

        return when (val mode = options.mode) {
            is CliMode.UpdateBaseline -> updateBaseline(mode.baselineFile, report)
            is CliMode.VerifyBaseline -> verifyBaseline(mode.baselineFile, report)
            CliMode.ReportOnly -> printAllFindings(report)
        }
    }

    private fun printHeader(report: AnalysisReport) {
        out.println(
            "ASM Dead Code Report (src/main only, Spring Bean-aware): " +
                "${report.scannedClasses} classes | ${report.elapsedMs} ms",
        )
        out.println(
            "Total findings: ${report.findings.size} " +
                "(${report.deadClasses.size} classes/beans, ${report.deadMethods.size} methods)",
        )
    }

    private fun updateBaseline(baselineFile: File, report: AnalysisReport): Int {
        Baseline.write(baselineFile, report.findings)
        out.println("Updated baseline (${report.findings.size} entries) at ${baselineFile.path}")
        return EXIT_SUCCESS
    }

    private fun verifyBaseline(baselineFile: File, report: AnalysisReport): Int {
        val diff = Baseline.diff(report.findings, Baseline.read(baselineFile))
        if (diff.staleEntries.isNotEmpty()) {
            out.println("Stale baseline entries (${diff.staleEntries.size} - can be removed):")
            diff.staleEntries.forEach { out.println("  - $it") }
        }
        if (diff.newFindings.isNotEmpty()) {
            out.println("NEW production dead code detected (${diff.newFindings.size}):")
            diff.newFindings.forEach { out.println("  + $it") }
            return EXIT_DEAD_CODE_FOUND
        }
        out.println("OK: No new production dead code beyond baseline (${diff.baselineSize} baselined).")
        return EXIT_SUCCESS
    }

    private fun printAllFindings(report: AnalysisReport): Int {
        report.findings.forEach { out.println("  $it") }
        return EXIT_SUCCESS
    }

    companion object {
        const val EXIT_SUCCESS = 0
        const val EXIT_DEAD_CODE_FOUND = 1
        const val EXIT_USAGE_ERROR = 2
        private const val USAGE =
            "Usage: dead-code-analyzer [<rootDir>] [--baseline <file> | --update-baseline <file>]"
    }
}
