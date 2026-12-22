package com.example.integration.sideeffect

import com.example.integration.api.ContainerApiClient
import com.example.integration.api.ContainerApiClient.HTTP_CREATED
import com.example.integration.api.ContainerApiClient.HTTP_NO_CONTENT
import com.example.integration.api.ContainerApiClient.HTTP_OK
import com.example.integration.support.ContainerTestConfig
import com.example.integration.support.SpannerDatabaseCleaner
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Verifies side effects across Spanner (`spanner-proxy`), WireMock, and Pub/Sub Emulator
 * through the containerized `api-gateway` -> `identity-service` / `todo-service` stack.
 */
@Suppress("TooManyFunctions")
class ContainerSideEffectVerificationIntegrationTest {

    private val verifier = CompositeSideEffectVerifier(
        initialAllowedTables = setOf("idempotency_records"),
    )

    @BeforeEach
    fun setUp() {
        SpannerDatabaseCleaner.cleanAll()
        verifier.startTracking()
    }

    @AfterEach
    fun tearDown() {
        verifier.stopTracking()
    }

    @Test
    fun registrationProducesVerifiedSpannerAndWireMockSideEffects() {
        val username = "sideeffect_${UUID.randomUUID().toString().take(SHORT_ID_LEN)}"
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .contentType(ContentType.JSON)
            .body("""{"username":"$username","password":"password123"}""")
            .`when`()
            .post("/api/auth/register")
            .then()
            .statusCode(HTTP_CREATED)

        val error = assertThrows(AssertionError::class.java) {
            verifier.assertNoUnverifiedSideEffects()
        }
        assertTrue(error.message.orEmpty().contains("Unverified"))

        verifier.verifyDatabase(
            DbOperation.INSERT,
            "users",
            expectedColumns = mapOf(
                "id" to UUID_REGEX,
                "username" to username,
                "password_hash" to BCRYPT_REGEX,
            ),
        )
        verifier.verifyHttpRequest("POST", "/api/v1/emails")
        verifier.assertNoUnverifiedSideEffects()
    }

    @Test
    fun todoLifecycleProducesVerifiedSpannerAndPubSubSideEffects() {
        val (userId, token) = registerUntrackedUser("todo_sideeffect_user")

        // 1. Create
        val todoId = createTodoAs(token, "SideEffect Todo")
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "todos",
            expectedColumns = expectedTodoColumns(todoId, userId, "SideEffect Todo", completed = false, "HIGH"),
        )
        val createdEvent = verifier.verifyPubSub("CREATED", todoId)
        assertNotNull(createdEvent.eventId)
        assertEquals("SideEffect Todo", createdEvent.todoTitle)
        verifier.assertNoUnverifiedSideEffects()

        // 2. Update
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .contentType(ContentType.JSON)
            .body("""{"title":"Updated SideEffect Todo","completed":true}""")
            .`when`()
            .put("/api/todos/$todoId")
            .then()
            .statusCode(HTTP_OK)
        verifier.verifyDatabase(
            DbOperation.UPDATE,
            "todos",
            expectedColumns = expectedTodoColumns(
                todoId,
                userId,
                "Updated SideEffect Todo",
                completed = true,
                "MEDIUM"
            ),
        )
        val updatedEvent = verifier.verifyPubSub("UPDATED", todoId)
        assertNotNull(updatedEvent.eventId)
        assertEquals("Updated SideEffect Todo", updatedEvent.todoTitle)
        verifier.assertNoUnverifiedSideEffects()

        // 3. Delete
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .`when`()
            .delete("/api/todos/$todoId")
            .then()
            .statusCode(HTTP_NO_CONTENT)
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "todos",
            expectedColumns = mapOf("key_0" to todoId.toString()),
        )
        val deletedEvent = verifier.verifyPubSub("DELETED", todoId)
        assertNotNull(deletedEvent.eventId)
        assertNull(deletedEvent.todoTitle)
        verifier.assertNoUnverifiedSideEffects()
    }

    @Test
    fun userSettingsUpdateProducesVerifiedSpannerSideEffectWithoutExternalNoise() {
        val (userId, token) = registerUntrackedUser("settings_sideeffect_user")

        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .contentType(ContentType.JSON)
            .body("""{"defaultPriority":"HIGH","defaultEstimatedMinutes":25,"maxActiveTodos":5}""")
            .`when`()
            .put("/api/user/settings")
            .then()
            .statusCode(HTTP_OK)

        verifier.verifyDatabase(
            DbOperation.UPSERT,
            "user_settings",
            expectedColumns = mapOf(
                "user_id" to userId.toString(),
                "default_priority" to "HIGH",
                "default_estimated_minutes" to "25",
                "max_active_todos" to "5",
            ),
        )
        verifier.assertNoUnverifiedSideEffects()
    }

    @Test
    fun projectAndMemberLifecycleProducesVerifiedSpannerSideEffects() {
        verifier.stopTracking()
        val (ownerId, ownerToken) = ContainerApiClient.registerAndLogin("project_owner_se")
        val (memberId, _) = ContainerApiClient.registerAndLogin("project_member_se")
        verifier.startTracking()

        val projectId = given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $ownerToken")
            .contentType(ContentType.JSON)
            .body("""{"name":"SideEffect Project","description":"Initial"}""")
            .`when`()
            .post("/api/projects")
            .then()
            .statusCode(HTTP_CREATED)
            .extract()
            .path<String>("id")
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "projects",
            expectedColumns = expectedProjectColumns(projectId, "SideEffect Project", "Initial", ownerId),
        )
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "project_members",
            expectedColumns = expectedMemberColumns(projectId, ownerId, "OWNER"),
        )
        verifier.assertNoUnverifiedSideEffects()

        addMemberAndUpdateProject(ownerId, ownerToken, projectId, memberId)
        removeMemberAndDeleteProject(ownerId, ownerToken, projectId, memberId)
    }

    @Test
    fun todoSubtaskAndCommentLifecycleProducesVerifiedSpannerSideEffects() {
        verifier.stopTracking()
        val (userId, token) = ContainerApiClient.registerAndLogin("collab_sideeffect_user")
        val todoId = ContainerApiClient.seedTodo(token, title = "Parent Todo")
        verifier.startTracking()

        val subtaskId = given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .contentType(ContentType.JSON)
            .body("""{"title":"Subtask 1"}""")
            .`when`()
            .post("/api/todos/$todoId/subtasks")
            .then()
            .statusCode(HTTP_CREATED)
            .extract()
            .path<String>("id")
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "todo_subtasks",
            expectedColumns = expectedSubtaskColumns(subtaskId, todoId, "Subtask 1", completed = false),
        )
        verifier.assertNoUnverifiedSideEffects()

        updateAndDeleteSubtask(token, todoId, subtaskId)
        verifyCommentLifecycleSideEffects(userId, token, todoId)
    }

    private fun expectedTodoColumns(
        todoId: UUID,
        userId: UUID,
        title: String,
        completed: Boolean,
        priority: String,
    ): Map<String, Any?> = mapOf(
        "id" to todoId.toString(),
        "user_id" to userId.toString(),
        "title" to title,
        "completed" to completed,
        "description" to null,
        "due_date" to null,
        "priority" to priority,
        "estimated_minutes" to null,
        "tags" to "[]",
        "project_id" to null,
        "assignee_id" to null,
    )

    private fun expectedProjectColumns(
        projectId: String,
        name: String,
        description: String,
        ownerId: UUID,
    ): Map<String, Any?> = mapOf(
        "id" to projectId,
        "name" to name,
        "description" to description,
        "created_by" to ownerId.toString(),
        "created_at" to TIMESTAMP_REGEX,
    )

    private fun expectedMemberColumns(
        projectId: String,
        userId: UUID,
        role: String,
    ): Map<String, Any?> = mapOf(
        "project_id" to projectId,
        "user_id" to userId.toString(),
        "role" to role,
        "joined_at" to TIMESTAMP_REGEX,
    )

    private fun expectedSubtaskColumns(
        subtaskId: String,
        todoId: UUID,
        title: String,
        completed: Boolean,
    ): Map<String, Any?> = mapOf(
        "id" to subtaskId,
        "todo_id" to todoId.toString(),
        "title" to title,
        "completed" to completed,
        "position" to "0",
    )

    private fun addMemberAndUpdateProject(ownerId: UUID, ownerToken: String, projectId: String, memberId: UUID) {
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $ownerToken")
            .contentType(ContentType.JSON)
            .body("""{"username":"project_member_se","role":"MEMBER"}""")
            .`when`()
            .post("/api/projects/$projectId/members")
            .then()
            .statusCode(HTTP_CREATED)
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "project_members",
            expectedColumns = expectedMemberColumns(projectId, memberId, "MEMBER"),
        )
        verifier.assertNoUnverifiedSideEffects()

        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $ownerToken")
            .contentType(ContentType.JSON)
            .body("""{"name":"Renamed SideEffect Project","description":"Updated"}""")
            .`when`()
            .put("/api/projects/$projectId")
            .then()
            .statusCode(HTTP_OK)
        verifier.verifyDatabase(
            DbOperation.UPDATE,
            "projects",
            expectedColumns = expectedProjectColumns(projectId, "Renamed SideEffect Project", "Updated", ownerId),
        )
        verifier.assertNoUnverifiedSideEffects()
    }

    private fun updateAndDeleteSubtask(token: String, todoId: UUID, subtaskId: String) {
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .contentType(ContentType.JSON)
            .body("""{"completed":true}""")
            .`when`()
            .patch("/api/todos/$todoId/subtasks/$subtaskId")
            .then()
            .statusCode(HTTP_OK)
        verifier.verifyDatabase(
            DbOperation.UPDATE,
            "todo_subtasks",
            expectedColumns = expectedSubtaskColumns(subtaskId, todoId, "Subtask 1", completed = true),
        )
        verifier.assertNoUnverifiedSideEffects()

        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .`when`()
            .delete("/api/todos/$todoId/subtasks/$subtaskId")
            .then()
            .statusCode(HTTP_NO_CONTENT)
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "todo_subtasks",
            expectedColumns = mapOf("key_0" to subtaskId),
        )
        verifier.assertNoUnverifiedSideEffects()
    }

    private fun registerUntrackedUser(username: String): Pair<UUID, String> {
        verifier.stopTracking()
        val result = ContainerApiClient.registerAndLogin(username)
        verifier.startTracking()
        return result
    }

    private fun createTodoAs(token: String, title: String): UUID =
        UUID.fromString(
            given()
                .baseUri(ContainerTestConfig.gatewayBaseUrl)
                .header("Authorization", "Bearer $token")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(ContentType.JSON)
                .body("""{"title":"$title","priority":"HIGH"}""")
                .`when`()
                .post("/api/todos")
                .then()
                .statusCode(HTTP_CREATED)
                .extract()
                .path<String>("id"),
        )

    private fun removeMemberAndDeleteProject(ownerId: UUID, ownerToken: String, projectId: String, memberId: UUID) {
        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $ownerToken")
            .`when`()
            .delete("/api/projects/$projectId/members/$memberId")
            .then()
            .statusCode(HTTP_NO_CONTENT)
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "project_members",
            expectedColumns = mapOf("key_0" to projectId, "key_1" to memberId.toString()),
        )
        verifier.assertNoUnverifiedSideEffects()

        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $ownerToken")
            .`when`()
            .delete("/api/projects/$projectId")
            .then()
            .statusCode(HTTP_NO_CONTENT)
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "project_members",
            expectedColumns = mapOf("key_0" to projectId, "key_1" to ownerId.toString()),
        )
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "projects",
            expectedColumns = mapOf("key_0" to projectId),
        )
        verifier.assertNoUnverifiedSideEffects()
    }

    private fun verifyCommentLifecycleSideEffects(userId: UUID, token: String, todoId: UUID) {
        val commentId = given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .contentType(ContentType.JSON)
            .body("""{"content":"SideEffect comment"}""")
            .`when`()
            .post("/api/todos/$todoId/comments")
            .then()
            .statusCode(HTTP_CREATED)
            .extract()
            .path<String>("id")
        verifier.verifyDatabase(
            DbOperation.INSERT,
            "todo_comments",
            expectedColumns = mapOf(
                "id" to commentId,
                "todo_id" to todoId.toString(),
                "user_id" to userId.toString(),
                "content" to "SideEffect comment",
                "created_at" to TIMESTAMP_REGEX,
            ),
        )
        verifier.assertNoUnverifiedSideEffects()

        given()
            .baseUri(ContainerTestConfig.gatewayBaseUrl)
            .header("Authorization", "Bearer $token")
            .`when`()
            .delete("/api/todos/$todoId/comments/$commentId")
            .then()
            .statusCode(HTTP_NO_CONTENT)
        verifier.verifyDatabase(
            DbOperation.DELETE,
            "todo_comments",
            expectedColumns = mapOf("key_0" to commentId),
        )
        verifier.assertNoUnverifiedSideEffects()
    }

    private companion object {
        const val SHORT_ID_LEN = 8
        val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        val BCRYPT_REGEX = Regex("^\\\$2[aby]\\\$\\d{2}\\\$[./A-Za-z0-9]{53}$")
        val TIMESTAMP_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z$")
    }
}
