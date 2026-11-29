package com.example.impact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class GitDiffParserTest {
    private val parser = GitDiffParser()

    @Test
    fun `parses module-scoped line hunks, lockfile updates, fallback files, and ignores deleted file hunks`() {
        val diffText = """
            diff --git a/services/todo-service/src/main/kotlin/UserRepo.kt b/services/todo-service/src/main/kotlin/UserRepo.kt
            --- a/services/todo-service/src/main/kotlin/UserRepo.kt
            +++ b/services/todo-service/src/main/kotlin/UserRepo.kt
            @@ -10,0 +11,3 @@
            @@ -25,2 +30,0 @@
            diff --git a/services/todo-service/src/main/kotlin/Removed.kt b/services/todo-service/src/main/kotlin/Removed.kt
            deleted file mode 100644
            --- a/services/todo-service/src/main/kotlin/Removed.kt
            +++ /dev/null
            @@ -1,40 +0,0 @@
            diff --git a/services/todo-service/gradle.lockfile b/services/todo-service/gradle.lockfile
            --- a/services/todo-service/gradle.lockfile
            +++ b/services/todo-service/gradle.lockfile
            @@ -5 +5 @@
            -io.jsonwebtoken:jjwt-api:0.12.5=compileClasspath
            +io.jsonwebtoken:jjwt-api:0.12.6=compileClasspath
            diff --git a/docs/openapi.yaml b/docs/openapi.yaml
            --- a/docs/openapi.yaml
            +++ b/docs/openapi.yaml
            @@ -1 +1 @@
        """.trimIndent()

        val changes = parser.parseDiffText(diffText)

        assertEquals(
            setOf(11, 12, 13, 30),
            changes.changedLinesBySource[SourceFileKey(":services:todo-service", "UserRepo.kt")],
        )
        assertEquals(listOf("docs/openapi.yaml"), changes.fallbackFiles)
        assertEquals(listOf("io.jsonwebtoken:jjwt-api:0.12.6"), changes.updatedDependencies)
    }

    @Test
    fun `executes git diff in repository and fails on invalid ref`(@TempDir tempDir: File) {
        runGit(tempDir, "init")
        runGit(tempDir, "config", "user.name", "Test")
        runGit(tempDir, "config", "user.email", "test@example.com")

        val src = File(tempDir, "libs/common/src/main/kotlin/Helper.kt")
        src.parentFile.mkdirs()
        src.writeText("fun a() = 1\n")
        runGit(tempDir, "add", ".")
        runGit(tempDir, "commit", "-m", "initial")

        src.writeText("fun a() = 2\n")
        val changes = parser.diffAgainst(tempDir, "HEAD")
        assertEquals(
            setOf(1),
            changes.changedLinesBySource[SourceFileKey(":libs:common", "Helper.kt")],
        )

        val ex = assertThrows(IllegalStateException::class.java) {
            parser.diffAgainst(tempDir, "non-existent-ref-xyz")
        }
        assertTrue(ex.message.orEmpty().contains("failed"))
    }

    private fun runGit(dir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", dir.absolutePath) + args)
            .redirectErrorStream(true)
            .start()
        process.inputStream.readBytes()
        check(process.waitFor() == 0)
    }
}
