package com.example.todo.domain.repository

import com.example.todo.domain.model.UserSettings
import java.util.UUID

interface UserSettingsRepository {
    fun findByUserId(userId: UUID): UserSettings?
}
