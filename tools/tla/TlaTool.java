import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM (Java 21 single-file source) helper for TLA+ / TLC:
 *  - traces: runs TLC BFS witness checks for key business rules and writes JSON traces
 *  - docs: generates docs/models/TLA_SPEC.md (invariants, operations table, Mermaid sequence diagrams)
 *  - check-docs: verifies docs/models/TLA_SPEC.md matches generated output
 */
public final class TlaTool {
    private static final List<String> WITNESS_RULES = List.of(
        "LAST_PROJECT_OWNER",
        "MEMBER_HAS_ASSIGNED_TODOS",
        "IDEMPOTENCY_REPLAY",
        "IDEMPOTENCY_CONFLICT",
        "ACTIVE_LIMIT_EXCEEDED",
        "INVALID_ASSIGNEE"
    );

    private TlaTool() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: java TlaTool.java <traces|docs|check-docs> <rootDir> <tla2toolsJar>");
            System.exit(1);
        }
        String mode = args[0];
        Path rootDir = Path.of(args[1]).toAbsolutePath();
        Path jarPath = Path.of(args[2]).toAbsolutePath();
        Path specFile = rootDir.resolve("docs/models/TodoSpec.tla");
        Path cfgFile = rootDir.resolve("docs/models/TodoSpec.cfg");
        Path tracesDir = rootDir.resolve("services/todo-service/build/generated/tla-traces");
        Path docFile = rootDir.resolve("docs/models/TLA_SPEC.md");

        switch (mode) {
            case "traces" -> generateTraces(rootDir, specFile, cfgFile, jarPath, tracesDir);
            case "docs" -> {
                if (!Files.isDirectory(tracesDir) || !Files.exists(tracesDir.resolve("witness-LAST_PROJECT_OWNER.json"))) {
                    generateTraces(rootDir, specFile, cfgFile, jarPath, tracesDir);
                }
                String md = buildMarkdown(specFile, tracesDir);
                Files.writeString(docFile, md, StandardCharsets.UTF_8);
                System.out.println("Generated " + docFile);
            }
            case "check-docs" -> {
                if (!Files.isDirectory(tracesDir) || !Files.exists(tracesDir.resolve("witness-LAST_PROJECT_OWNER.json"))) {
                    generateTraces(rootDir, specFile, cfgFile, jarPath, tracesDir);
                }
                String expected = buildMarkdown(specFile, tracesDir);
                if (!Files.exists(docFile) || !Files.readString(docFile, StandardCharsets.UTF_8).equals(expected)) {
                    System.err.println("docs/models/TLA_SPEC.md is out of date. Run './gradlew generateTlaDocs'.");
                    System.exit(1);
                }
                System.out.println("TLA+ spec doc is up to date: " + docFile);
            }
            default -> {
                System.err.println("Unknown mode: " + mode);
                System.exit(1);
            }
        }
    }

    private static void generateTraces(
        Path rootDir,
        Path specFile,
        Path cfgFile,
        Path jarPath,
        Path tracesDir
    ) throws Exception {
        deleteRecursively(tracesDir);
        Files.createDirectories(tracesDir);

        Path workDir = rootDir.resolve("build/tmp/tlc-witness");
        deleteRecursively(workDir);
        Files.createDirectories(workDir);

        Files.copy(specFile, workDir.resolve("TodoSpec.tla"));
        List<String> cfgLines = Files.readAllLines(cfgFile, StandardCharsets.UTF_8);
        StringBuilder baseCfg = new StringBuilder();
        for (String line : cfgLines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("VIEW ") && !trimmed.startsWith("INVARIANT ")) {
                baseCfg.append(line).append('\n');
            }
        }
        baseCfg.append("INVARIANT WitnessNotReached\n");
        Path witnessCfg = workDir.resolve("Witness.cfg");
        Files.writeString(witnessCfg, baseCfg.toString(), StandardCharsets.UTF_8);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        for (String rule : WITNESS_RULES) {
            String modName = "Witness_" + rule;
            Path modFile = workDir.resolve(modName + ".tla");
            Files.writeString(
                modFile,
                "---- MODULE " + modName + " ----\n"
                    + "EXTENDS TodoSpec\n"
                    + "WitnessNotReached == lastResult.code /= \"" + rule + "\"\n"
                    + "====\n",
                StandardCharsets.UTF_8
            );
            Path metaDir = workDir.resolve("states-" + rule);
            Process proc = new ProcessBuilder(
                javaBin,
                "-Xmx256m",
                "-XX:+UseParallelGC",
                "-cp",
                jarPath.toString(),
                "tlc2.TLC",
                "-deadlock",
                "-nowarning",
                "-fp",
                "0",
                "-workers",
                "1",
                "-cleanup",
                "-metadir",
                metaDir.toString(),
                "-config",
                witnessCfg.toString(),
                modFile.toString()
            )
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = proc.waitFor();
            List<Map<String, String>> steps = parseTlcLastResults(output);
            if (exitCode != 12 || steps.isEmpty() || !rule.equals(steps.get(steps.size() - 1).get("code"))) {
                throw new IllegalStateException("TLC failed to find witness trace for " + rule + " (exit=" + exitCode + "):\n" + output);
            }
            Files.writeString(tracesDir.resolve("witness-" + rule + ".json"), encodeTraceJson(rule, steps), StandardCharsets.UTF_8);
        }
        System.out.println("Generated " + WITNESS_RULES.size() + " TLC shortest-path witness traces in " + tracesDir);
    }

    private static List<Map<String, String>> parseTlcLastResults(String output) {
        String[] blocks = output.split("(?m)^State \\d+: ");
        List<Map<String, String>> results = new ArrayList<>();
        Pattern fieldPattern = Pattern.compile("(\\w+)\\s*\\|->\\s*(\"[^\"]*\"|TRUE|FALSE|-?\\d+)");
        for (int i = 1; i < blocks.length; i++) {
            String block = blocks[i];
            int idx = block.indexOf("lastResult =");
            if (idx < 0) continue;
            int start = block.indexOf('[', idx);
            int end = block.indexOf(']', start);
            if (start < 0 || end < 0) continue;
            String rec = block.substring(start + 1, end);
            Map<String, String> map = new LinkedHashMap<>();
            Matcher m = fieldPattern.matcher(rec);
            while (m.find()) {
                String val = m.group(2);
                if (val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                map.put(m.group(1), val);
            }
            String op = map.get("operation");
            if (op != null && !"init".equals(op)) {
                results.add(map);
            }
        }
        return results;
    }

    private static String encodeTraceJson(String rule, List<Map<String, String>> steps) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"rule\": \"").append(rule).append("\",\n  \"steps\": [\n");
        for (int i = 0; i < steps.size(); i++) {
            sb.append("    {");
            int j = 0;
            for (Map.Entry<String, String> e : steps.get(i).entrySet()) {
                if (j++ > 0) sb.append(", ");
                String v = e.getValue();
                String jsonVal;
                if ("TRUE".equals(v)) {
                    jsonVal = "true";
                } else if ("FALSE".equals(v)) {
                    jsonVal = "false";
                } else if (v.matches("-?\\d+")) {
                    jsonVal = v;
                } else {
                    jsonVal = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
                }
                sb.append("\"").append(e.getKey()).append("\": ").append(jsonVal);
            }
            sb.append("}");
            if (i < steps.size() - 1) sb.append(",");
            sb.append("\n");
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    private static String buildMarkdown(Path specFile, Path tracesDir) throws IOException {
        List<String> lines = Files.readAllLines(specFile, StandardCharsets.UTF_8);

        List<String[]> invariants = new ArrayList<>();
        Pattern invPattern = Pattern.compile("^(Inv[A-Za-z0-9_]+)\\s*==");
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = invPattern.matcher(lines.get(i));
            if (!m.find()) continue;
            List<String> comments = new ArrayList<>();
            int j = i - 1;
            while (j >= 0 && lines.get(j).trim().startsWith("\\*")) {
                comments.add(0, lines.get(j).trim().substring(2).trim());
                j--;
            }
            invariants.add(new String[] {m.group(1), String.join(" ", comments)});
        }

        record OpInfo(String method, String path, String opId, String notes, List<String> outcomes) {}
        List<OpInfo> operations = new ArrayList<>();
        Pattern opHeader = Pattern.compile("^\\\\\\*\\s*(GET|POST|PUT|PATCH|DELETE)\\s+(\\S+)\\s+\\(operationId:\\s*([A-Za-z0-9_]+)\\)");
        Pattern outcomePat = Pattern.compile("Outcome\\(\"[^\"]+\",[^)]+,\\s*(\\d+),\\s*\"([^\"]+)\"\\)");
        for (int i = 0; i < lines.size(); i++) {
            Matcher hdr = opHeader.matcher(lines.get(i));
            if (!hdr.find()) continue;
            List<String> notes = new ArrayList<>();
            int k = i + 1;
            while (k < lines.size() && lines.get(k).trim().startsWith("\\*")) {
                notes.add(lines.get(k).trim().substring(2).trim());
                k++;
            }
            StringBuilder body = new StringBuilder();
            for (int m = k; m < lines.size(); m++) {
                if (m > k && lines.get(m).startsWith("\\*")) break;
                body.append(lines.get(m)).append('\n');
            }
            Set<String> seen = new LinkedHashSet<>();
            List<String[]> pairs = new ArrayList<>();
            Matcher om = outcomePat.matcher(body.toString());
            while (om.find()) {
                String key = om.group(1) + ":" + om.group(2);
                if (seen.add(key)) {
                    pairs.add(new String[] {om.group(1), om.group(2)});
                }
            }
            pairs.sort(Comparator.comparingInt((String[] p) -> Integer.parseInt(p[0])).thenComparing(p -> p[1]));
            List<String> formatted = pairs.stream().map(p -> "`" + p[0] + " " + p[1] + "`").toList();
            operations.add(new OpInfo(hdr.group(1), hdr.group(2), hdr.group(3), String.join(" ", notes), formatted));
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Business Logic Specification (Generated from TLA+ / TLC)\n\n");
        sb.append("<!-- AUTO-GENERATED from docs/models/TodoSpec.tla by tools/tla/TlaTool.java -->\n\n");
        sb.append("OpenAPI (`docs/openapi.yaml`) に現れない状態遷移・業務ルール・不変条件を、形式仕様 [`docs/models/TodoSpec.tla`](TodoSpec.tla) と TLC 最短経路 Witness トレースから **100% JVM / Gradle** で自動導出した合意用ドキュメントです。\n\n");

        sb.append("## 1. System-Wide Invariants (TLC により全状態網羅検証される業務ルール)\n\n");
        sb.append("| Invariant | Business Rule |\n| --- | --- |\n");
        for (String[] inv : invariants) {
            sb.append("| `").append(inv[0]).append("` | ").append(inv[1]).append(" |\n");
        }
        sb.append("\n");

        sb.append("## 2. Operations & Decision Outcomes (OpenAPI `operationId` 別ルール)\n\n");
        sb.append("| Method & Path | `operationId` | Outcomes (HTTP Status & Code) | Notes |\n| --- | --- | --- | --- |\n");
        for (OpInfo op : operations) {
            sb.append("| `").append(op.method()).append(" ").append(op.path()).append("` | `").append(op.opId()).append("` | ")
                .append(String.join("<br>", op.outcomes())).append(" | ")
                .append(op.notes().isEmpty() ? "-" : op.notes()).append(" |\n");
        }
        sb.append("\n");

        sb.append("## 3. Shortest-Path Verified Scenarios (TLC BFS 最短経路から自動生成したシーケンス図)\n\n");
        sb.append("以下のシーケンス図は手書きではなく、TLC の幅優先探索（BFS）が見つけた**最短到達経路（Witness トレース）**から自動生成されています。\n\n");

        Pattern stepPat = Pattern.compile("\\{([^}]+)\\}");
        Pattern kvPat = Pattern.compile("\"(\\w+)\":\\s*(\"([^\"]*)\"|true|false|-?\\d+)");
        for (String rule : WITNESS_RULES) {
            Path traceFile = tracesDir.resolve("witness-" + rule + ".json");
            if (!Files.exists(traceFile)) continue;
            String text = Files.readString(traceFile, StandardCharsets.UTF_8);
            int stepsIdx = text.indexOf("\"steps\"");
            String section = stepsIdx >= 0 ? text.substring(stepsIdx) : text;
            List<Map<String, String>> steps = new ArrayList<>();
            Matcher sm = stepPat.matcher(section);
            while (sm.find()) {
                Map<String, String> map = new LinkedHashMap<>();
                Matcher km = kvPat.matcher(sm.group(1));
                while (km.find()) {
                    String raw = km.group(2);
                    map.put(km.group(1), raw.startsWith("\"") ? km.group(3) : raw);
                }
                steps.add(map);
            }

            sb.append("### Rule: `").append(rule).append("`\n\n");
            sb.append("```mermaid\nsequenceDiagram\n");
            Set<String> actors = new LinkedHashSet<>();
            for (Map<String, String> s : steps) {
                String a = s.get("actor");
                if (a != null && !"NONE".equals(a)) actors.add(a);
            }
            for (String a : actors) {
                sb.append("  actor ").append(a).append("\n");
            }
            sb.append("  participant API as Todo API\n");
            for (Map<String, String> s : steps) {
                String op = s.get("operation");
                if (op == null) continue;
                String actor = s.getOrDefault("actor", "NONE");
                int status = Integer.parseInt(s.getOrDefault("httpStatus", "0"));
                String code = s.getOrDefault("code", "");
                if ("advanceTime".equals(op)) {
                    sb.append("  Note over API: +24h elapsed (Idempotency TTL expired)\n");
                    continue;
                }
                List<String> argParts = new ArrayList<>();
                addPositiveInt(argParts, "project=#", s.get("pid"));
                addPositiveInt(argParts, "todo=#", s.get("tid"));
                addNonNone(argParts, "target=", s.get("target"));
                if ("addProjectMember".equals(op)) addNonNone(argParts, "role=", s.get("role"));
                addNonNone(argParts, "key=", s.get("key"));
                addNonNone(argParts, "assignee=", s.get("assignee"));
                if ("updateUserSettings".equals(op)) addPositiveInt(argParts, "maxActive=", s.get("limit"));

                sb.append("  ").append(actor).append("->>API: ").append(op).append("(")
                    .append(String.join(", ", argParts)).append(")\n");
                String arrow = status >= 400 ? "--x" : "-->>";
                sb.append("  API").append(arrow).append(actor).append(": ").append(status).append(" ").append(code).append("\n");
            }
            sb.append("```\n\n");
        }
        return sb.toString().stripTrailing() + "\n";
    }

    private static void addPositiveInt(List<String> out, String prefix, String raw) {
        if (raw == null) return;
        try {
            int val = Integer.parseInt(raw);
            if (val > 0) out.add(prefix + val);
        } catch (NumberFormatException ignored) {}
    }

    private static void addNonNone(List<String> out, String prefix, String raw) {
        if (raw != null && !"NONE".equals(raw)) {
            out.add(prefix + raw);
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        }
    }
}
