package com.example.impact

import java.io.File

fun interface GitDiffExecutor {
    fun runDiff(rootDir: File, baseRef: String): String
}

object ProcessGitDiffExecutor : GitDiffExecutor {
    override fun runDiff(rootDir: File, baseRef: String): String {
        val process = ProcessBuilder(
            "git",
            "-C",
            rootDir.absolutePath,
            "diff",
            "--unified=0",
            baseRef,
        ).redirectErrorStream(true).start()

        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        check(exitCode == 0) {
            "git diff against '$baseRef' failed (exit $exitCode): ${output.trim()}"
        }
        return output
    }
}

class GitDiffParser(
    private val rules: ImpactRules = ImpactRules.DEFAULT,
    private val diffExecutor: GitDiffExecutor = ProcessGitDiffExecutor,
) {
    fun diffAgainst(rootDir: File, baseRef: String): GitDiffChanges =
        parseDiffText(diffExecutor.runDiff(rootDir, baseRef))

    fun parseDiffText(diffText: String): GitDiffChanges {
        val state = DiffParseState()
        for (line in diffText.lineSequence()) {
            parseDiffLine(line, state)
        }
        return GitDiffChanges(
            changedLinesBySource = state.changedLinesBySource,
            fallbackFiles = state.fallbackFiles.distinct(),
            updatedDependencies = state.updatedDeps.toList(),
        )
    }

    private fun parseDiffLine(line: String, state: DiffParseState) {
        when {
            line.startsWith(DIFF_HEADER_PREFIX) || line == DEV_NULL_TARGET -> {
                state.currentPath = null
            }
            line.startsWith(TARGET_FILE_PREFIX) -> {
                val path = line.removePrefix(TARGET_FILE_PREFIX)
                state.currentPath = path
                if (rules.isGlobalFallbackFile(path)) {
                    state.fallbackFiles.add(path)
                }
            }
            state.currentPath?.endsWith(LOCKFILE_NAME) == true -> {
                LOCK_ENTRY_REGEX.matchEntire(line)?.let { match ->
                    state.updatedDeps.add(match.groupValues[1])
                }
            }
            line.startsWith(HUNK_PREFIX) -> {
                val path = state.currentPath ?: return
                recordHunkLines(path, line, state.changedLinesBySource)
            }
        }
    }

    private fun recordHunkLines(
        repoRelativePath: String,
        hunkHeader: String,
        sink: MutableMap<SourceFileKey, MutableSet<Int>>,
    ) {
        val match = HUNK_REGEX.find(hunkHeader) ?: return
        val startLine = match.groupValues[1].toInt()
        val lineCount = match.groupValues[2].toIntOrNull() ?: 1
        val key = toSourceFileKey(repoRelativePath)
        val lineSet = sink.computeIfAbsent(key) { mutableSetOf() }
        if (lineCount == 0) {
            if (startLine > 0) lineSet.add(startLine)
        } else {
            for (lineNum in startLine until startLine + lineCount) {
                lineSet.add(lineNum)
            }
        }
    }

    internal fun toSourceFileKey(repoRelativePath: String): SourceFileKey {
        val normalized = repoRelativePath.replace('\\', '/')
        val segments = normalized.split('/')
        val module = if (segments.size >= MIN_MODULE_PATH_SEGMENTS && segments[0] in MODULE_ROOTS) {
            ":${segments[0]}:${segments[1]}"
        } else {
            null
        }
        return SourceFileKey(module = module, fileName = segments.last())
    }

    private class DiffParseState {
        var currentPath: String? = null
        val changedLinesBySource = linkedMapOf<SourceFileKey, MutableSet<Int>>()
        val fallbackFiles = mutableListOf<String>()
        val updatedDeps = linkedSetOf<String>()
    }

    companion object {
        private const val DIFF_HEADER_PREFIX = "diff --git "
        private const val TARGET_FILE_PREFIX = "+++ b/"
        private const val DEV_NULL_TARGET = "+++ /dev/null"
        private const val HUNK_PREFIX = "@@ "
        private const val LOCKFILE_NAME = "gradle.lockfile"
        private const val MIN_MODULE_PATH_SEGMENTS = 3
        private val MODULE_ROOTS = setOf("libs", "services")
        private val HUNK_REGEX = Regex("""@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@""")
        private val LOCK_ENTRY_REGEX = Regex("""^\+([a-zA-Z0-9._-]+:[a-zA-Z0-9._-]+:[^=\s]+)=.*""")
    }
}
