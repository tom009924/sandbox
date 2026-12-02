package com.example.todo.domain.repository

import com.example.todo.domain.model.User
import java.util.UUID

interface UserRepository {
    fun findById(id: UUID): User?

    fun findAllByIdIn(ids: Collection<UUID>): List<User>

    fun findByUsername(username: String): User?

    fun count(): Long
}
