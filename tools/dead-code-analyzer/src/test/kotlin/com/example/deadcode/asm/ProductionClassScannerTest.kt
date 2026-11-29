package com.example.deadcode.asm

import com.example.deadcode.asm.BytecodeTestFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProductionClassScannerTest {
    private val scanner = ProductionClassScanner()

    @Test
    fun `discovers main kotlin and java classes in deterministic order while ignoring test outputs`(
        @TempDir tempDir: File,
    ) {
        val libClass = writeClassFile(
            tempDir,
            "libs/common/build/classes/kotlin/main/com/example/Lib.class",
            "com/example/Lib",
        )
        val svcJavaClass = writeClassFile(
            tempDir,
            "services/alpha/build/classes/java/main/com/example/JavaApi.class",
            "com/example/JavaApi",
        )
        val svcKotlinClass = writeClassFile(
            tempDir,
            "services/beta/build/classes/kotlin/main/com/example/Beta.class",
            "com/example/Beta",
        )
        writeClassFile(
            tempDir,
            "services/beta/build/classes/kotlin/test/com/example/BetaTest.class",
            "com/example/BetaTest",
        )
        File(tempDir, "services/beta/build/classes/kotlin/main/META-INF").apply {
            mkdirs()
            File(this, "spring.factories").writeText("ignored")
        }

        val discovered = scanner.scan(tempDir)

        assertEquals(
            listOf(
                ClassInput(":libs:common", libClass),
                ClassInput(":services:alpha", svcJavaClass),
                ClassInput(":services:beta", svcKotlinClass),
            ),
            discovered,
        )
    }

    private fun writeClassFile(rootDir: File, relativePath: String, internalName: String): ByteArray {
        val bytes = buildClass(internalName)
        val file = File(rootDir, relativePath)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        return bytes
    }
}
