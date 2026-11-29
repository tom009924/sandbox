package com.example.impact

import org.objectweb.asm.Opcodes

class ImpactRules(
    val restAnnotations: Set<String> = DEFAULT_REST_ANNOTATIONS,
    val asyncAnnotations: Set<String> = DEFAULT_ASYNC_ANNOTATIONS,
    val openApiInterfacePrefix: String = DEFAULT_OPENAPI_INTERFACE_PREFIX,
    val globalFallbackPatterns: List<String> = DEFAULT_GLOBAL_FALLBACK_PATTERNS,
) {
    fun isGrpcServiceSupertype(superName: String?): Boolean =
        superName?.endsWith(GRPC_IMPL_BASE_SUFFIX) == true

    fun isOpenApiControllerInterface(interfaces: Array<out String>?): Boolean =
        interfaces.orEmpty().any { it.startsWith(openApiInterfacePrefix) }

    fun isGlobalFallbackFile(repoRelativePath: String): Boolean =
        globalFallbackPatterns.any { pattern ->
            repoRelativePath.endsWith(pattern) || repoRelativePath.contains(pattern)
        }

    fun inferInheritedEndpointKind(
        isGrpcImpl: Boolean,
        isOpenApiImpl: Boolean,
        access: Int,
        methodName: String,
        isTest: Boolean,
    ): EndpointKind? {
        if (!isEndpointCandidate(access, methodName, isTest)) {
            return null
        }
        return when {
            isGrpcImpl -> EndpointKind.GRPC
            isOpenApiImpl -> EndpointKind.REST
            else -> null
        }
    }

    private fun isEndpointCandidate(access: Int, methodName: String, isTest: Boolean): Boolean {
        val isPublicNonSynthetic = (access and Opcodes.ACC_PUBLIC) != 0 &&
            (access and (Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE)) == 0
        return !isTest && isPublicNonSynthetic && !isInitializer(methodName)
    }

    fun inferAnnotationEndpointKind(annotationDescriptor: String): EndpointKind? =
        when (annotationDescriptor) {
            in restAnnotations -> EndpointKind.REST
            in asyncAnnotations -> EndpointKind.SCHEDULED_OR_EVENT
            else -> null
        }

    fun isInitializer(methodName: String): Boolean =
        methodName in INITIALIZER_METHODS

    companion object {
        const val OBJECT_INTERNAL_NAME = "java/lang/Object"
        const val LAMBDA_MARKER = "\$lambda\$"
        const val SERVICE_MODULE_PREFIX = ":services:"
        private const val GRPC_IMPL_BASE_SUFFIX = "ImplBase"

        private val INITIALIZER_METHODS = setOf("<init>", "<clinit>")

        val DEFAULT_REST_ANNOTATIONS = setOf(
            "Lorg/springframework/web/bind/annotation/RequestMapping;",
            "Lorg/springframework/web/bind/annotation/GetMapping;",
            "Lorg/springframework/web/bind/annotation/PostMapping;",
            "Lorg/springframework/web/bind/annotation/PutMapping;",
            "Lorg/springframework/web/bind/annotation/PatchMapping;",
            "Lorg/springframework/web/bind/annotation/DeleteMapping;",
        )

        val DEFAULT_ASYNC_ANNOTATIONS = setOf(
            "Lorg/springframework/scheduling/annotation/Scheduled;",
            "Lorg/springframework/context/event/EventListener;",
        )

        const val DEFAULT_OPENAPI_INTERFACE_PREFIX = "com/example/gateway/presentation/api/"

        val DEFAULT_GLOBAL_FALLBACK_PATTERNS = listOf(
            "application.yml",
            "application.yaml",
            "application.properties",
            "build.gradle.kts",
            "libs.versions.toml",
            "settings.gradle.kts",
            ".proto",
            ".sql",
            "docs/openapi.yaml",
            "docs/asyncapi.yaml",
        )

        val DEFAULT = ImpactRules()
    }
}
