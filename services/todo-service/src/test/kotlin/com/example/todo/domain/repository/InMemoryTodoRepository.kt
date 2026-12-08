package com.example.todo.domain.repository

import com.example.todo.domain.model.Todo
import com.example.todo.domain.model.TodoPriority
import java.util.UUID

@Suppress("TooManyFunctions")
class InMemoryTodoRepository : TodoRepository {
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
