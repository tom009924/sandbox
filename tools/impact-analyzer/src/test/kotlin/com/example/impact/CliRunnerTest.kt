package com.example.impact

import com.example.impact.ImpactBytecodeFixtures.addMethod
import com.example.impact.ImpactBytecodeFixtures.atLine
import com.example.impact.ImpactBytecodeFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class CliRunnerTest {
    @Test
    fun `parses flags without positional rootDir and supports multiple targets and deps`() {
        val options = ImpactCliOptions.parse(
            listOf(
                "--git-diff",
                "origin/main",
                "--target",
                "TodoService.create",
                "--target",
                "ProjectService.list",
                "--dep",
                "io.jsonwebtoken:jjwt-api",
            ),
        )

        assertEquals(File("."), options.rootDir)
        assertEquals("origin/main", options.gitDiffRef)
        assertEquals(listOf("TodoService.create", "ProjectService.list"), options.targetPatterns)
        assertEquals(listOf("io.jsonwebtoken:jjwt-api"), options.depQueries)
    }

    @Test
    fun `rejects malformed CLI options and detects single-mode inputs`() {
        assertTrue(ImpactCliOptions.parse(listOf("--target", "Foo")).hasAnalysisInput)
        assertTrue(ImpactCliOptions.parse(listOf("--dep", "com.acme:lib")).hasAnalysisInput)

        assertThrows(IllegalArgumentException::class.java) {
            ImpactCliOptions.parse(listOf("--git-diff"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImpactCliOptions.parse(listOf("--target", "--dep"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImpactCliOptions.parse(listOf("--unknown"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImpactCliOptions.parse(listOf("rootA", "rootB", "--target", "Foo"))
        }
    }

    @Test
    fun `prints empty impact report cleanly when target matches nothing`(@TempDir tempDir: File) {
        val (code, stdout, _) = runCli(listOf(tempDir.path, "--target", "NoMatch"))
        assertEquals(ImpactCliRunner.EXIT_SUCCESS, code)
        assertTrue(stdout.contains("Impacted services (0): (none)"))
    }

    @Test
    fun `prints usage when no analysis flags are provided and returns usage error on bad flag`() {
        val (noArgCode, noArgOut, _) = runCli(emptyList())
        assertEquals(ImpactCliRunner.EXIT_SUCCESS, noArgCode)
        assertTrue(noArgOut.contains("Usage: impact-analyzer"))

        val (badCode, _, badErr) = runCli(listOf("--bad-flag"))
        assertEquals(ImpactCliRunner.EXIT_USAGE_ERROR, badCode)
        assertTrue(badErr.contains("Unknown option"))
    }

    @Test
    fun `formats full report with dependency warnings, fallback files, endpoints, and tests`(@TempDir tempDir: File) {
        val gradleHome = createStubGradleCacheJar(tempDir)
        writeStubServiceAndTestClasses(tempDir)

        val stubDiff = """
            diff --git a/application.yml b/application.yml
            +++ b/application.yml
            @@ -1 +1 @@
            diff --git a/services/todo-service/gradle.lockfile b/services/todo-service/gradle.lockfile
            +++ b/services/todo-service/gradle.lockfile
            @@ -1 +1 @@
            +com.acme:ext:1.0.0=runtimeClasspath
        """.trimIndent()

        val (exitCode, stdout, _) = runCli(
            args = listOf(tempDir.path, "--git-diff", "origin/main"),
            diffExecutor = GitDiffExecutor { _, _ -> stubDiff },
            gradleHome = gradleHome,
        )

        assertEquals(ImpactCliRunner.EXIT_SUCCESS, exitCode)
        assertTrue(stdout.contains("Spring AutoConfig, SPI/Driver"))
        assertTrue(stdout.contains("[WARNING] Global config/schema files changed"))
        assertTrue(stdout.contains("Impacted services (1): :services:todo-service"))
        assertTrue(stdout.contains("[:services:todo-service] (REST) com.example.Api.endpoint()"))
        assertTrue(stdout.contains("[:services:todo-service] com.example.ApiTest"))
    }

    private fun createStubGradleCacheJar(tempDir: File): File {
        val gradleHome = File(tempDir, "gradle-home")
        val jarDir = File(gradleHome, "caches/modules-2/files-2.1/com.acme/ext/1.0.0/hash")
        jarDir.mkdirs()
        JarOutputStream(File(jarDir, "ext-1.0.0.jar").outputStream()).use { jos ->
            for (entry in listOf("com/acme/ExtClient.class", "META-INF/spring.factories", "META-INF/services/p.Spi")) {
                jos.putNextEntry(JarEntry(entry))
                jos.write("stub".toByteArray())
                jos.closeEntry()
            }
        }
        return gradleHome
    }

    private fun writeStubServiceAndTestClasses(tempDir: File) {
        val mainClassFile = File(tempDir, "services/todo-service/build/classes/kotlin/main/com/example/Api.class")
        mainClassFile.parentFile.mkdirs()
        mainClassFile.writeBytes(
            buildClass("com/example/Api", sourceFile = "Api.kt") {
                addMethod(
                    name = "endpoint",
                    annotations = listOf("Lorg/springframework/web/bind/annotation/PostMapping;"),
                ) {
                    atLine(LINE_ENDPOINT)
                    visitMethodInsn(Opcodes.INVOKESTATIC, "com/acme/ExtClient", "call", "()V", false)
                }
            },
        )
        val testClassFile = File(tempDir, "services/todo-service/build/classes/kotlin/test/com/example/ApiTest.class")
        testClassFile.parentFile.mkdirs()
        testClassFile.writeBytes(
            buildClass("com/example/ApiTest") {
                addMethod("testsEndpoint") {
                    visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/Api", "endpoint", "()V", false)
                }
            },
        )
    }

    @Test
    fun `returns execution error code when git diff executor fails`(@TempDir tempDir: File) {
        val (code, _, stderr) = runCli(
            args = listOf(tempDir.path, "--git-diff", "bad-ref"),
            diffExecutor = GitDiffExecutor { _, _ -> error("git diff failed") },
        )
        assertEquals(ImpactCliRunner.EXIT_EXECUTION_ERROR, code)
        assertTrue(stderr.contains("git diff failed"))
    }

    private fun runCli(
        args: List<String>,
        diffExecutor: GitDiffExecutor = ProcessGitDiffExecutor,
        gradleHome: File = DependencyInspector.defaultGradleUserHome(),
    ): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val runner = ImpactCliRunner(
            diffParser = GitDiffParser(diffExecutor = diffExecutor),
            dependencyInspector = DependencyInspector(gradleUserHome = gradleHome),
            out = PrintStream(out),
            err = PrintStream(err),
        )
        val code = runner.run(args)
        return Triple(code, out.toString(), err.toString())
    }

    companion object {
        private const val LINE_ENDPOINT = 15
    }
}
