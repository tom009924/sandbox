package com.example.deadcode.classfile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.classfile.Annotation
import java.lang.classfile.ClassBuilder
import java.lang.classfile.ClassFile
import java.lang.classfile.MethodSignature
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute
import java.lang.classfile.attribute.SignatureAttribute
import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc
import java.lang.reflect.AccessFlag

class ClassFileDeadCodeAnalyzerTest {
    private val analyzer = ClassFileDeadCodeAnalyzer()

    private fun buildClass(internalName: String, spec: ClassBuilder.() -> Unit): ByteArray =
        ClassFile.of().build(ClassDesc.ofInternalName(internalName)) { it.spec() }

    private fun annos(vararg descriptors: String): RuntimeVisibleAnnotationsAttribute =
        RuntimeVisibleAnnotationsAttribute.of(descriptors.map { Annotation.of(ClassDesc.ofDescriptor(it)) })

    @Test
    fun `detects unreferenced method and keeps called method`() {
        val app = buildClass("com/example/App") {
            withMethodBody(
                "main",
                MethodTypeDesc.ofDescriptor("([Ljava/lang/String;)V"),
                ClassFile.ACC_PUBLIC or ClassFile.ACC_STATIC,
            ) { code ->
                code.aconst_null()
                    .invokevirtual(ClassDesc.ofInternalName("com/example/Helper"), "used", MethodTypeDesc.ofDescriptor("()V"))
                    .return_()
            }
        }
        val helper = buildClass("com/example/Helper") {
            withMethodBody("used", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
            withMethodBody("unused", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
        }

        val report = analyzer.analyze(listOf(ClassInput(":app", app), ClassInput(":app", helper)))

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(listOf("method:[:app] com.example.Helper.unused()V"), report.deadMethods)
    }

    @Test
    fun `treats overriding method as referenced when called via interface`() {
        val caller = buildClass("com/example/Caller") {
            with(annos("Lorg/springframework/web/bind/annotation/RestController;"))
            withMethod("handle", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { mb ->
                mb.with(annos("Lorg/springframework/web/bind/annotation/GetMapping;"))
                mb.withCode { code ->
                    code.aconst_null()
                        .invokeinterface(ClassDesc.ofInternalName("com/example/Repo"), "save", MethodTypeDesc.ofDescriptor("()V"))
                        .return_()
                }
            }
        }
        val repo = buildClass("com/example/Repo") {
            withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT)
            withMethod("save", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC or ClassFile.ACC_ABSTRACT) {}
        }
        val impl = buildClass("com/example/RepoImpl") {
            withInterfaceSymbols(ClassDesc.ofInternalName("com/example/Repo"))
            with(annos("Lorg/springframework/stereotype/Repository;"))
            withMethodBody("save", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
            withMethodBody("unusedExtra", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
        }

        val report = analyzer.analyze(listOf(ClassInput(":svc", caller), ClassInput(":svc", repo), ClassInput(":svc", impl)))

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(listOf("method:[:svc] com.example.RepoImpl.unusedExtra()V"), report.deadMethods)
    }

    @Test
    fun `detects uninjected Spring Service bean`() {
        val deadBean = buildClass("com/example/DeadService") {
            with(annos("Lorg/springframework/stereotype/Service;"))
            withMethodBody("work", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
        }

        val report = analyzer.analyze(listOf(ClassInput(":svc", deadBean)))

        assertEquals(listOf("class:[:svc] com.example.DeadService [unused bean]"), report.deadClasses)
        assertEquals(emptyList<String>(), report.deadMethods)
    }

    @Test
    fun `keeps Component bean alive when injected via generic List parameter`() {
        val controller = buildClass("com/example/MyController") {
            with(annos("Lorg/springframework/web/bind/annotation/RestController;"))
            withMethod("<init>", MethodTypeDesc.ofDescriptor("(Ljava/util/List;)V"), ClassFile.ACC_PUBLIC) { mb ->
                mb.with(SignatureAttribute.of(MethodSignature.parseFrom("(Ljava/util/List<Lcom/example/Handler;>;)V")))
                mb.withCode { it.return_() }
            }
        }
        val handlerIface = buildClass("com/example/Handler") {
            withFlags(AccessFlag.PUBLIC, AccessFlag.INTERFACE, AccessFlag.ABSTRACT)
        }
        val handlerImpl = buildClass("com/example/MyHandler") {
            withInterfaceSymbols(ClassDesc.ofInternalName("com/example/Handler"))
            with(annos("Lorg/springframework/stereotype/Component;"))
        }

        val report = analyzer.analyze(
            listOf(ClassInput(":svc", controller), ClassInput(":svc", handlerIface), ClassInput(":svc", handlerImpl)),
        )

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(emptyList<String>(), report.deadMethods)
    }

    @Test
    fun `detects unused Bean returning local type and keeps external Bean`() {
        val unusedType = buildClass("com/example/UnusedLocal") {}
        val config = buildClass("com/example/AppConfig") {
            with(annos("Lorg/springframework/context/annotation/Configuration;"))
            withMethod("unusedLocal", MethodTypeDesc.ofDescriptor("()Lcom/example/UnusedLocal;"), ClassFile.ACC_PUBLIC) { mb ->
                mb.with(annos("Lorg/springframework/context/annotation/Bean;"))
                mb.withCode { it.aconst_null().areturn() }
            }
            withMethod("externalBean", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC) { mb ->
                mb.with(annos("Lorg/springframework/context/annotation/Bean;"))
                mb.withCode { it.aconst_null().areturn() }
            }
        }

        val report = analyzer.analyze(listOf(ClassInput(":svc", unusedType), ClassInput(":svc", config)))

        assertEquals(listOf("class:[:svc] com.example.UnusedLocal"), report.deadClasses)
        assertEquals(
            listOf("method:[:svc] com.example.AppConfig.unusedLocal()Lcom/example/UnusedLocal; [unused @Bean]"),
            report.deadMethods,
        )
    }

    @Test
    fun `ignores Kotlin data class boilerplate, Table setters, and generated packages`() {
        val controller = buildClass("com/example/C") {
            with(annos("Lorg/springframework/web/bind/annotation/RestController;"))
            withMethod("get", MethodTypeDesc.ofDescriptor("()Lcom/example/Dto;"), ClassFile.ACC_PUBLIC) { mb ->
                mb.with(annos("Lorg/springframework/web/bind/annotation/GetMapping;"))
                mb.withCode { it.aconst_null().areturn() }
            }
        }
        val dto = buildClass("com/example/Dto") {
            withMethodBody("copy", MethodTypeDesc.ofDescriptor("()Lcom/example/Dto;"), ClassFile.ACC_PUBLIC) { it.aconst_null().areturn() }
            withMethodBody("component1", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC) { it.aconst_null().areturn() }
            withMethodBody("getName", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC) { it.aconst_null().areturn() }
            withMethodBody("foo\$default", MethodTypeDesc.ofDescriptor("()V"), ClassFile.ACC_PUBLIC) { it.return_() }
        }
        val entity = buildClass("com/example/Entity") {
            with(annos("Lcom/google/cloud/spring/data/spanner/core/mapping/Table;"))
            withMethodBody("setId", MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V"), ClassFile.ACC_PUBLIC) { it.return_() }
            withMethodBody("getId", MethodTypeDesc.ofDescriptor("()Ljava/lang/String;"), ClassFile.ACC_PUBLIC) { it.aconst_null().areturn() }
        }
        val generated = buildClass("com/example/gateway/presentation/model/GeneratedModel") {
            withMethodBody("forValue", MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V"), ClassFile.ACC_PUBLIC) { it.return_() }
        }

        val report = analyzer.analyze(
            listOf(ClassInput(":svc", controller), ClassInput(":svc", dto), ClassInput(":svc", entity), ClassInput(":svc", generated)),
        )

        assertTrue(report.findings.isEmpty(), "Expected no findings but got: ${report.findings}")
    }
}
