package com.example.todo.infrastructure.persistence

import com.example.todo.domain.model.User
import com.example.todo.domain.repository.UserRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

@Component
@ConditionalOnProperty(
    name = ["identity.service.enabled"],
    havingValue = "false",
    matchIfMissing = false,
)
class UserRepositoryAdapter(
    private val springDataUserRepository: SpringDataUserRepository,
) : UserRepository {
    override fun findById(id: UUID): User? =
        springDataUserRepository.findById(id.toString()).map { it.toDomain() }.orElse(null)

    override fun findAllByIdIn(ids: Collection<UUID>): List<User> {
        if (ids.isEmpty()) return emptyList()
        return springDataUserRepository.findAllById(ids.map { it.toString() }).map { it.toDomain() }
    }

    override fun findByUsername(username: String): User? =
        springDataUserRepository.findByUsername(username)?.toDomain()

    override fun count(): Long = springDataUserRepository.count()

    private fun UserSpannerEntity.toDomain(): User =
        User(
            id = UUID.fromString(id),
            username = username,
            passwordHash = passwordHash,
        )
}
