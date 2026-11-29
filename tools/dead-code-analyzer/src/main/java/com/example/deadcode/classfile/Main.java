package com.example.deadcode.classfile;

import java.nio.file.Path;
import java.util.List;

public final class Main {
    public static void main(String[] args) throws Exception {
        Path rootDir = Path.of(".");
        Path baselinePath = null;
        Path updateBaselinePath = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--baseline" -> { if (i + 1 < args.length) baselinePath = Path.of(args[++i]); }
                case "--update-baseline" -> { if (i + 1 < args.length) updateBaselinePath = Path.of(args[++i]); }
                default -> { if (!args[i].startsWith("--")) rootDir = Path.of(args[i]); }
            }
        }

        ClassFileDeadCodeAnalyzer analyzer = new ClassFileDeadCodeAnalyzer();
        List<ClassFileDeadCodeAnalyzer.ClassInput> inputs = analyzer.discoverProductionClasses(rootDir);
        ClassFileDeadCodeAnalyzer.AnalysisReport report = analyzer.analyze(inputs);
        List<String> findings = report.findings();

        System.out.printf(
            "Class-File API Dead Code Report (JDK 25, src/main only, Spring Bean-aware): %d classes | %d ms%n",
            report.scannedClasses(), report.elapsedMs()
        );
        System.out.printf(
            "Total findings: %d (%d classes/beans, %d methods)%n",
            findings.size(), report.deadClasses().size(), report.deadMethods().size()
        );

        if (updateBaselinePath != null) {
            Baseline.write(updateBaselinePath, findings);
            System.out.printf("Updated baseline (%d entries) at %s%n", findings.size(), updateBaselinePath);
            return;
        }

        if (baselinePath != null) {
            Baseline.Diff diff = Baseline.diff(findings, Baseline.read(baselinePath));
            if (!diff.staleEntries().isEmpty()) {
                System.out.printf("Stale baseline entries (%d - can be removed):%n", diff.staleEntries().size());
                diff.staleEntries().forEach(e -> System.out.println("  - " + e));
            }
            if (!diff.newFindings().isEmpty()) {
                System.out.printf("NEW production dead code detected (%d):%n", diff.newFindings().size());
                diff.newFindings().forEach(e -> System.out.println("  + " + e));
                System.exit(1);
            }
            System.out.printf("OK: No new production dead code beyond baseline (%d baselined).%n", diff.baselineSize());
        } else {
            findings.forEach(f -> System.out.println("  " + f));
        }
    }
}
