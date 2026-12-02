package com.example.todo.infrastructure.persistence

import com.example.todo.domain.model.TodoPriority
import com.google.cloud.spring.data.spanner.core.SpannerTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.util.UUID

@Tag("persistence")
@SpringBootTest(properties = ["identity.service.enabled=false"])
class UserSettingsRepositoryAdapterTest @Autowired constructor(
    private val adapter: UserSettingsRepositoryAdapter,
    private val spannerTemplate: SpannerTemplate,
) {
    @Test
    fun findUserSettingsByUserId() {
        val userId = UUID.randomUUID()
        assertNull(adapter.findByUserId(userId))

        spannerTemplate.upsert(
            UserSettingsSpannerEntity(
                userId = userId.toString(),
                defaultPriority = TodoPriority.HIGH.name,
                defaultEstimatedMinutes = DEFAULT_ESTIMATED_MINUTES,
                maxActiveTodos = INITIAL_MAX_ACTIVE_TODOS,
            ),
        )

        val found = adapter.findByUserId(userId)
        assertNotNull(found)
        assertEquals(TodoPriority.HIGH, found?.defaultPriority)
        assertEquals(DEFAULT_ESTIMATED_MINUTES, found?.defaultEstimatedMinutes)
        assertEquals(INITIAL_MAX_ACTIVE_TODOS, found?.maxActiveTodos)
    }

    private companion object {
        const val DEFAULT_ESTIMATED_MINUTES = 60
        const val INITIAL_MAX_ACTIVE_TODOS = 10
    }
}
