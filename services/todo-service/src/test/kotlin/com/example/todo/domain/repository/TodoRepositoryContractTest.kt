package com.example.todo.domain.repository

import com.example.todo.domain.model.Todo
import com.example.todo.domain.model.TodoPriority
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID

/**
 * JUnit 5 test interface defining the shared behavioral contract for [TodoRepository].
 * Implemented by both [InMemoryTodoRepositoryTest] (fast unit test) and
 * [com.example.todo.infrastructure.persistence.TodoRepositoryAdapterTest] (Spanner slice test)
 * to prevent fake drift between in-memory doubles and the production Spanner adapter.
 */
interface TodoRepositoryContractTest {
    fun repository(): TodoRepository

    @Test
    fun saveInsertsNewEntityAndUpdatesExistingEntity() {
        val repo = repository()
        val userId = UUID.randomUUID()
        val newTodo = Todo(
            id = null,
            userId = userId,
            title = "Test Todo",
            priority = TodoPriority.HIGH,
            dueDate = LocalDate.now().plusDays(1),
            estimatedMinutes = 45,
        )

        val inserted = repo.save(newTodo.copy(tags = listOf("work", "urgent")))
        assertNotNull(inserted.id)
        assertEquals("Test Todo", inserted.title)
        assertEquals(listOf("work", "urgent"), inserted.tags)

        val updated = repo.save(inserted.copy(title = "Updated Title", completed = true, tags = listOf("work")))
        assertEquals(inserted.id, updated.id)
        assertEquals("Updated Title", updated.title)
        assertTrue(updated.completed)
        assertEquals(listOf("work"), updated.tags)
    }

    @Test
    fun findByIdAndFindByIdAndUserIdFindEntityProperly() {
        val repo = repository()
        val userId = UUID.randomUUID()
        val saved = repo.save(
            Todo(id = null, userId = userId, title = "Find Me", priority = TodoPriority.MEDIUM),
        )
        val todoId = requireNotNull(saved.id)

        val byId = repo.findById(todoId)
        assertNotNull(byId)
        assertEquals(todoId, byId?.id)

        val byIdAndUserId = repo.findByIdAndUserId(todoId, userId)
        assertNotNull(byIdAndUserId)
        assertEquals(todoId, byIdAndUserId?.id)

        assertNull(repo.findByIdAndUserId(todoId, UUID.randomUUID()))
    }

    @Test
    fun findAllByUserIdAndCountQueriesExecuteProperly() {
        val repo = repository()
        val userId = UUID.randomUUID()
        val todo1 = repo.save(
            Todo(
                id = null,
                userId = userId,
                title = "Active High",
                priority = TodoPriority.HIGH,
                completed = false,
                tags = listOf("work", "urgent"),
            ),
        )
        val todo2 = repo.save(
            Todo(
                id = null,
                userId = userId,
                title = "Done High",
                priority = TodoPriority.HIGH,
                completed = true,
                tags = listOf("home"),
            ),
        )

        val allForUser = repo.findAllByUserId(userId, null, null)
        assertEquals(2, allForUser.size)

        val workTodos = repo.findAllByUserId(userId, null, null, tag = "work")
        assertEquals(1, workTodos.size)
        assertEquals(todo1.id, workTodos.first().id)

        val activeHigh = repo.findAllByUserId(userId, completed = false, priority = TodoPriority.HIGH)
        assertEquals(1, activeHigh.size)
        assertEquals(todo1.id, activeHigh.first().id)

        val countUncompleted = repo.countByUserIdAndCompletedFalse(userId)
        assertEquals(1L, countUncompleted)

        val countCompleted = repo.countByCompleted(true)
        assertTrue(countCompleted >= 1L)

        repo.delete(todo2)
        assertEquals(1, repo.findAllByUserId(userId, null, null).size)
    }

    @Test
    fun findAllByProjectIdAndDeleteAllByProjectIdWorkProperly() {
        val repo = repository()
        val userId = UUID.randomUUID()
        val projectId = UUID.randomUUID()
        val otherProjectId = UUID.randomUUID()

        val activeInProject = repo.save(
            Todo(
                id = null,
                userId = userId,
                title = "Project Active",
                priority = TodoPriority.HIGH,
                completed = false,
                tags = listOf("backend"),
                projectId = projectId,
            ),
        )
        repo.save(
            Todo(
                id = null,
                userId = userId,
                title = "Project Done",
                priority = TodoPriority.LOW,
                completed = true,
                tags = listOf("frontend"),
                projectId = projectId,
            ),
        )
        val otherProjectTodo = repo.save(
            Todo(
                id = null,
                userId = userId,
                title = "Other Project",
                priority = TodoPriority.MEDIUM,
                projectId = otherProjectId,
            ),
        )

        assertEquals(2, repo.findAllByProjectId(projectId).size)
        val filtered = repo.findAllByProjectId(
            projectId = projectId,
            completed = false,
            priority = TodoPriority.HIGH,
            tag = "backend",
        )
        assertEquals(listOf(activeInProject.id), filtered.map { it.id })

        repo.deleteAllByProjectId(projectId)
        assertTrue(repo.findAllByProjectId(projectId).isEmpty())
        assertEquals(listOf(otherProjectTodo.id), repo.findAllByProjectId(otherProjectId).map { it.id })
    }
}
