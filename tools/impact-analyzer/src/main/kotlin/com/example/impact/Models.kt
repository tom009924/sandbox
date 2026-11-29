package com.example.impact

import java.io.File

class ClassFileInput(
    val module: String,
    val isTest: Boolean,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ClassFileInput) return false
        return module == other.module &&
            isTest == other.isTest &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = module.hashCode()
        result = HASH_PRIME * result + isTest.hashCode()
        result = HASH_PRIME * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String = "ClassFileInput(module=$module, isTest=$isTest, size=${bytes.size})"

    private companion object {
        const val HASH_PRIME = 31
    }
}

data class MethodSignature(
    val name: String,
    val descriptor: String,
) {
    override fun toString(): String = "$name$descriptor"
}

data class MethodId(
    val owner: String,
    val signature: MethodSignature,
) {
    constructor(owner: String, name: String, desc: String) : this(
        owner = owner,
        signature = MethodSignature(name, desc),
    )

    val name: String
        get() = signature.name

    val desc: String
        get() = signature.descriptor

    fun shortLabel(): String = "${owner.replace('/', '.')}.$name()"

    override fun toString(): String = "${owner.replace('/', '.')}.$signature"
}

enum class EndpointKind(val label: String) {
    REST("REST"),
    GRPC("gRPC"),
    SCHEDULED_OR_EVENT("Scheduled/Event"),
}

data class MethodMetadata(
    val id: MethodId,
    val module: String,
    val isTest: Boolean,
    val sourceFile: String?,
    val minLine: Int,
    val maxLine: Int,
    val endpointKind: EndpointKind?,
) {
    fun containsChangedLines(lines: Set<Int>): Boolean =
        minLine <= maxLine && lines.any { it in minLine..maxLine }
}

data class DependencyArtifact(
    val coordinate: String,
    val jarFile: File,
    val classNames: Set<String>,
    val hasSpringAutoConfig: Boolean,
    val hasSpiServices: Boolean,
)

data class SourceFileKey(
    val module: String?,
    val fileName: String,
) {
    fun matches(methodModule: String, methodSourceFile: String): Boolean =
        (module == null || module == methodModule) && fileName == methodSourceFile
}

data class GitDiffChanges(
    val changedLinesBySource: Map<SourceFileKey, Set<Int>> = emptyMap(),
    val fallbackFiles: List<String> = emptyList(),
    val updatedDependencies: List<String> = emptyList(),
)

data class ImpactRequest(
    val diffChanges: GitDiffChanges = GitDiffChanges(),
    val targetPatterns: List<String> = emptyList(),
    val dependencies: List<DependencyArtifact> = emptyList(),
)

data class ImpactedEndpoint(
    val module: String,
    val kind: EndpointKind,
    val method: MethodId,
)

data class ImpactedTestClass(
    val module: String,
    val className: String,
)

data class CallerReference(
    val module: String?,
    val method: MethodId,
)

data class DependencyImpactSummary(
    val artifact: DependencyArtifact,
    val directCallerCount: Int,
    val sampleCallers: List<CallerReference>,
)

data class ImpactReport(
    val scannedClasses: Int,
    val graphBuildMs: Long,
    val bfsMs: Long,
    val dependencies: List<DependencyImpactSummary>,
    val fallbackFiles: List<String>,
    val impactedServices: List<String>,
    val impactedEndpoints: List<ImpactedEndpoint>,
    val impactedTests: List<ImpactedTestClass>,
) {
    val totalElapsedMs: Long
        get() = graphBuildMs + bfsMs
}
