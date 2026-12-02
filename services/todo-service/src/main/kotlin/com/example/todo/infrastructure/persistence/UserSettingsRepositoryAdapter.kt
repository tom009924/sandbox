package com.example.todo.infrastructure.persistence

import com.example.todo.domain.model.TodoPriority
import com.example.todo.domain.model.UserSettings
import com.example.todo.domain.repository.UserSettingsRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
@ConditionalOnProperty(
    name = ["identity.service.enabled"],
    havingValue = "false",
    matchIfMissing = false,
)
class UserSettingsRepositoryAdapter(
    private val springDataUserSettingsRepository: SpringDataUserSettingsRepository,
) : UserSettingsRepository {
    override fun findByUserId(userId: UUID): UserSettings? =
        springDataUserSettingsRepository.findById(userId.toString()).map { it.toDomain() }.orElse(null)

    private fun UserSettingsSpannerEntity.toDomain() = UserSettings(
        userId = UUID.fromString(userId),
        defaultPriority = TodoPriority.valueOf(defaultPriority),
        defaultEstimatedMinutes = defaultEstimatedMinutes,
        maxActiveTodos = maxActiveTodos,
    )
}
