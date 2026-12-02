package com.example.todo.infrastructure.persistence

import com.google.cloud.spring.data.spanner.core.SpannerTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.util.UUID

@Tag("persistence")
@SpringBootTest(properties = ["identity.service.enabled=false"])
class UserRepositoryAdapterTest @Autowired constructor(
    private val adapter: UserRepositoryAdapter,
    private val springDataUserRepository: SpringDataUserRepository,
    private val spannerTemplate: SpannerTemplate,
) {
    @BeforeEach
    fun cleanDatabase() {
        springDataUserRepository.deleteAll()
    }

    @Test
    fun findUserByIdAndUsernameAndCount() {
        val userId = UUID.randomUUID()
        val username = "user_${UUID.randomUUID().toString().take(USERNAME_SUFFIX_LENGTH)}"
        spannerTemplate.insert(
            UserSpannerEntity(
                id = userId.toString(),
                username = username,
                passwordHash = "hashed_password",
            ),
        )

        val byId = adapter.findById(userId)
        assertNotNull(byId)
        assertEquals(username, byId?.username)

        val byUsername = adapter.findByUsername(username)
        assertNotNull(byUsername)
        assertEquals(userId, byUsername?.id)

        val batch = adapter.findAllByIdIn(listOf(userId))
        assertEquals(listOf(userId), batch.map { it.id })
        assertTrue(adapter.findAllByIdIn(emptyList()).isEmpty())

        assertTrue(adapter.count() >= 1L)
    }

    @Test
    fun findByIdReturnsNullWhenUserNotFound() {
        assertNull(adapter.findById(UUID.randomUUID()))
        assertNull(adapter.findByUsername("unknown_${UUID.randomUUID()}"))
    }

    private companion object {
        const val USERNAME_SUFFIX_LENGTH = 8
    }
}
