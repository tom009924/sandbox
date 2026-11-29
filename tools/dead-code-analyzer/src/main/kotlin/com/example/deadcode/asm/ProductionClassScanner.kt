package com.example.deadcode.asm

import java.io.File

class ProductionClassScanner(
    private val moduleGroupNames: List<String> = DEFAULT_MODULE_GROUPS,
    private val relativeClassDirs: List<String> = DEFAULT_CLASS_DIRS,
) {
    fun scan(rootDir: File): List<ClassInput> =
        discoverModules(rootDir).flatMap { (modulePath, moduleDir) ->
            scanModuleClasses(modulePath, moduleDir)
        }

    private fun discoverModules(rootDir: File): List<Pair<String, File>> =
        moduleGroupNames
            .map { File(rootDir, it) }
            .filter { it.isDirectory }
            .flatMap { groupDir ->
                groupDir.listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedBy { it.name }
                    .orEmpty()
                    .map { moduleDir -> ":${groupDir.name}:${moduleDir.name}" to moduleDir }
            }

    private fun scanModuleClasses(modulePath: String, moduleDir: File): List<ClassInput> =
        relativeClassDirs
            .map { File(moduleDir, it) }
            .filter { it.isDirectory }
            .flatMap { classDir ->
                classDir.walkTopDown()
                    .filter { it.isFile && it.extension == CLASS_FILE_EXTENSION }
                    .sortedBy { it.invariantSeparatorsPath }
                    .map { ClassInput(modulePath, it.readBytes()) }
                    .toList()
            }

    companion object {
        private const val CLASS_FILE_EXTENSION = "class"
        val DEFAULT_MODULE_GROUPS = listOf("libs", "services")
        val DEFAULT_CLASS_DIRS = listOf("build/classes/kotlin/main", "build/classes/java/main")
    }
}
