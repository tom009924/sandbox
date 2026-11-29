package com.example.impact

import com.example.impact.ImpactBytecodeFixtures.addField
import com.example.impact.ImpactBytecodeFixtures.addMethod
import com.example.impact.ImpactBytecodeFixtures.atLine
import com.example.impact.ImpactBytecodeFixtures.buildClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File

class AsmImpactAnalyzerTest {
    private val analyzer = AsmImpactAnalyzer()

    @Test
    fun `traces changed lines in overriding implementation to endpoints and tests without cross-module collision`() {
        val inputs = buildPolymorphicServiceFixture()
        val request = ImpactRequest(
            diffChanges = GitDiffChanges(
                changedLinesBySource = mapOf(
                    SourceFileKey(":services:todo-service", "Adapter.kt") to setOf(LINE_CHANGED),
                ),
            ),
        )
        val report = analyzer.analyze(inputs = inputs, request = request)

        assertEquals(listOf(":services:api-gateway", ":services:todo-service"), report.impactedServices)
        assertEquals(
            listOf(
                ImpactedEndpoint(
                    ":services:api-gateway",
                    EndpointKind.REST,
                    MethodId("com/example/gateway/TodoController", "postTodo", "()V"),
                ),
                ImpactedEndpoint(
                    ":services:todo-service",
                    EndpointKind.GRPC,
                    MethodId("com/example/todo/TodoGrpc", "createTodo", "()V"),
                ),
            ),
            report.impactedEndpoints,
        )
        assertEquals(
            listOf(ImpactedTestClass(":services:todo-service", "com.example.todo.TodoServiceTest")),
            report.impactedTests,
        )
    }

    private fun buildPolymorphicServiceFixture(): List<ClassFileInput> {
        val repoIface = buildClass(
            ClassSpec(
                name = "com/example/todo/Repo",
                access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT,
            ),
        ) {
            addMethod(MethodSpec("save", access = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT))
        }
        val todoAdapter = buildClass(
            ClassSpec(
                name = "com/example/todo/Adapter",
                sourceFile = "Adapter.kt",
                interfaces = listOf("com/example/todo/Repo"),
            ),
        ) {
            addMethod("save") {
                atLine(LINE_SAVE_START)
                visitInsn(Opcodes.NOP)
                atLine(LINE_SAVE_END)
            }
        }
        val identitySameFileName = buildClass(ClassSpec("com/example/identity/Adapter", sourceFile = "Adapter.kt")) {
            addMethod("save") { atLine(LINE_SAVE_START) }
        }
        val grpcEndpoint = buildClass(
            ClassSpec(name = "com/example/todo/TodoGrpc", superName = "com/example/proto/TodoServiceImplBase"),
        ) {
            addMethod("createTodo") {
                visitMethodInsn(Opcodes.INVOKEINTERFACE, "com/example/todo/Repo", "save", "()V", true)
            }
        }
        val restEndpoint = buildClass(
            ClassSpec(
                name = "com/example/gateway/TodoController",
                interfaces = listOf("com/example/gateway/presentation/api/TodoApi"),
            ),
        ) {
            addMethod("postTodo") {
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/todo/TodoGrpc", "createTodo", "()V", false)
            }
        }
        val todoTest = buildClass("com/example/todo/TodoServiceTest\$Nested") {
            addMethod("verifiesSave") {
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/todo/Adapter", "save", "()V", false)
            }
        }
        return listOf(
            ClassFileInput(":services:todo-service", false, repoIface),
            ClassFileInput(":services:todo-service", false, todoAdapter),
            ClassFileInput(":services:identity-service", false, identitySameFileName),
            ClassFileInput(":services:todo-service", false, grpcEndpoint),
            ClassFileInput(":services:api-gateway", false, restEndpoint),
            ClassFileInput(":services:todo-service", true, todoTest),
        )
    }

    @Test
    fun `propagates target pattern through Kotlin synthetic lambda and scheduled or REST annotations`() {
        val bsm = Handle(
            Opcodes.H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory",
            "metafactory",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;",
            false,
        )
        val helper = buildClass("com/example/lib/Helper") {
            addMethod("compute")
        }
        val scheduler = buildClass("com/example/svc/JobRunner") {
            addMethod(
                name = "runJob",
                annotations = listOf("Lorg/springframework/scheduling/annotation/Scheduled;"),
            ) {
                val lambdaHandle = Handle(
                    Opcodes.H_INVOKESTATIC,
                    "com/example/svc/JobRunner",
                    "runJob\$lambda\$0",
                    "()V",
                    false,
                )
                visitInvokeDynamicInsn("run", "()Ljava/lang/Runnable;", bsm, lambdaHandle)
            }
            addMethod(
                MethodSpec(
                    name = "runJob\$lambda\$0",
                    access = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
                ),
            ) {
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/lib/Helper", "compute", "()V", false)
            }
        }

        val report = analyzer.analyze(
            inputs = listOf(
                ClassFileInput(":libs:common", false, helper),
                ClassFileInput(":services:worker", false, scheduler),
            ),
            request = ImpactRequest(targetPatterns = listOf("Helper.compute")),
        )

        assertEquals(listOf(":services:worker"), report.impactedServices)
        assertEquals(
            listOf(
                ImpactedEndpoint(
                    ":services:worker",
                    EndpointKind.SCHEDULED_OR_EVENT,
                    MethodId("com/example/svc/JobRunner", "runJob", "()V"),
                ),
            ),
            report.impactedEndpoints,
        )
    }

    @Test
    fun `detects third-party dependency callers across instructions, fields, descriptors, and try-catch`() {
        val depArtifact = DependencyArtifact(
            coordinate = "io.jwt:jwt-api:1.0.0",
            jarFile = File("jwt-api-1.0.0.jar"),
            classNames = setOf("io/jwt/Jwts", "io/jwt/JwtException", "io/jwt/Claims", "io/jwt/Secured"),
            hasSpringAutoConfig = false,
            hasSpiServices = false,
        )
        val tokenService = buildClass(
            ClassSpec("com/example/auth/TokenService", annotations = listOf("Lio/jwt/Secured;")),
        ) {
            addField("cachedClaims", "[Lio/jwt/Claims;")
            addMethod(
                MethodSpec(
                    name = "verify",
                    annotations = listOf("Lorg/springframework/web/bind/annotation/GetMapping;"),
                    exceptions = listOf("io/jwt/JwtException"),
                ),
            ) {
                val start = Label()
                val end = Label()
                val handler = Label()
                visitTryCatchBlock(start, end, handler, "io/jwt/JwtException")
                visitTryCatchBlock(start, end, handler, null)
                visitLabel(start)
                visitLdcInsn(Type.getType("Lio/jwt/Claims;"))
                visitInsn(Opcodes.POP)
                visitFieldInsn(Opcodes.GETSTATIC, "io/jwt/Jwts", "DEFAULT", "Lio/jwt/Claims;")
                visitInsn(Opcodes.POP)
                visitTypeInsn(Opcodes.NEW, "io/jwt/Jwts")
                visitInsn(Opcodes.POP)
                visitTypeInsn(Opcodes.ANEWARRAY, "[Lio/jwt/Claims;")
                visitInsn(Opcodes.POP)
                visitMethodInsn(Opcodes.INVOKESTATIC, "io/jwt/Jwts", "parse", "()V", false)
                visitLabel(end)
                visitLabel(handler)
            }
        }

        val report = analyzer.analyze(
            inputs = listOf(ClassFileInput(":services:identity-service", false, tokenService)),
            request = ImpactRequest(dependencies = listOf(depArtifact)),
        )

        assertEquals(1, report.dependencies.size)
        assertEquals(1, report.dependencies.single().directCallerCount)
        assertEquals(listOf(":services:identity-service"), report.impactedServices)
        assertEquals(1, report.impactedEndpoints.size)
    }

    @Test
    fun `ClassFileInput, MethodId, and MethodMetadata handle edge cases`() {
        val a = ClassFileInput(":svc", false, byteArrayOf(1, 2))
        val b = ClassFileInput(":svc", false, byteArrayOf(1, 2))
        val diffMod = ClassFileInput(":other", false, byteArrayOf(1, 2))
        val diffTest = ClassFileInput(":svc", true, byteArrayOf(1, 2))
        val diffBytes = ClassFileInput(":svc", false, byteArrayOf(1, 9))

        assertEquals(a, a)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, diffMod)
        assertNotEquals(a, diffTest)
        assertNotEquals(a, diffBytes)
        assertNotEquals(a, "other")
        assertEquals("ClassFileInput(module=:svc, isTest=false, size=2)", a.toString())

        val method = MethodId("com/example/Foo", "bar", "(I)V")
        assertEquals("com.example.Foo.bar()", method.shortLabel())
        assertEquals("com.example.Foo.bar(I)V", method.toString())

        val noLineMeta = MethodMetadata(method, ":svc", false, "Foo.kt", Int.MAX_VALUE, Int.MIN_VALUE, null)
        val rangedMeta = MethodMetadata(method, ":svc", false, "Foo.kt", LINE_SAVE_START, LINE_SAVE_END, null)
        assertEquals(false, noLineMeta.containsChangedLines(setOf(LINE_CHANGED)))
        assertEquals(false, rangedMeta.containsChangedLines(setOf(1)))
    }

    companion object {
        private const val LINE_SAVE_START = 20
        private const val LINE_CHANGED = 22
        private const val LINE_SAVE_END = 25
    }
}
