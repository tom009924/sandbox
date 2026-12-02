package com.example.todo.application

import com.example.todo.domain.event.TodoEvent
import com.example.todo.domain.event.TodoEventPublisher
import com.example.todo.domain.exception.ActiveTodosLimitExceededException
import com.example.todo.domain.exception.IdempotencyConflictException
import com.example.todo.domain.exception.InvalidTodoAssigneeException
import com.example.todo.domain.exception.LastProjectOwnerException
import com.example.todo.domain.exception.ProjectForbiddenException
import com.example.todo.domain.exception.ProjectMemberAlreadyExistsException
import com.example.todo.domain.exception.ProjectMemberHasAssignedTodosException
import com.example.todo.domain.exception.ProjectMemberNotFoundException
import com.example.todo.domain.exception.ProjectNotFoundException
import com.example.todo.domain.exception.TodoNotFoundException
import com.example.todo.domain.model.IdempotencyRecord
import com.example.todo.domain.model.Project
import com.example.todo.domain.model.ProjectMember
import com.example.todo.domain.model.ProjectRole
import com.example.todo.domain.model.Todo
import com.example.todo.domain.model.TodoPriority
import com.example.todo.domain.model.User
import com.example.todo.domain.model.UserSettings
import com.example.todo.domain.repository.IdempotencyRecordRepository
import com.example.todo.domain.repository.ProjectMemberRepository
import com.example.todo.domain.repository.ProjectRepository
import com.example.todo.domain.repository.TodoRepository
import com.example.todo.domain.repository.UserRepository
import com.example.todo.domain.repository.UserSettingsRepository
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * Replays Quint MBT traces (ITF JSON) generated from docs/models/todo-spec.qnt
 * against the real TodoService and ProjectService implementations to detect
 * specification drift.
 */
@Suppress("TooManyFunctions")
class QuintTodoModelBasedTest {
    private val objectMapper = ObjectMapper()

    @Test
    fun `implementation matches Quint specification across generated MBT traces`() {
        val specPath = locateSpecFile()
        val seeds = listOf(101, 202, 303, 404, 505)
        for (seed in seeds) {
            val traceFile = Files.createTempFile("quint-mbt-$seed-", ".itf.json")
            try {
                generateTrace(specPath, traceFile, seed = seed, maxSteps = 30)
                replayTrace(traceFile, "seed=$seed")
            } finally {
                Files.deleteIfExists(traceFile)
            }
        }
    }

    @Test
    fun `implementation matches Quint witness traces for every critical business rule`() {
        val specPath = locateSpecFile()
        val targetCodes = listOf(
            "LAST_PROJECT_OWNER",
            "IDEMPOTENCY_REPLAY",
            "IDEMPOTENCY_CONFLICT",
            "ACTIVE_LIMIT_EXCEEDED",
            "INVALID_ASSIGNEE",
            "MEMBER_HAS_ASSIGNED_TODOS",
        )
        for (code in targetCodes) {
            val traceFile = Files.createTempFile("quint-witness-$code-", ".itf.json")
            try {
                generateWitnessTrace(specPath, traceFile, targetCode = code)
                replayTrace(traceFile, "witness=$code")
            } finally {
                Files.deleteIfExists(traceFile)
            }
        }
    }

    private fun locateSpecFile(): Path {
        val candidates = listOf(
            Path.of("docs/models/todo-spec.qnt"),
            Path.of("../../docs/models/todo-spec.qnt"),
        )
        return candidates.firstOrNull { Files.exists(it) }
            ?: error("Could not locate docs/models/todo-spec.qnt from ${Path.of("").toAbsolutePath()}")
    }

    private fun generateTrace(specPath: Path, outFile: Path, seed: Int, maxSteps: Int) {
        val process = ProcessBuilder(
            "npx",
            "-y",
            "@informalsystems/quint",
            "run",
            specPath.toAbsolutePath().toString(),
            "--mbt",
            "--seed=$seed",
            "--max-samples=1",
            "--max-steps=$maxSteps",
            "--verbosity=0",
            "--out-itf=${outFile.toAbsolutePath()}",
        )
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        check(exitCode == 0) { "quint run failed (exit=$exitCode): $output" }
    }

    private fun generateWitnessTrace(specPath: Path, outFile: Path, targetCode: String) {
        val process = ProcessBuilder(
            "npx",
            "-y",
            "@informalsystems/quint",
            "run",
            specPath.toAbsolutePath().toString(),
            "--mbt",
            "--invariant=not(lastResult.code == \"$targetCode\")",
            "--max-samples=10000",
            "--max-steps=20",
            "--verbosity=0",
            "--out-itf=${outFile.toAbsolutePath()}",
        )
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        check(exitCode == 1 && Files.exists(outFile) && Files.size(outFile) > 0) {
            "quint failed to find witness trace for $targetCode (exit=$exitCode): $output"
        }
    }

    private fun replayTrace(traceFile: Path, label: String) {
        val root = objectMapper.readTree(traceFile.toFile())
        val states = root["states"]
        val harness = ReplayHarness()

        for (i in 1 until states.size()) {
            val state = states[i]
            val action = state["mbt::actionTaken"].asText()
            val picks = state["mbt::nondetPicks"]
            val expectedResult = state["lastResult"]
            val expectedStatus = expectedResult["httpStatus"]["#bigint"].asInt()
            val expectedCode = expectedResult["code"].asText()
            val expectedNextProjectId = state["nextProjectId"]["#bigint"].asInt()
            val expectedNextTodoId = state["nextTodoId"]["#bigint"].asInt()

            val actual = harness.execute(action, picks, expectedNextProjectId, expectedNextTodoId)

            val context = "$label step=$i action=$action picks=${formatPicks(picks)}"
            assertEquals(expectedStatus, actual.httpStatus, "HTTP status drift at $context")
            assertEquals(expectedCode, actual.code, "Outcome code drift at $context")

            // Verify state-level consistency (todo count)
            val expectedTodoCount = state["todos"]["#map"].size()
            assertEquals(expectedTodoCount, harness.totalTodoCount(), "Todo count drift at $context")
        }
    }

    private fun formatPicks(picks: JsonNode): String {
        val actor = picks["actor"]?.get("value")?.asText()
        val target = picks["target"]?.get("value")?.asText()
        val pid = picks["pid"]?.get("value")?.get("#bigint")?.asInt()
        val tid = picks["tid"]?.get("value")?.get("#bigint")?.asInt()
        val key = picks["key"]?.get("value")?.asText()
        return "actor=$actor target=$target pid=$pid tid=$tid key=$key"
    }

    private data class Outcome(
        val httpStatus: Int,
        val code: String,
    )

    private class ReplayHarness {
        private val clock = MutableClock(Instant.parse("2025-04-18T00:00:00Z"))
        private val projectRepository = InMemoryProjectRepository()
        private val projectMemberRepository = InMemoryProjectMemberRepository()
        private val userRepository = InMemoryUserRepository()
        private val todoRepository = InMemoryTodoRepository()
        private val idempotencyRepository = InMemoryIdempotencyRecordRepository()
        private val userSettingsRepository = InMemoryUserSettingsRepository()
        private val eventPublisher = NoOpTodoEventPublisher()

        private val projectService = ProjectService(
            projectRepository = projectRepository,
            projectMemberRepository = projectMemberRepository,
            userRepository = userRepository,
            todoRepository = todoRepository,
            clock = clock,
        )
        private val todoService = TodoService(
            todoRepository = todoRepository,
            idempotencyRecordRepository = idempotencyRepository,
            todoEventPublisher = eventPublisher,
            clock = clock,
            userSettingsRepository = userSettingsRepository,
            projectMemberRepository = projectMemberRepository,
        )

        private val userIds: Map<String, UUID> = listOf("alice", "bob", "charlie").associateWith { name ->
            val id = UUID.randomUUID()
            userRepository.save(User(id = id, username = name, passwordHash = "hash"))
            id
        }
        private val projectIds = mutableMapOf<Int, UUID>()
        private val todoIds = mutableMapOf<Int, UUID>()

        fun totalTodoCount(): Int =
            userIds.values.sumOf { uid -> todoRepository.findAllByUserId(uid).size }

        @Suppress("CyclomaticComplexMethod", "LongMethod")
        fun execute(
            action: String,
            picks: JsonNode,
            expectedNextProjectId: Int,
            expectedNextTodoId: Int,
        ): Outcome {
            if (action == "advanceTime") {
                clock.advanceHours(12)
                return Outcome(0, "TICK")
            }

            val actorName = picks["actor"]["value"].asText()
            val actorId = userIds.getValue(actorName)

            return try {
                when (action) {
                    "updateUserSettings" -> {
                        val maxActive = parseOptInt(picks["maxActive"]["value"])
                        val current = userSettingsRepository.findByUserId(actorId) ?: UserSettings.defaultFor(actorId)
                        userSettingsRepository.save(current.copy(maxActiveTodos = maxActive))
                        Outcome(200, "OK")
                    }
                    "createProject" -> {
                        val created = projectService.create(actorId, "Project-$expectedNextProjectId", null)
                        projectIds[expectedNextProjectId - 1] = requireNotNull(created.id)
                        Outcome(201, "CREATED")
                    }
                    "deleteProject" -> {
                        val pid = picks["pid"]["value"]["#bigint"].asInt()
                        projectService.delete(resolveProjectUuid(pid), actorId)
                        projectIds.remove(pid)
                        Outcome(204, "DELETED")
                    }
                    "addProjectMember" -> {
                        val pid = picks["pid"]["value"]["#bigint"].asInt()
                        val targetName = picks["target"]["value"].asText()
                        val role = ProjectRole.valueOf(picks["role"]["value"]["tag"].asText())
                        projectService.addMember(resolveProjectUuid(pid), actorId, targetName, role)
                        Outcome(201, "ADDED")
                    }
                    "removeProjectMember" -> {
                        val pid = picks["pid"]["value"]["#bigint"].asInt()
                        val targetName = picks["target"]["value"].asText()
                        projectService.removeMember(resolveProjectUuid(pid), actorId, userIds.getValue(targetName))
                        Outcome(204, "REMOVED")
                    }
                    "createTodo" -> {
                        val key = picks["key"]["value"].asText()
                        val optPid = parseOptInt(picks["optPid"]["value"])
                        val optAssignee = parseOptUser(picks["optAssignee"]["value"])
                        val completed = picks["completed"]["value"].asBoolean()
                        val payloadHash = picks["payloadHash"]["value"]["#bigint"].asInt()
                        val created = todoService.createIdempotent(
                            userId = actorId,
                            key = key,
                            command = TodoCommand(
                                title = "Todo-$payloadHash",
                                completed = completed,
                                projectId = optPid?.let { resolveProjectUuid(it) },
                                assigneeId = optAssignee?.let { userIds.getValue(it) },
                            ),
                        )
                        val createdId = requireNotNull(created.id)
                        if (todoIds.values.contains(createdId)) {
                            Outcome(201, "IDEMPOTENCY_REPLAY")
                        } else {
                            todoIds[expectedNextTodoId - 1] = createdId
                            Outcome(201, "CREATED")
                        }
                    }
                    "updateTodo" -> {
                        val tid = picks["tid"]["value"]["#bigint"].asInt()
                        val optAssignee = parseOptUser(picks["optAssignee"]["value"])
                        val completed = picks["completed"]["value"].asBoolean()
                        val payloadHash = picks["payloadHash"]["value"]["#bigint"].asInt()
                        todoService.update(
                            id = resolveTodoUuid(tid),
                            userId = actorId,
                            command = TodoCommand(
                                title = "Todo-$payloadHash",
                                completed = completed,
                                assigneeId = optAssignee?.let { userIds.getValue(it) },
                            ),
                        )
                        Outcome(200, "UPDATED")
                    }
                    "patchTodo" -> {
                        val tid = picks["tid"]["value"]["#bigint"].asInt()
                        val optAssignee = parseOptUser(picks["optAssignee"]["value"])
                        val completed = picks["completed"]["value"].asBoolean()
                        todoService.patch(
                            id = resolveTodoUuid(tid),
                            userId = actorId,
                            command = PatchTodoCommand(
                                completed = completed,
                                assigneeId = optAssignee?.let { userIds.getValue(it) },
                            ),
                        )
                        Outcome(200, "PATCHED")
                    }
                    "deleteTodo" -> {
                        val tid = picks["tid"]["value"]["#bigint"].asInt()
                        todoService.delete(resolveTodoUuid(tid), actorId)
                        todoIds.remove(tid)
                        Outcome(204, "DELETED")
                    }
                    else -> error("Unsupported Quint action: $action")
                }
            } catch (_: ProjectNotFoundException) {
                Outcome(404, "PROJECT_NOT_FOUND")
            } catch (_: ProjectForbiddenException) {
                Outcome(403, "PROJECT_FORBIDDEN")
            } catch (_: ProjectMemberAlreadyExistsException) {
                Outcome(409, "MEMBER_ALREADY_EXISTS")
            } catch (_: ProjectMemberNotFoundException) {
                Outcome(404, "MEMBER_NOT_FOUND")
            } catch (_: LastProjectOwnerException) {
                Outcome(409, "LAST_PROJECT_OWNER")
            } catch (_: ProjectMemberHasAssignedTodosException) {
                Outcome(409, "MEMBER_HAS_ASSIGNED_TODOS")
            } catch (_: IdempotencyConflictException) {
                Outcome(409, "IDEMPOTENCY_CONFLICT")
            } catch (_: InvalidTodoAssigneeException) {
                Outcome(400, "INVALID_ASSIGNEE")
            } catch (_: ActiveTodosLimitExceededException) {
                Outcome(400, "ACTIVE_LIMIT_EXCEEDED")
            } catch (_: TodoNotFoundException) {
                Outcome(404, "TODO_NOT_FOUND")
            }
        }

        private fun resolveProjectUuid(pid: Int): UUID =
            projectIds[pid] ?: UUID.nameUUIDFromBytes("missing-project-$pid".toByteArray())

        private fun resolveTodoUuid(tid: Int): UUID =
            todoIds[tid] ?: UUID.nameUUIDFromBytes("missing-todo-$tid".toByteArray())

        private fun parseOptInt(node: JsonNode): Int? =
            if (node["tag"].asText() == "SomeInt") node["value"]["#bigint"].asInt() else null

        private fun parseOptUser(node: JsonNode): String? =
            if (node["tag"].asText() == "SomeUser") node["value"].asText() else null
    }

    private class MutableClock(
        private var current: Instant,
    ) : Clock() {
        fun advanceHours(hours: Long) {
            current = current.plus(Duration.ofHours(hours))
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = current
    }

    private class InMemoryProjectRepository : ProjectRepository {
        private val storage = linkedMapOf<UUID, Project>()

        override fun save(project: Project): Project {
            val id = project.id ?: UUID.randomUUID()
            val saved = project.copy(id = id)
            storage[id] = saved
            return saved
        }

        override fun findById(id: UUID): Project? = storage[id]

        override fun findAllByIdIn(ids: Collection<UUID>): List<Project> = ids.mapNotNull { storage[it] }

        override fun deleteById(id: UUID) {
            storage.remove(id)
        }
    }

    private class InMemoryProjectMemberRepository : ProjectMemberRepository {
        private val storage = mutableListOf<ProjectMember>()

        override fun save(member: ProjectMember): ProjectMember {
            storage.removeIf { it.projectId == member.projectId && it.userId == member.userId }
            storage.add(member)
            return member
        }

        override fun findByProjectIdAndUserId(projectId: UUID, userId: UUID): ProjectMember? =
            storage.find { it.projectId == projectId && it.userId == userId }

        override fun findAllByProjectId(projectId: UUID): List<ProjectMember> =
            storage.filter { it.projectId == projectId }

        override fun findAllByUserId(userId: UUID): List<ProjectMember> =
            storage.filter { it.userId == userId }

        override fun countByProjectIdAndRole(projectId: UUID, role: ProjectRole): Long =
            storage.count { it.projectId == projectId && it.role == role }.toLong()

        override fun deleteByProjectIdAndUserId(projectId: UUID, userId: UUID) {
            storage.removeIf { it.projectId == projectId && it.userId == userId }
        }

        override fun deleteAllByProjectId(projectId: UUID) {
            storage.removeIf { it.projectId == projectId }
        }
    }

    private class InMemoryUserRepository : UserRepository {
        private val storage = linkedMapOf<UUID, User>()

        override fun findById(id: UUID): User? = storage[id]

        override fun findAllByIdIn(ids: Collection<UUID>): List<User> = ids.mapNotNull { storage[it] }

        override fun findAll(): List<User> = storage.values.toList()

        override fun findByUsername(username: String): User? = storage.values.find { it.username == username }

        override fun existsByUsername(username: String): Boolean = storage.values.any { it.username == username }

        override fun save(user: User): User {
            val id = user.id ?: UUID.randomUUID()
            val saved = user.copy(id = id)
            storage[id] = saved
            return saved
        }

        override fun count(): Long = storage.size.toLong()

        override fun deleteAll() {
            storage.clear()
        }
    }

    private class InMemoryIdempotencyRecordRepository : IdempotencyRecordRepository {
        private val storage = linkedMapOf<Pair<UUID, String>, IdempotencyRecord>()

        override fun findByUserIdAndKey(userId: UUID, key: String): IdempotencyRecord? = storage[userId to key]

        override fun save(record: IdempotencyRecord) {
            storage[record.userId to record.key] = record
        }

        override fun deleteExpiredBefore(instant: Instant) {
            storage.entries.removeIf { !it.value.expiresAt.isAfter(instant) }
        }
    }

    private class InMemoryUserSettingsRepository : UserSettingsRepository {
        private val storage = linkedMapOf<UUID, UserSettings>()

        override fun findByUserId(userId: UUID): UserSettings? = storage[userId]

        override fun save(userSettings: UserSettings): UserSettings {
            storage[userSettings.userId] = userSettings
            return userSettings
        }
    }

    private class NoOpTodoEventPublisher : TodoEventPublisher {
        override fun publish(event: TodoEvent) = Unit
    }

    @Suppress("TooManyFunctions")
    private class InMemoryTodoRepository : TodoRepository {
        private val todos = linkedMapOf<UUID, Todo>()

        override fun findAll(): List<Todo> = todos.values.toList()

        override fun findAllByUserId(
            userId: UUID,
            completed: Boolean?,
            priority: TodoPriority?,
            tag: String?,
        ): List<Todo> = todos.values.filter { todo ->
            todo.userId == userId &&
                (completed == null || todo.completed == completed) &&
                (priority == null || todo.priority == priority) &&
                (tag == null || tag in todo.tags)
        }

        override fun findAllByProjectId(
            projectId: UUID,
            completed: Boolean?,
            priority: TodoPriority?,
            tag: String?,
        ): List<Todo> = todos.values.filter { todo ->
            todo.projectId == projectId &&
                (completed == null || todo.completed == completed) &&
                (priority == null || todo.priority == priority) &&
                (tag == null || tag in todo.tags)
        }

        override fun findById(id: UUID): Todo? = todos[id]

        override fun findByIdAndUserId(id: UUID, userId: UUID): Todo? =
            todos[id]?.takeIf { it.userId == userId }

        override fun countByUserIdAndCompletedFalse(userId: UUID): Long =
            todos.values.count { it.userId == userId && !it.completed }.toLong()

        override fun count(): Long = todos.size.toLong()

        override fun countByCompleted(completed: Boolean): Long =
            todos.values.count { it.completed == completed }.toLong()

        override fun save(todo: Todo): Todo {
            val assignedId = todo.id ?: UUID.randomUUID()
            val saved = todo.copy(id = assignedId)
            todos[assignedId] = saved
            return saved
        }

        override fun delete(todo: Todo) {
            todos.remove(requireNotNull(todo.id))
        }

        override fun deleteAllByProjectId(projectId: UUID) {
            todos.entries.removeIf { it.value.projectId == projectId }
        }
    }
}
