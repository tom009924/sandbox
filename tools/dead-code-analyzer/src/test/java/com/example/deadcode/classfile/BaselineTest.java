package com.example.deadcode.classfile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BaselineTest {
    @Test
    void parsesBaselineIgnoringCommentsAndBlankLines() {
        Set<String> parsed = Baseline.parse(List.of(
            "# header comment",
            "",
            "  method:[:svc] com.example.A.b()V  ",
            "class:[:svc] com.example.Dead"
        ));
        assertEquals(Set.of("method:[:svc] com.example.A.b()V", "class:[:svc] com.example.Dead"), parsed);
    }

    @Test
    void computesNewFindingsAndStaleEntriesAccurately() {
        Baseline.Diff diff = Baseline.diff(List.of("b", "c"), Set.of("a", "b"));
        assertEquals(List.of("c"), diff.newFindings());
        assertEquals(List.of("a"), diff.staleEntries());
        assertEquals(2, diff.baselineSize());
    }

    @Test
    void writesAndReadsBaselineFile(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("baseline.txt");
        List<String> findings = List.of("class:[:svc] com.example.X", "method:[:svc] com.example.Y.z()V");

        Baseline.write(file, findings);
        assertEquals(Set.copyOf(findings), Baseline.read(file));
    }
}
