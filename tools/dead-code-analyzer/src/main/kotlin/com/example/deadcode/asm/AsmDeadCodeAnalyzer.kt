package com.example.deadcode.asm

import java.io.File
import kotlin.system.measureTimeMillis

class AsmDeadCodeAnalyzer(
    private val rules: AnalysisRules = AnalysisRules.DEFAULT,
    private val classScanner: ProductionClassScanner = ProductionClassScanner(),
) {
    private val bytecodeScanner = ClassBytecodeScanner(rules)

    fun discoverProductionClasses(rootDir: File): List<ClassInput> =
        classScanner.scan(rootDir)

    fun analyze(inputs: List<ClassInput>): AnalysisReport {
        val graph = ReferenceGraph()
        lateinit var findings: Pair<List<DeadCodeFinding.DeadClass>, List<DeadCodeFinding.DeadMethod>>
        val elapsedMs = measureTimeMillis {
            inputs.forEach { bytecodeScanner.scan(it, graph) }
            findings = ReachabilityResolver.resolveAndCollect(graph)
        }
        val (deadClasses, deadMethods) = findings
        return AnalysisReport(
            scannedClasses = inputs.size,
            deadClasses = deadClasses.map(DeadCodeFinding::format),
            deadMethods = deadMethods.map(DeadCodeFinding::format),
            elapsedMs = elapsedMs,
        )
    }
}
