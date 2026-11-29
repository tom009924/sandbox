package com.example.deadcode.asm

import com.example.deadcode.asm.BytecodeTestFixtures.addField
import com.example.deadcode.asm.BytecodeTestFixtures.addMethod
import com.example.deadcode.asm.BytecodeTestFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

class AsmDeadCodeAnalyzerTest {
    private val analyzer = AsmDeadCodeAnalyzer()

    @Test
    fun `detects unreferenced method and keeps called method`() {
        val app = buildClass("com/example/App") {
            addMethod(
                MethodSpec("main", "([Ljava/lang/String;)V", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC),
            ) {
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/Helper", "used", "()V", false)
            }
        }
        val helper = buildClass("com/example/Helper") {
            addMethod("used")
            addMethod("unused")
        }

        val report = analyzer.analyze(listOf(ClassInput(":app", app), ClassInput(":app", helper)))

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(listOf("method:[:app] com.example.Helper.unused()V"), report.deadMethods)
    }

    @Test
    fun `treats overriding method as referenced when called via interface`() {
        val caller = buildClass(
            name = "com/example/Caller",
            annotations = listOf("Lorg/springframework/web/bind/annotation/RestController;"),
        ) {
            addMethod("handle", annotations = listOf("Lorg/springframework/web/bind/annotation/GetMapping;")) {
                visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/example/Repo", "save", "()V", true)
            }
        }
        val repo = buildClass(
            name = "com/example/Repo",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
        ) {
            addMethod(MethodSpec("save", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT))
        }
        val impl = buildClass(
            ClassSpec(
                name = "com/example/RepoImpl",
                interfaces = listOf("com/example/Repo"),
                annotations = listOf("Lorg/springframework/stereotype/Repository;"),
            ),
        ) {
            addMethod("save")
            addMethod("unusedExtra")
        }

        val report = analyzer.analyze(
            listOf(ClassInput(":svc", caller), ClassInput(":svc", repo), ClassInput(":svc", impl)),
        )

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(listOf("method:[:svc] com.example.RepoImpl.unusedExtra()V"), report.deadMethods)
    }

    @Test
    fun `detects uninjected Spring Service bean`() {
        val deadBean = buildClass(
            name = "com/example/DeadService",
            annotations = listOf("Lorg/springframework/stereotype/Service;"),
        ) {
            addMethod("work")
        }

        val report = analyzer.analyze(listOf(ClassInput(":svc", deadBean)))

        assertEquals(listOf("class:[:svc] com.example.DeadService [unused bean]"), report.deadClasses)
        assertEquals(emptyList<String>(), report.deadMethods)
    }

    @Test
    fun `keeps Component bean alive when injected via generic List parameter`() {
        val controller = buildClass(
            name = "com/example/MyController",
            annotations = listOf("Lorg/springframework/web/bind/annotation/RestController;"),
        ) {
            addMethod(
                MethodSpec(
                    name = "<init>",
                    desc = "(Ljava/util/List;)V",
                    signature = "(Ljava/util/List<Lcom/example/Handler;>;)V",
                ),
            )
        }
        val handlerIface = buildClass(
            name = "com/example/Handler",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
        )
        val handlerImpl = buildClass(
            ClassSpec(
                name = "com/example/MyHandler",
                interfaces = listOf("com/example/Handler"),
                annotations = listOf("Lorg/springframework/stereotype/Component;"),
            ),
        )

        val report = analyzer.analyze(
            listOf(
                ClassInput(":svc", controller),
                ClassInput(":svc", handlerIface),
                ClassInput(":svc", handlerImpl),
            ),
        )

        assertEquals(emptyList<String>(), report.deadClasses)
        assertEquals(emptyList<String>(), report.deadMethods)
    }

    @Test
    fun `detects unused Bean returning local type and keeps Bean returning external or referenced type`() {
        val unusedType = buildClass("com/example/UnusedLocal")
        val usedIface = buildClass(
            name = "com/example/UsedPort",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
        )
        val usedImpl = buildClass(ClassSpec("com/example/UsedPortImpl", interfaces = listOf("com/example/UsedPort")))
        val controller = buildClass(
            name = "com/example/PortConsumer",
            annotations = listOf("Lorg/springframework/web/bind/annotation/RestController;"),
        ) {
            addField("port", "Lcom/example/UsedPort;")
        }
        val config = buildClass(
            name = "com/example/AppConfig",
            annotations = listOf("Lorg/springframework/context/annotation/Configuration;"),
        ) {
            addMethod(
                name = "unusedLocal",
                desc = "()Lcom/example/UnusedLocal;",
                annotations = listOf("Lorg/springframework/context/annotation/Bean;"),
            )
            addMethod(
                name = "usedViaSupertype",
                desc = "()Lcom/example/UsedPortImpl;",
                annotations = listOf("Lorg/springframework/context/annotation/Bean;"),
            )
            addMethod(
                name = "externalBean",
                desc = "()Ljava/lang/String;",
                annotations = listOf("Lorg/springframework/context/annotation/Bean;"),
            )
        }

        val report = analyzer.analyze(
            listOf(
                ClassInput(":svc", unusedType),
                ClassInput(":svc", usedIface),
                ClassInput(":svc", usedImpl),
                ClassInput(":svc", controller),
                ClassInput(":svc", config),
            ),
        )

        assertEquals(listOf("class:[:svc] com.example.UnusedLocal"), report.deadClasses)
        assertEquals(
            listOf("method:[:svc] com.example.AppConfig.unusedLocal()Lcom/example/UnusedLocal; [unused @Bean]"),
            report.deadMethods,
        )
    }

    @Test
    fun `ignores Kotlin data class boilerplate, Table setters, enums, and generated packages`() {
        val controller = buildClass(
            name = "com/example/C",
            annotations = listOf("Lorg/springframework/web/bind/annotation/RestController;"),
        ) {
            addMethod(
                name = "get",
                desc = "()Lcom/example/Dto;",
                annotations = listOf("Lorg/springframework/web/bind/annotation/GetMapping;"),
            )
            addField("status", "Lcom/example/Status;")
        }
        val dto = buildClass("com/example/Dto") {
            addMethod("copy", "()Lcom/example/Dto;")
            addMethod("component1", "()Ljava/lang/String;")
            addMethod("getName", "()Ljava/lang/String;")
            addMethod("isActive", "()Z")
            addMethod("foo\$default", "()V")
        }
        val entity = buildClass(
            name = "com/example/Entity",
            annotations = listOf("Lcom/google/cloud/spring/data/spanner/core/mapping/Table;"),
        ) {
            addMethod("setId", "(Ljava/lang/String;)V")
            addMethod("getId", "()Ljava/lang/String;")
        }
        val staticFlag = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC
        val statusEnum = buildClass("com/example/Status", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ENUM) {
            addMethod(MethodSpec("values", "()[Lcom/example/Status;", staticFlag))
            addMethod(MethodSpec("valueOf", "(Ljava/lang/String;)Lcom/example/Status;", staticFlag))
            addMethod(MethodSpec("getEntries", "()Ljava/util/List;", staticFlag))
        }
        val generated = buildClass("com/example/gateway/presentation/model/GeneratedModel") {
            addMethod("forValue", "(Ljava/lang/String;)V")
        }
        val facadeKt = buildClass("com/example/EmptyFacadeKt") {
            addMethod(MethodSpec("<clinit>", "()V", Opcodes.ACC_STATIC))
        }

        val report = analyzer.analyze(
            listOf(
                ClassInput(":svc", controller),
                ClassInput(":svc", dto),
                ClassInput(":svc", entity),
                ClassInput(":svc", statusEnum),
                ClassInput(":svc", generated),
                ClassInput(":svc", facadeKt),
            ),
        )

        assertTrue(report.findings.isEmpty(), "Expected no findings but got: ${report.findings}")
    }

    @Test
    fun `tracks enum, class, and nested annotation references on fields`() {
        val controller = buildClass(
            name = "com/example/AnnotatedController",
            annotations = listOf("Lorg/springframework/web/bind/annotation/RestController;"),
        ) {
            addField("config", "Ljava/lang/String;") {
                val av = visitAnnotation("Lcom/example/Meta;", true)
                av.visitEnum("mode", "Lcom/example/Mode;", "FAST")
                av.visit("target", Type.getType("Lcom/example/AttrTarget;"))
                av.visitAnnotation("nested", "Lcom/example/NestedAnno;").visitEnd()
                av.visitArray("items").visitEnd()
                av.visitEnd()
            }
        }
        val modeEnum = buildClass("com/example/Mode", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ENUM)
        val attrTarget = buildClass("com/example/AttrTarget")
        val nestedAnno = buildClass(
            name = "com/example/NestedAnno",
            access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ANNOTATION or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
        )

        val report = analyzer.analyze(
            listOf(
                ClassInput(":svc", controller),
                ClassInput(":svc", modeEnum),
                ClassInput(":svc", attrTarget),
                ClassInput(":svc", nestedAnno),
            ),
        )

        assertTrue(report.findings.isEmpty(), "Expected no findings but got: ${report.findings}")
    }

    @Test
    fun `tracks invokedynamic handles, type instructions, class literals, and framework supertypes`() {
        val bsm = Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory",
            "metafactory",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;",
            false,
        )
        val targetHandle = Handle(Opcodes.H_INVOKESTATIC, "com/example/LambdaTarget", "invoke", "()V", false)

        val grpcService = buildClass(ClassSpec("com/example/GrpcSvc", superName = "com/example/ProtoServiceImplBase")) {
            addMethod("rpcMethod") {
                visitInvokeDynamicInsn(
                    "run",
                    "()Ljava/lang/Runnable;",
                    bsm,
                    Type.getMethodType("()V"),
                    targetHandle,
                    Type.getMethodType("()V"),
                )
                visitTypeInsn(Opcodes.ANEWARRAY, "[Lcom/example/ArrayElem;")
                visitTypeInsn(Opcodes.NEW, "com/example/Constructed")
                visitLdcInsn(Type.getType("Lcom/example/LiteralRef;"))
                visitFieldInsn(Opcodes.GETSTATIC, "com/example/ConstHolder", "VAL", "Ljava/lang/String;")
            }
        }
        val lambdaTarget = buildClass("com/example/LambdaTarget") {
            addMethod(MethodSpec("invoke", "()V", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC))
        }
        val arrayElem = buildClass("com/example/ArrayElem")
        val constructed = buildClass("com/example/Constructed")
        val literalRef = buildClass("com/example/LiteralRef")
        val constHolder = buildClass("com/example/ConstHolder")
        val protoClass = buildClass("com/example/AnyProtoClass") {
            addMethod("unusedProtoMethod")
        }

        val report = analyzer.analyze(
            listOf(
                ClassInput(":svc", grpcService),
                ClassInput(":svc", lambdaTarget),
                ClassInput(":svc", arrayElem),
                ClassInput(":svc", constructed),
                ClassInput(":svc", literalRef),
                ClassInput(":svc", constHolder),
                ClassInput(":libs:todo-proto", protoClass),
            ),
        )

        assertTrue(report.findings.isEmpty(), "Expected no findings but got: ${report.findings}")
    }
}
