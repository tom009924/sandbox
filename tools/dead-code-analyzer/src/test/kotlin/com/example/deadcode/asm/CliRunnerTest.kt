package com.example.deadcode.asm

import com.example.deadcode.asm.BytecodeTestFixtures.addMethod
import com.example.deadcode.asm.BytecodeTestFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class CliRunnerTest {
    @Test
    fun `parses baseline option without misinterpreting file path as rootDir`() {
        val options = CliOptions.parse(listOf("--baseline", "tools/dead-code-analyzer/baseline.txt"))

        assertEquals(File("."), options.rootDir)
        assertEquals(CliMode.VerifyBaseline(File("tools/dead-code-analyzer/baseline.txt")), options.mode)
    }

    @Test
    fun `parses rootDir and update-baseline option`() {
        val options = CliOptions.parse(listOf("/repo", "--update-baseline", "/repo/baseline.txt"))

        assertEquals(File("/repo"), options.rootDir)
        assertEquals(CliMode.UpdateBaseline(File("/repo/baseline.txt")), options.mode)
    }

    @Test
    fun `rejects invalid CLI argument combinations`() {
        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.parse(listOf("--baseline"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.parse(listOf("--baseline", "a.txt", "--update-baseline", "b.txt"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.parse(listOf("--unknown"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CliOptions.parse(listOf("dir1", "dir2"))
        }
    }

    @Test
    fun `runs update-baseline, verify pass, stale warning, and verify failure end to end`(@TempDir tempDir: File) {
        val classFile = File(tempDir, "services/svc/build/classes/kotlin/main/com/example/Dead.class")
        classFile.parentFile.mkdirs()
        classFile.writeBytes(
            buildClass("com/example/Dead") {
                addMethod("unused")
            },
        )
        val baselineFile = File(tempDir, "baseline.txt")

        val (reportCode, reportOut, _) = executeCli(listOf(tempDir.path))
        assertEquals(DeadCodeCliRunner.EXIT_SUCCESS, reportCode)
        assertTrue(reportOut.contains("class:[:services:svc] com.example.Dead"))

        val (updateCode, updateOut, _) = executeCli(
            listOf(tempDir.path, "--update-baseline", baselineFile.path),
        )
        assertEquals(DeadCodeCliRunner.EXIT_SUCCESS, updateCode)
        assertTrue(updateOut.contains("Updated baseline (1 entries)"))

        val (passCode, passOut, _) = executeCli(
            listOf(tempDir.path, "--baseline", baselineFile.path),
        )
        assertEquals(DeadCodeCliRunner.EXIT_SUCCESS, passCode)
        assertTrue(passOut.contains("OK: No new production dead code beyond baseline"))

        Baseline.write(baselineFile, listOf("class:[:services:svc] com.example.Dead", "class:[:services:svc] Stale"))
        val (staleCode, staleOut, _) = executeCli(
            listOf(tempDir.path, "--baseline", baselineFile.path),
        )
        assertEquals(DeadCodeCliRunner.EXIT_SUCCESS, staleCode)
        assertTrue(staleOut.contains("Stale baseline entries (1 - can be removed):"))

        Baseline.write(baselineFile, emptyList())
        val (failCode, failOut, _) = executeCli(
            listOf(tempDir.path, "--baseline", baselineFile.path),
        )
        assertEquals(DeadCodeCliRunner.EXIT_DEAD_CODE_FOUND, failCode)
        assertTrue(failOut.contains("NEW production dead code detected (1):"))
    }

    @Test
    fun `returns usage exit code on invalid arguments`() {
        val (code, _, err) = executeCli(listOf("--unknown-flag"))

        assertEquals(DeadCodeCliRunner.EXIT_USAGE_ERROR, code)
        assertTrue(err.contains("Usage: dead-code-analyzer"))
    }

    private fun executeCli(args: List<String>): Triple<Int, String, String> {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val runner = DeadCodeCliRunner(
            out = PrintStream(stdout),
            err = PrintStream(stderr),
        )
        val exitCode = runner.run(args)
        return Triple(exitCode, stdout.toString(), stderr.toString())
    }
}
