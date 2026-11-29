package com.example.deadcode.asm

import org.objectweb.asm.Opcodes

internal data class ClassInspectionContext(
    val isEnum: Boolean,
    val isDataClass: Boolean,
    val isTableEntity: Boolean,
)

internal data class DeclaredMethodCandidate(
    val id: MethodId,
    val access: Int,
    val isEntryPoint: Boolean,
)

data class AnnotationRules(
    val tableAnnotation: String = DEFAULT_TABLE_ANNO,
    val beanMethodAnnotation: String = DEFAULT_BEAN_METHOD_ANNO,
    val entryClassAnnotations: Set<String> = DEFAULT_ENTRY_CLASS_ANNOS,
    val diBeanAnnotations: Set<String> = DEFAULT_DI_BEAN_ANNOS,
    val entryMethodAnnotations: Set<String> = DEFAULT_ENTRY_METHOD_ANNOS,
) {
    companion object {
        const val DEFAULT_TABLE_ANNO = "Lcom/google/cloud/spring/data/spanner/core/mapping/Table;"
        const val DEFAULT_BEAN_METHOD_ANNO = "Lorg/springframework/context/annotation/Bean;"

        val DEFAULT_ENTRY_CLASS_ANNOS = setOf(
            "Lorg/springframework/boot/autoconfigure/SpringBootApplication;",
            "Lorg/springframework/stereotype/Controller;",
            "Lorg/springframework/web/bind/annotation/RestController;",
            "Lorg/springframework/web/bind/annotation/ControllerAdvice;",
            "Lorg/springframework/web/bind/annotation/RestControllerAdvice;",
            "Lorg/springframework/context/annotation/Configuration;",
            DEFAULT_TABLE_ANNO,
        )

        val DEFAULT_DI_BEAN_ANNOS = setOf(
            "Lorg/springframework/stereotype/Component;",
            "Lorg/springframework/stereotype/Service;",
            "Lorg/springframework/stereotype/Repository;",
            "Lorg/springframework/boot/context/properties/ConfigurationProperties;",
        )

        val DEFAULT_ENTRY_METHOD_ANNOS = setOf(
            "Lorg/springframework/web/bind/annotation/RequestMapping;",
            "Lorg/springframework/web/bind/annotation/GetMapping;",
            "Lorg/springframework/web/bind/annotation/PostMapping;",
            "Lorg/springframework/web/bind/annotation/PutMapping;",
            "Lorg/springframework/web/bind/annotation/PatchMapping;",
            "Lorg/springframework/web/bind/annotation/DeleteMapping;",
            "Lorg/springframework/web/bind/annotation/ExceptionHandler;",
            "Lorg/springframework/scheduling/annotation/Scheduled;",
            "Lorg/springframework/context/event/EventListener;",
            "Ljakarta/annotation/PostConstruct;",
            "Ljakarta/annotation/PreDestroy;",
        )
    }
}

data class PackagePrefixRules(
    val frameworkPrefixes: List<String> = DEFAULT_FRAMEWORK_PREFIXES,
    val generatedPrefixes: List<String> = DEFAULT_GENERATED_PREFIXES,
) {
    companion object {
        val DEFAULT_FRAMEWORK_PREFIXES = listOf(
            "org/springframework/",
            "io/grpc/",
            "io/opentelemetry/",
            "com/google/cloud/spring/",
            "com/example/gateway/presentation/api/",
        )

        val DEFAULT_GENERATED_PREFIXES = listOf(
            "com/example/identity/proto/",
            "com/example/todo/proto/",
            "com/example/gateway/api/",
            "com/example/gateway/presentation/api/",
            "com/example/gateway/presentation/model/",
            "com/example/todo/domain/decision/generated/",
        )
    }
}

class AnalysisRules(
    val annotations: AnnotationRules = AnnotationRules(),
    val prefixes: PackagePrefixRules = PackagePrefixRules(),
) {
    fun isExternalFrameworkType(internalName: String): Boolean =
        internalName.endsWith("ImplBase") ||
            internalName in CLOSEABLE_TYPES ||
            prefixes.frameworkPrefixes.any(internalName::startsWith)

    fun isSkippedClass(internalName: String, module: String): Boolean =
        module.endsWith("-proto") ||
            prefixes.generatedPrefixes.any(internalName::startsWith) ||
            isCompilerGeneratedClassName(internalName)

    internal fun isSyntheticOnlyFileFacade(
        internalName: String,
        methods: List<DeclaredMethodCandidate>,
    ): Boolean =
        internalName.endsWith("Kt") &&
            methods.none { (it.access and Opcodes.ACC_SYNTHETIC) == 0 && it.id.name != CLASS_INIT_METHOD }

    internal fun isIgnoredMethod(
        candidate: DeclaredMethodCandidate,
        context: ClassInspectionContext,
    ): Boolean =
        isSyntheticAbstractOrEntry(candidate) ||
            isStandardOrGeneratedMethodName(candidate.id.name) ||
            isTypeSpecificBoilerplate(candidate.id.name, context)

    private fun isCompilerGeneratedClassName(internalName: String): Boolean =
        internalName.contains("\$inlined\$") ||
            internalName.contains("\$WhenMappings") ||
            internalName.endsWith("\$DefaultImpls") ||
            isAnonymousInnerClass(internalName)

    private fun isAnonymousInnerClass(internalName: String): Boolean {
        val suffix = internalName.substringAfterLast('$', missingDelimiterValue = "")
        return suffix.isNotEmpty() && suffix.all(Char::isDigit)
    }

    private fun isSyntheticAbstractOrEntry(candidate: DeclaredMethodCandidate): Boolean {
        val ignoredMask = Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE or Opcodes.ACC_ABSTRACT
        return (candidate.access and ignoredMask) != 0 || candidate.isEntryPoint
    }

    private fun isStandardOrGeneratedMethodName(methodName: String): Boolean =
        methodName in STANDARD_IGNORED_METHODS ||
            methodName.contains("\$lambda\$") ||
            methodName.endsWith("\$default") ||
            isComponentDestructuringMethod(methodName)

    private fun isComponentDestructuringMethod(methodName: String): Boolean {
        if (!methodName.startsWith(COMPONENT_METHOD_PREFIX)) return false
        val indexPart = methodName.removePrefix(COMPONENT_METHOD_PREFIX)
        return indexPart.isNotEmpty() && indexPart.all(Char::isDigit)
    }

    private fun isTypeSpecificBoilerplate(
        methodName: String,
        context: ClassInspectionContext,
    ): Boolean {
        val isDataGetter = context.isDataClass && (methodName.startsWith("get") || methodName.startsWith("is"))
        val isEntityAccessor = context.isTableEntity && (methodName.startsWith("get") || methodName.startsWith("set"))
        return (context.isEnum && methodName in ENUM_METHODS) || isDataGetter || isEntityAccessor
    }

    companion object {
        const val MAIN_METHOD = "main"
        const val COPY_METHOD = "copy"
        const val OBJECT_INTERNAL_NAME = "java/lang/Object"
        const val COMPANION_SUFFIX = "\$Companion"

        private const val CLASS_INIT_METHOD = "<clinit>"
        private const val COMPONENT_METHOD_PREFIX = "component"

        private val CLOSEABLE_TYPES = setOf(
            "java/lang/AutoCloseable",
            "java/io/Closeable",
        )

        private val STANDARD_IGNORED_METHODS = setOf(
            "<init>",
            CLASS_INIT_METHOD,
            MAIN_METHOD,
            COPY_METHOD,
            "toString",
            "hashCode",
            "equals",
        )

        private val ENUM_METHODS = setOf("values", "valueOf", "getEntries")

        val DEFAULT = AnalysisRules()
    }
}
