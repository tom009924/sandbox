package com.example.impact

import com.example.impact.ImpactBytecodeFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ModuleClassScannerTest {
    private val scanner = ModuleClassScanner()

    @Test
    fun `discovers main and test classes across libs and services in deterministic order`(@TempDir tempDir: File) {
        val libMain = writeClass(
            tempDir,
            "libs/core/build/classes/kotlin/main/com/example/Core.class",
            "com/example/Core",
        )
        val svcMain = writeClass(
            tempDir,
            "services/app/build/classes/java/main/com/example/App.class",
            "com/example/App",
        )
        val svcTest = writeClass(
            tempDir,
            "services/app/build/classes/kotlin/test/com/example/AppTest.class",
            "com/example/AppTest",
        )

        val inputs = scanner.scan(tempDir)

        assertEquals(
            listOf(
                ClassFileInput(":libs:core", isTest = false, bytes = libMain),
                ClassFileInput(":services:app", isTest = false, bytes = svcMain),
                ClassFileInput(":services:app", isTest = true, bytes = svcTest),
            ),
            inputs,
        )
    }

    private fun writeClass(root: File, relativePath: String, internalName: String): ByteArray {
        val bytes = buildClass(internalName)
        val file = File(root, relativePath)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        return bytes
    }
}
