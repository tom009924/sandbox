package com.example.identity.infrastructure.security

import com.example.identity.domain.model.AuthenticatedUser
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.util.UUID

class JwtTokenProviderTest {
    private val secret = "test-secret-key-must-be-at-least-256-bits-long-for-hmac-sha256"
    private val provider = JwtTokenProvider(
        secret = secret,
        expirationSeconds = 3600L,
    )

    @Test
    fun `issueToken signs JWT with subject and username claims`() {
        val user = AuthenticatedUser(UUID.randomUUID(), "alice")

        val tokenResult = provider.issueToken(user)
        val key = Keys.hmacShaKeyFor(secret.toByteArray(StandardCharsets.UTF_8))
        val claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(tokenResult.token).payload

        assertEquals("Bearer", tokenResult.tokenType)
        assertEquals(3600L, tokenResult.expiresIn)
        assertEquals(user.userId.toString(), claims.subject)
        assertEquals(user.username, claims.get("username", String::class.java))
    }
}
