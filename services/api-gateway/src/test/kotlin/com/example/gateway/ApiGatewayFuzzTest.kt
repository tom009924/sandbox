package com.example.gateway

import com.code_intelligence.jazzer.api.FuzzedDataProvider
import com.code_intelligence.jazzer.junit.FuzzTest
import com.example.gateway.grpc.IdentityGrpcClient
import com.example.gateway.grpc.TodoGrpcClient
import com.example.gateway.security.AdminApiKeyFilter
import com.example.identity.grpc.v1.IdentityServiceGrpc
import com.example.identity.grpc.v1.ListUsersRequest
import com.example.identity.grpc.v1.ListUsersResponse
import com.example.todo.grpc.v1.CreateTodoRequest
import com.example.todo.grpc.v1.ListTodosRequest
import com.example.todo.grpc.v1.ListTodosResponse
import com.example.todo.grpc.v1.TodoMessage
import com.example.todo.grpc.v1.TodoPriority
import com.example.todo.grpc.v1.TodoServiceGrpc
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * In-process microservice-level Jazzer fuzz tests for `api-gateway`.
 *
 * Exercises the full HTTP servlet stack (Security filters -> Jackson deserialization ->
 * Bean Validation -> Controllers -> GatewayExceptionHandler) against lightweight in-process
 * gRPC fakes so coverage-guided fuzzing runs within a single JVM.
 */
@Tag("fuzz")
@SpringBootTest(
    properties = [
        "logging.level.root=ERROR",
        "logging.level.com.example.gateway=ERROR",
    ],
)
@AutoConfigureMockMvc
@Import(ApiGatewayFuzzTest.InProcessFuzzGrpcConfig::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiGatewayFuzzTest(
    @param:Autowired private val mockMvc: MockMvc,
    @param:Autowired private val fuzzGrpcServer: Server,
) {

    private val validJwt: String = createJwt(FAKE_USER_ID, "fuzz-user")

    @AfterAll
    fun tearDown() {
        fuzzGrpcServer.shutdownNow()
    }

    @FuzzTest(maxDuration = "5s")
    fun fuzzJwtAuthorizationHeader(data: FuzzedDataProvider) {
        val headerValue = if (data.consumeBoolean()) {
            "Bearer ${data.consumeRemainingAsString()}"
        } else {
            data.consumeRemainingAsString()
        }

        val status = mockMvc.perform(
            get("/api/todos").header("Authorization", headerValue),
        ).andReturn().response.status

        assertTrue(status < HTTP_SERVER_ERROR_MIN) {
            "Unexpected 5xx ($status) for Authorization header length=${headerValue.length}"
        }
        assertTrue(status == HTTP_BAD_REQUEST || status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            "Unauthenticated request unexpectedly returned HTTP $status"
        }
    }

    @FuzzTest(maxDuration = "5s")
    fun fuzzAdminApiKeyHeader(data: FuzzedDataProvider) {
        val apiKey = data.consumeRemainingAsString()
        if (apiKey == EXPECTED_ADMIN_API_KEY) {
            return
        }

        val status = mockMvc.perform(
            get("/api/admin/users").header(AdminApiKeyFilter.ADMIN_API_KEY_HEADER, apiKey),
        ).andReturn().response.status

        assertTrue(status < HTTP_SERVER_ERROR_MIN) {
            "Unexpected 5xx ($status) for X-Admin-Key length=${apiKey.length}"
        }
        assertTrue(status == HTTP_BAD_REQUEST || status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN) {
            "Invalid admin key unexpectedly returned HTTP $status"
        }
    }

    @FuzzTest(maxDuration = "5s")
    fun fuzzCreateTodoJsonPayload(data: FuzzedDataProvider) {
        val idempotencyKey = data.consumeString(MAX_HEADER_FUZZ_LEN).ifEmpty { "fuzz-key" }
        val payload = data.consumeRemainingAsString()

        val result = mockMvc.perform(
            post("/api/todos")
                .header("Authorization", "Bearer $validJwt")
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload),
        ).andReturn()
        val status = result.response.status

        assertTrue(status < HTTP_SERVER_ERROR_MIN) {
            "Unexpected 5xx ($status) for POST /api/todos payload length=${payload.length}, " +
                "exception=${result.resolvedException}, body=${result.response.contentAsString}"
        }
    }

    @FuzzTest(maxDuration = "5s")
    fun fuzzListTodosQueryParameters(data: FuzzedDataProvider) {
        val request = get("/api/todos")
            .header("Authorization", "Bearer $validJwt")

        QUERY_PARAM_NAMES.forEach { paramName ->
            if (data.consumeBoolean()) {
                request.queryParam(paramName, data.consumeString(MAX_PARAM_FUZZ_LEN))
            }
        }

        val status = mockMvc.perform(request).andReturn().response.status

        assertTrue(status < HTTP_SERVER_ERROR_MIN) {
            "Unexpected 5xx ($status) for GET /api/todos with fuzzed query parameters"
        }
    }

    private fun createJwt(userId: UUID, username: String): String {
        val key = Keys.hmacShaKeyFor(DEFAULT_JWT_SECRET.toByteArray(StandardCharsets.UTF_8))
        val now = Instant.now()
        return Jwts.builder()
            .subject(userId.toString())
            .claim("username", username)
            .issuedAt(Date.from(now))
            .expiration(Date.from(now.plusSeconds(JWT_TTL_SECONDS)))
            .signWith(key)
            .compact()
    }

    @TestConfiguration
    class InProcessFuzzGrpcConfig {
        private val serverName = InProcessServerBuilder.generateName()

        @Bean
        fun fuzzGrpcServer(): Server = InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(FakeIdentityFuzzService())
            .addService(FakeTodoFuzzService())
            .build()
            .start()

        @Bean
        @Primary
        fun fuzzIdentityGrpcClient(fuzzGrpcServer: Server): IdentityGrpcClient {
            check(!fuzzGrpcServer.isShutdown)
            val channel = InProcessChannelBuilder.forName(serverName).directExecutor().build()
            return IdentityGrpcClient(
                channel = channel,
                internalApiKey = "test-internal-key",
                timeoutMillis = GRPC_TIMEOUT_MILLIS,
            )
        }

        @Bean
        @Primary
        fun fuzzTodoGrpcClient(fuzzGrpcServer: Server): TodoGrpcClient {
            check(!fuzzGrpcServer.isShutdown)
            val channel = InProcessChannelBuilder.forName(serverName).directExecutor().build()
            return TodoGrpcClient(
                channel = channel,
                internalApiKey = "test-todo-internal-key",
                timeoutMillis = GRPC_TIMEOUT_MILLIS,
            )
        }
    }

    private class FakeIdentityFuzzService : IdentityServiceGrpc.IdentityServiceImplBase() {
        override fun listUsers(
            request: ListUsersRequest,
            responseObserver: StreamObserver<ListUsersResponse>,
        ) {
            responseObserver.onNext(ListUsersResponse.getDefaultInstance())
            responseObserver.onCompleted()
        }
    }

    private class FakeTodoFuzzService : TodoServiceGrpc.TodoServiceImplBase() {
        override fun listTodos(
            request: ListTodosRequest,
            responseObserver: StreamObserver<ListTodosResponse>,
        ) {
            responseObserver.onNext(ListTodosResponse.getDefaultInstance())
            responseObserver.onCompleted()
        }

        override fun createTodo(
            request: CreateTodoRequest,
            responseObserver: StreamObserver<TodoMessage>,
        ) {
            responseObserver.onNext(
                TodoMessage.newBuilder()
                    .setId(FAKE_TODO_ID.toString())
                    .setTitle(request.title)
                    .setDescription(request.description)
                    .setCompleted(false)
                    .setPriority(
                        if (request.priority == TodoPriority.TODO_PRIORITY_UNSPECIFIED) {
                            TodoPriority.MEDIUM
                        } else {
                            request.priority
                        },
                    )
                    .addAllTags(request.tagsList)
                    .setUserId(request.userId)
                    .build(),
            )
            responseObserver.onCompleted()
        }
    }

    private companion object {
        const val DEFAULT_JWT_SECRET =
            "default-secret-key-must-be-at-least-256-bits-long-for-hmac-sha256"
        const val EXPECTED_ADMIN_API_KEY = "admin-secret-key"
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_SERVER_ERROR_MIN = 500
        const val JWT_TTL_SECONDS = 3600L
        const val GRPC_TIMEOUT_MILLIS = 5_000L
        const val MAX_HEADER_FUZZ_LEN = 64
        const val MAX_PARAM_FUZZ_LEN = 64
        val FAKE_USER_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val FAKE_TODO_ID: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val QUERY_PARAM_NAMES = listOf(
            "completed",
            "priority",
            "tag",
            "q",
            "dueBefore",
            "dueAfter",
            "sortBy",
            "sortOrder",
            "projectId",
            "assigneeId",
        )
    }
}
