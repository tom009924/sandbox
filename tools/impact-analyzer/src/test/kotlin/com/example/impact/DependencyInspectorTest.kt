package com.example.impact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class DependencyInspectorTest {
    @Test
    fun `resolves coordinates from gradle lockfiles by exact or partial query`(@TempDir tempDir: File) {
        val lockfile = File(tempDir, "services/api/gradle.lockfile")
        lockfile.parentFile.mkdirs()
        lockfile.writeText(
            """
            # Gradle lockfile
            io.jsonwebtoken:jjwt-api:0.12.6=compileClasspath,runtimeClasspath
            org.ow2.asm:asm:9.7.1=compileClasspath
            empty=
            """.trimIndent(),
        )

        val inspector = DependencyInspector(tempDir)
        val resolved = inspector.resolveLockfileCoordinates(
            rootDir = tempDir,
            depQueries = listOf("io.jsonwebtoken:jjwt-api", "asm", "com.custom:direct:1.0.0"),
        )

        assertEquals(
            listOf(
                "io.jsonwebtoken:jjwt-api:0.12.6",
                "org.ow2.asm:asm:9.7.1",
                "com.custom:direct:1.0.0",
            ),
            resolved,
        )
        assertEquals(emptyList<String>(), inspector.resolveLockfileCoordinates(tempDir, emptyList()))
    }

    @Test
    fun `inspects JAR classes, Spring AutoConfiguration, and SPI entries from cache`(@TempDir tempDir: File) {
        val cacheHashDir = File(
            tempDir,
            "caches/modules-2/files-2.1/com.acme/demo-lib/1.2.0/abcd1234",
        )
        cacheHashDir.mkdirs()
        createJar(
            File(cacheHashDir, "demo-lib-1.2.0-sources.jar"),
            listOf("com/acme/IgnoredSource.java"),
        )
        createJar(
            File(cacheHashDir, "demo-lib-1.2.0.jar"),
            listOf(
                "com/acme/Client.class",
                "module-info.class",
                "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports",
                "META-INF/services/java.sql.Driver",
            ),
        )

        val inspector = DependencyInspector(gradleUserHome = tempDir)
        val info = inspector.inspectFromCache("com.acme:demo-lib:1.2.0")

        assertNotNull(info)
        assertEquals(setOf("com/acme/Client"), info!!.classNames)
        assertTrue(info.hasSpringAutoConfig)
        assertTrue(info.hasSpiServices)

        assertNull(inspector.inspectFromCache("invalid-coord"))
        assertNull(inspector.inspectFromCache("com.acme:missing:1.0.0"))
    }

    private fun createJar(jarFile: File, entryNames: List<String>) {
        JarOutputStream(jarFile.outputStream()).use { jos ->
            for (name in entryNames) {
                jos.putNextEntry(JarEntry(name))
                jos.write("stub".toByteArray())
                jos.closeEntry()
            }
        }
    }
}
