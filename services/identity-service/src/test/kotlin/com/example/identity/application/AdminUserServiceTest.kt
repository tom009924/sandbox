package com.example.identity.application

import com.example.identity.domain.model.User
import com.example.identity.domain.repository.UserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class AdminUserServiceTest {
    @Test
    fun `getUsers returns all users from repository`() {
        val alice = User(id = UUID.randomUUID(), username = "alice", passwordHash = "hash-1")
        val bob = User(id = UUID.randomUUID(), username = "bob", passwordHash = "hash-2")
        val repository = object : UserRepository {
            override fun findById(id: UUID): User? = listOf(alice, bob).find { it.id == id }
            override fun findAllByIdIn(ids: Collection<UUID>): List<User> = listOf(alice, bob).filter { it.id in ids }
            override fun findByUsername(username: String): User? = listOf(alice, bob).find { it.username == username }
            override fun existsByUsername(username: String): Boolean = findByUsername(username) != null
            override fun findAll(): List<User> = listOf(alice, bob)
            override fun count(): Long = 2L
            override fun save(user: User): User = user
            override fun deleteAll() = Unit
        }

        val service = AdminUserService(repository)
        assertEquals(listOf(alice, bob), service.getUsers())
    }
}
