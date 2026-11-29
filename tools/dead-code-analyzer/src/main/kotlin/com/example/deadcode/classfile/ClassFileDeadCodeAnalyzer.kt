package com.example.deadcode.classfile

import java.io.File
import java.lang.classfile.Annotation
import java.lang.classfile.AnnotationValue
import java.lang.classfile.AttributedElement
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.CodeModel
import java.lang.classfile.MethodModel
import java.lang.classfile.constantpool.ClassEntry
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeDynamicInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.classfile.instruction.NewMultiArrayInstruction
import java.lang.classfile.instruction.NewObjectInstruction
import java.lang.classfile.instruction.NewReferenceArrayInstruction
import java.lang.classfile.instruction.TypeCheckInstruction
import java.lang.constant.ClassDesc
import java.lang.constant.DirectMethodHandleDesc
import java.lang.reflect.AccessFlag
import kotlin.system.measureTimeMillis

data class ClassInput(
    val module: String,
    val bytes: ByteArray,
)

data class MethodId(
    val owner: String,
    val name: String,
    val desc: String,
) {
    override fun toString() = "${owner.replace('/', '.')}.$name$desc"
}

data class AnalysisReport(
    val scannedClasses: Int,
    val deadClasses: List<String>,
    val deadMethods: List<String>,
    val elapsedMs: Long,
) {
    val findings: List<String> get() = deadClasses + deadMethods
}

class ClassFileDeadCodeAnalyzer {
    fun discoverProductionClasses(rootDir: File): List<ClassInput> =
        listOf("libs", "services")
            .map { File(rootDir, it) }
            .filter { it.isDirectory }
            .flatMap { group ->
                group.listFiles()?.filter { it.isDirectory }.orEmpty().map { ":${group.name}:${it.name}" to it }
            }
            .flatMap { (mod, dir) ->
                listOf("build/classes/kotlin/main", "build/classes/java/main")
                    .map { File(dir, it) }
                    .filter { it.isDirectory }
                    .flatMap { classDir ->
                        classDir.walkTopDown()
                            .filter { it.isFile && it.extension == "class" }
                            .map { ClassInput(mod, it.readBytes()) }
                            .toList()
                    }
            }

    fun analyze(inputs: List<ClassInput>): AnalysisReport {
        val state = ScanState()
        val elapsedMs = measureTimeMillis {
            val cf = ClassFile.of()
            inputs.forEach { scanClass(cf.parse(it.bytes), it.module, state) }
            propagateDiBeans(state)
            resolveBeanFactories(state)
            propagateSupertypeCalls(state)
        }

        val deadClassMap = state.classModules.filterKeys { cls ->
            cls !in state.skippedClasses &&
                cls !in state.referencedClasses &&
                !cls.endsWith("\$Companion")
        }
        val deadMethodMap = state.declaredMethods.filterKeys { m ->
            m !in state.calledMethods && m.owner !in deadClassMap
        }

        val deadClasses = deadClassMap.entries
            .sortedWith(compareBy({ it.value }, { it.key }))
            .map { (cls, mod) ->
                val tag = if (cls in state.diBeanClasses) " [unused bean]" else ""
                "class:[$mod] ${cls.replace('/', '.')}$tag"
            }

        val deadMethods = deadMethodMap.entries
            .sortedWith(compareBy({ it.value }, { it.key.toString() }))
            .map { (method, mod) ->
                val tag = if (method in state.beanFactoryMethods) " [unused @Bean]" else ""
                "method:[$mod] $method$tag"
            }

        return AnalysisReport(inputs.size, deadClasses, deadMethods, elapsedMs)
    }

    private fun scanClass(model: ClassModel, module: String, state: ScanState) {
        val cls = model.thisClass().asInternalName()
        val isEnum = model.flags().has(AccessFlag.ENUM)
        state.classModules[cls] = module

        val supers = buildList {
            model.superclass().map(ClassEntry::asInternalName).filter { it != "java/lang/Object" }.ifPresent(::add)
            model.interfaces().forEach { add(it.asInternalName()) }
        }
        supers.forEach { sup ->
            state.subtypes.computeIfAbsent(sup) { mutableSetOf() }.add(cls)
            state.supertypes.computeIfAbsent(cls) { mutableSetOf() }.add(sup)
        }

        val isFrameworkSub = supers.any(::isExternalFrameworkType)
        if (isFrameworkSub) state.referencedClasses.add(cls)
        if (isSkippedClass(cls, module)) state.skippedClasses.add(cls)

        var isTable = false
        for (anno in readAnnotations(model)) {
            val desc = anno.className().stringValue()
            addDescriptorTypes(desc, state.referencedClasses)
            if (desc in ENTRY_CLASS_ANNOS) state.referencedClasses.add(cls)
            if (desc in DI_BEAN_ANNOS) state.diBeanClasses.add(cls)
            if (desc == TABLE_ANNO) isTable = true
            collectAnnotationValues(anno, state.referencedClasses)
        }

        for (field in model.fields()) {
            addDescriptorTypes(field.fieldType().stringValue(), state.referencedClasses)
            field.findAttribute(Attributes.signature()).ifPresent { sig ->
                addSignatureTypes(sig.signature().stringValue(), state.referencedClasses)
            }
        }

        var isDataClass = false
        val entryMethods = mutableSetOf<MethodId>()
        val methods = model.methods()

        for (method in methods) {
            val name = method.methodName().stringValue()
            val desc = method.methodType().stringValue()
            val id = MethodId(cls, name, desc)
            if (name == "main") state.referencedClasses.add(cls)
            if (name == "copy") isDataClass = true

            val mtd = method.methodTypeSymbol()
            mtd.parameterList().forEach { addClassDesc(it, state.referencedClasses) }
            method.findAttribute(Attributes.exceptions()).ifPresent { ex ->
                ex.exceptions().forEach { state.referencedClasses.add(it.asInternalName()) }
            }

            var isBeanMethod = false
            for (anno in readAnnotations(method)) {
                val aDesc = anno.className().stringValue()
                addDescriptorTypes(aDesc, state.referencedClasses)
                if (aDesc in ENTRY_METHOD_ANNOS) {
                    entryMethods.add(id)
                    state.referencedClasses.add(cls)
                }
                if (aDesc == BEAN_METHOD_ANNO) isBeanMethod = true
                collectAnnotationValues(anno, state.referencedClasses)
            }

            if (isBeanMethod) {
                state.beanFactoryMethods[id] = internalNameOf(mtd.returnType())
            } else {
                addClassDesc(mtd.returnType(), state.referencedClasses)
                method.findAttribute(Attributes.signature()).ifPresent { sig ->
                    addSignatureTypes(sig.signature().stringValue(), state.referencedClasses)
                }
            }

            method.code().ifPresent { code -> scanCode(cls, code, state) }
        }

        if (cls.endsWith("Kt") && methods.none {
                !it.flags().has(AccessFlag.SYNTHETIC) && it.methodName().stringValue() != "<clinit>"
            }
        ) {
            state.skippedClasses.add(cls)
        }

        if (cls in state.skippedClasses || isFrameworkSub) return

        for (method in methods) {
            val id = MethodId(cls, method.methodName().stringValue(), method.methodType().stringValue())
            if (!isIgnoredMethod(id, method, id in entryMethods, isEnum, isDataClass, isTable)) {
                state.declaredMethods[id] = module
            }
        }
    }

    private fun scanCode(callerClass: String, code: CodeModel, state: ScanState) {
        for (element in code) {
            when (element) {
                is InvokeInstruction -> {
                    state.recordCall(callerClass, element.owner().asInternalName(), element.name().stringValue(), element.type().stringValue())
                    addDescriptorTypes(element.type().stringValue(), state.referencedClasses)
                }
                is FieldInstruction -> {
                    val owner = element.owner().asInternalName()
                    if (owner != callerClass) state.referencedClasses.add(owner)
                    addDescriptorTypes(element.type().stringValue(), state.referencedClasses)
                }
                is TypeCheckInstruction -> addInternalOrArray(element.type().asInternalName(), callerClass, state.referencedClasses)
                is NewObjectInstruction -> {
                    val t = element.className().asInternalName()
                    if (t != callerClass) state.referencedClasses.add(t)
                }
                is NewReferenceArrayInstruction -> addInternalOrArray(element.componentType().asInternalName(), callerClass, state.referencedClasses)
                is NewMultiArrayInstruction -> addInternalOrArray(element.arrayType().asInternalName(), callerClass, state.referencedClasses)
                is ConstantInstruction.LoadConstantInstruction -> {
                    val ce = element.constantEntry()
                    if (ce is ClassEntry) addInternalOrArray(ce.asInternalName(), callerClass, state.referencedClasses)
                }
                is InvokeDynamicInstruction -> {
                    addDescriptorTypes(element.type().stringValue(), state.referencedClasses)
                    for (arg in element.bootstrapArgs()) {
                        when (arg) {
                            is DirectMethodHandleDesc -> internalNameOf(arg.owner())?.let { owner ->
                                state.recordCall(callerClass, owner, arg.methodName(), arg.lookupDescriptor())
                            }
                            is ClassDesc -> addClassDesc(arg, state.referencedClasses)
                            else -> {}
                        }
                    }
                }
                else -> {}
            }
        }
    }

    private fun propagateDiBeans(state: ScanState) {
        val queue = ArrayDeque(state.referencedClasses)
        val seen = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (sub in state.subtypes[cur].orEmpty()) {
                if (sub in state.diBeanClasses && seen.add(sub)) {
                    state.referencedClasses.add(sub)
                    queue.add(sub)
                }
            }
        }
    }

    private fun resolveBeanFactories(state: ScanState) {
        for ((beanMethod, retInternal) in state.beanFactoryMethods) {
            val isExternal = retInternal == null || retInternal !in state.classModules
            val isUsed = isExternal ||
                retInternal in state.referencedClasses ||
                state.supertypes[retInternal].orEmpty().any { it !in state.classModules || it in state.referencedClasses }
            if (isUsed) state.calledMethods.add(beanMethod)
        }
    }

    private fun propagateSupertypeCalls(state: ScanState) {
        for ((owner, sigs) in state.calledSigsByOwner) {
            val queue = ArrayDeque(state.subtypes[owner].orEmpty())
            val seen = mutableSetOf<String>()
            while (queue.isNotEmpty()) {
                val sub = queue.removeFirst()
                if (!seen.add(sub)) continue
                sigs.forEach { sig ->
                    state.calledMethods.add(MethodId(sub, sig.substringBefore('('), "(" + sig.substringAfter('(')))
                }
                queue.addAll(state.subtypes[sub].orEmpty())
            }
        }
    }

    private class ScanState {
        val classModules = linkedMapOf<String, String>()
        val declaredMethods = linkedMapOf<MethodId, String>()
        val referencedClasses = mutableSetOf<String>()
        val calledMethods = mutableSetOf<MethodId>()
        val calledSigsByOwner = mutableMapOf<String, MutableSet<String>>()
        val subtypes = mutableMapOf<String, MutableSet<String>>()
        val supertypes = mutableMapOf<String, MutableSet<String>>()
        val diBeanClasses = mutableSetOf<String>()
        val beanFactoryMethods = mutableMapOf<MethodId, String?>()
        val skippedClasses = mutableSetOf<String>()

        fun recordCall(callerClass: String, owner: String, name: String, desc: String) {
            calledMethods.add(MethodId(owner, name, desc))
            calledSigsByOwner.computeIfAbsent(owner) { mutableSetOf() }.add(name + desc)
            if (owner != callerClass) referencedClasses.add(owner)
        }
    }

    companion object {
        private const val TABLE_ANNO = "Lcom/google/cloud/spring/data/spanner/core/mapping/Table;"
        private const val BEAN_METHOD_ANNO = "Lorg/springframework/context/annotation/Bean;"
        private val SIGNATURE_CLASS_REGEX = Regex("L([^;<]+)")

        private val ENTRY_CLASS_ANNOS = setOf(
            "Lorg/springframework/boot/autoconfigure/SpringBootApplication;",
            "Lorg/springframework/stereotype/Controller;",
            "Lorg/springframework/web/bind/annotation/RestController;",
            "Lorg/springframework/web/bind/annotation/ControllerAdvice;",
            "Lorg/springframework/web/bind/annotation/RestControllerAdvice;",
            "Lorg/springframework/context/annotation/Configuration;",
            TABLE_ANNO,
        )
        private val DI_BEAN_ANNOS = setOf(
            "Lorg/springframework/stereotype/Component;",
            "Lorg/springframework/stereotype/Service;",
            "Lorg/springframework/stereotype/Repository;",
            "Lorg/springframework/boot/context/properties/ConfigurationProperties;",
        )
        private val ENTRY_METHOD_ANNOS = setOf(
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
        private val FRAMEWORK_PREFIXES = listOf(
            "org/springframework/",
            "io/grpc/",
            "io/opentelemetry/",
            "com/google/cloud/spring/",
            "com/example/gateway/presentation/api/",
        )
        private val GENERATED_PREFIXES = listOf(
            "com/example/identity/proto/",
            "com/example/todo/proto/",
            "com/example/gateway/api/",
            "com/example/gateway/presentation/api/",
            "com/example/gateway/presentation/model/",
            "com/example/todo/domain/decision/generated/",
        )
        private val STANDARD_IGNORED_METHODS = setOf("<init>", "<clinit>", "main", "copy", "toString", "hashCode", "equals")
        private val ENUM_METHODS = setOf("values", "valueOf", "getEntries")

        private fun readAnnotations(element: AttributedElement): List<Annotation> = buildList {
            element.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { addAll(it.annotations()) }
            element.findAttribute(Attributes.runtimeInvisibleAnnotations()).ifPresent { addAll(it.annotations()) }
        }

        private fun collectAnnotationValues(anno: Annotation, out: MutableSet<String>) {
            anno.elements().forEach { collectAnnotationValue(it.value(), out) }
        }

        private fun collectAnnotationValue(value: AnnotationValue, out: MutableSet<String>) {
            when (value) {
                is AnnotationValue.OfClass -> addDescriptorTypes(value.className().stringValue(), out)
                is AnnotationValue.OfArray -> value.values().forEach { collectAnnotationValue(it, out) }
                is AnnotationValue.OfAnnotation -> {
                    addDescriptorTypes(value.annotation().className().stringValue(), out)
                    collectAnnotationValues(value.annotation(), out)
                }
                else -> {}
            }
        }

        private fun isExternalFrameworkType(internalName: String): Boolean =
            internalName.endsWith("ImplBase") ||
                internalName == "java/lang/AutoCloseable" ||
                internalName == "java/io/Closeable" ||
                FRAMEWORK_PREFIXES.any(internalName::startsWith)

        private fun isSkippedClass(internalName: String, module: String): Boolean =
            module.endsWith("-proto") ||
                GENERATED_PREFIXES.any(internalName::startsWith) ||
                internalName.contains("\$inlined\$") ||
                internalName.contains("\$WhenMappings") ||
                internalName.endsWith("\$DefaultImpls") ||
                (internalName.contains('$') && internalName.substringAfterLast('$').all(Char::isDigit))

        private fun isIgnoredMethod(
            id: MethodId,
            method: MethodModel,
            isEntry: Boolean,
            isEnum: Boolean,
            isDataClass: Boolean,
            isTable: Boolean,
        ): Boolean {
            if (isEntry ||
                method.flags().has(AccessFlag.SYNTHETIC) ||
                method.flags().has(AccessFlag.BRIDGE) ||
                method.flags().has(AccessFlag.ABSTRACT)
            ) return true
            if (id.name in STANDARD_IGNORED_METHODS) return true
            if (id.name.contains("\$lambda\$") || id.name.endsWith("\$default")) return true
            if (id.name.startsWith("component") && id.name.removePrefix("component").all(Char::isDigit)) return true
            if (isEnum && id.name in ENUM_METHODS) return true
            if (isDataClass && (id.name.startsWith("get") || id.name.startsWith("is"))) return true
            if (isTable && (id.name.startsWith("get") || id.name.startsWith("set"))) return true
            return false
        }

        private fun addInternalOrArray(internalOrArray: String, callerClass: String, out: MutableSet<String>) {
            if (internalOrArray.startsWith("[")) {
                addDescriptorTypes(internalOrArray, out)
            } else if (internalOrArray != callerClass) {
                out.add(internalOrArray)
            }
        }

        private fun addClassDesc(cd: ClassDesc, out: MutableSet<String>) {
            internalNameOf(cd)?.let(out::add)
        }

        private fun internalNameOf(cd: ClassDesc): String? {
            var cur = cd
            while (cur.isArray) cur = cur.componentType()
            if (!cur.isClassOrInterface) return null
            val desc = cur.descriptorString()
            return desc.substring(1, desc.length - 1)
        }

        private fun addDescriptorTypes(desc: String, out: MutableSet<String>) {
            var i = 0
            while (i < desc.length) {
                if (desc[i] == 'L') {
                    val end = desc.indexOf(';', i + 1)
                    if (end > i + 1) {
                        out.add(desc.substring(i + 1, end))
                        i = end + 1
                        continue
                    }
                }
                i++
            }
        }

        private fun addSignatureTypes(signature: String, out: MutableSet<String>) {
            SIGNATURE_CLASS_REGEX.findAll(signature).forEach { out.add(it.groupValues[1]) }
        }
    }
}
