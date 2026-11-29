package com.example.impact

import java.io.File

class ModuleClassScanner(
    private val moduleGroups: List<String> = DEFAULT_MODULE_GROUPS,
    private val classDirectories: List<Pair<String, Boolean>> = DEFAULT_CLASS_DIRS,
) {
    fun scan(rootDir: File): List<ClassFileInput> =
        discoverModules(rootDir).flatMap { (moduleName, moduleDir) ->
            scanModule(moduleName, moduleDir)
        }

    private fun discoverModules(rootDir: File): List<Pair<String, File>> =
        moduleGroups
            .map { File(rootDir, it) }
            .filter { it.isDirectory }
            .flatMap { groupDir ->
                groupDir.listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedBy { it.name }
                    .orEmpty()
                    .map { moduleDir -> ":${groupDir.name}:${moduleDir.name}" to moduleDir }
            }

    private fun scanModule(moduleName: String, moduleDir: File): List<ClassFileInput> =
        classDirectories.flatMap { (relativeDir, isTest) ->
            val dir = File(moduleDir, relativeDir)
            if (!dir.isDirectory) {
                emptyList()
            } else {
                dir.walkTopDown()
                    .filter { it.isFile && it.extension == CLASS_EXTENSION }
                    .sortedBy { it.invariantSeparatorsPath }
                    .map { ClassFileInput(moduleName, isTest, it.readBytes()) }
                    .toList()
            }
        }

    companion object {
        private const val CLASS_EXTENSION = "class"
        val DEFAULT_MODULE_GROUPS = listOf("libs", "services")
        val DEFAULT_CLASS_DIRS = listOf(
            "build/classes/kotlin/main" to false,
            "build/classes/java/main" to false,
            "build/classes/kotlin/test" to true,
            "build/classes/java/test" to true,
        )
    }
}
