package com.example.impact

import java.io.File
import java.util.zip.ZipFile

class DependencyInspector(
    private val gradleUserHome: File = defaultGradleUserHome(),
) {
    fun resolveLockfileCoordinates(rootDir: File, depQueries: List<String>): List<String> {
        if (depQueries.isEmpty()) return emptyList()
        val lockedCoordinates = discoverLockedCoordinates(rootDir)
        return depQueries.flatMap { query ->
            if (query.count { it == ':' } == COORDINATE_COLON_COUNT) {
                listOf(query)
            } else {
                lockedCoordinates.filter { it.startsWith("$query:") || it.contains(query) }
            }
        }.distinct()
    }

    fun inspectFromCache(coordinate: String): DependencyArtifact? {
        val parts = coordinate.split(':')
        if (parts.size != COORDINATE_PARTS_COUNT) return null
        val (group, artifact, version) = parts
        val versionDir = File(gradleUserHome, "caches/modules-2/files-2.1/$group/$artifact/$version")
        return findPrimaryJar(versionDir, artifact, version)?.let { inspectJar(coordinate, it) }
    }

    fun inspectJar(coordinate: String, jarFile: File): DependencyArtifact {
        val classNames = mutableSetOf<String>()
        var hasAutoConfig = false
        var hasSpi = false

        ZipFile(jarFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entryName = entries.nextElement().name
                when {
                    isTrackableClassEntry(entryName) -> classNames.add(entryName.removeSuffix(CLASS_SUFFIX))
                    isSpringAutoConfigEntry(entryName) -> hasAutoConfig = true
                    isSpiServiceEntry(entryName) -> hasSpi = true
                }
            }
        }
        return DependencyArtifact(
            coordinate = coordinate,
            jarFile = jarFile,
            classNames = classNames,
            hasSpringAutoConfig = hasAutoConfig,
            hasSpiServices = hasSpi,
        )
    }

    private fun discoverLockedCoordinates(rootDir: File): List<String> =
        rootDir.walkTopDown()
            .maxDepth(MAX_LOCKFILE_SEARCH_DEPTH)
            .filter { it.isFile && it.name == LOCKFILE_NAME }
            .flatMap { lockfile ->
                lockfile.readLines()
                    .asSequence()
                    .filter { !it.startsWith("#") && '=' in it }
                    .map { it.substringBefore('=') }
            }
            .distinct()
            .toList()

    private fun findPrimaryJar(versionDir: File, artifact: String, version: String): File? {
        if (!versionDir.isDirectory) return null
        val exactJarName = "$artifact-$version.jar"
        return versionDir.walkTopDown()
            .firstOrNull { it.isFile && it.name == exactJarName }
            ?: versionDir.walkTopDown().firstOrNull {
                it.isFile && it.extension == "jar" && !it.name.endsWith("-sources.jar")
            }
    }

    private fun isTrackableClassEntry(entryName: String): Boolean =
        entryName.endsWith(CLASS_SUFFIX) &&
            !entryName.endsWith("module-info.class") &&
            !entryName.startsWith("META-INF/")

    private fun isSpringAutoConfigEntry(entryName: String): Boolean =
        (entryName.startsWith("META-INF/spring/") && entryName.endsWith(".imports")) ||
            entryName == "META-INF/spring.factories"

    private fun isSpiServiceEntry(entryName: String): Boolean =
        entryName.startsWith("META-INF/services/") && !entryName.endsWith("/")

    companion object {
        private const val LOCKFILE_NAME = "gradle.lockfile"
        private const val CLASS_SUFFIX = ".class"
        private const val COORDINATE_COLON_COUNT = 2
        private const val COORDINATE_PARTS_COUNT = 3
        private const val MAX_LOCKFILE_SEARCH_DEPTH = 4

        fun defaultGradleUserHome(): File =
            File(System.getenv("GRADLE_USER_HOME") ?: "${System.getProperty("user.home")}/.gradle")
    }
}
