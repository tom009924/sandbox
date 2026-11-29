package com.example.deadcode.classfile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public final class Baseline {
    private static final String HEADER =
        "# Production dead-code baseline (JDK 25 Class-File API analyzer). Regenerate with --update-baseline.\n";

    private Baseline() {}

    public record Diff(List<String> newFindings, List<String> staleEntries, int baselineSize) {}

    public static Set<String> parse(List<String> lines) {
        return lines.stream()
            .map(String::trim)
            .filter(line -> !line.isEmpty() && !line.startsWith("#"))
            .collect(Collectors.toSet());
    }

    public static Set<String> read(Path path) throws IOException {
        return Files.exists(path) ? parse(Files.readAllLines(path)) : Set.of();
    }

    public static void write(Path path, List<String> findings) throws IOException {
        Path parent = path.getParent();
        if (parent != null) Files.createDirectories(parent);
        String body = findings.isEmpty() ? "" : String.join("\n", findings) + "\n";
        Files.writeString(path, HEADER + body);
    }

    public static Diff diff(List<String> findings, Set<String> baseline) {
        Set<String> current = Set.copyOf(findings);
        List<String> newFindings = findings.stream().filter(f -> !baseline.contains(f)).toList();
        List<String> stale = baseline.stream().filter(b -> !current.contains(b)).sorted().toList();
        return new Diff(newFindings, stale, baseline.size());
    }
}
