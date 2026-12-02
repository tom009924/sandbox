package com.example.identity.infrastructure.security

import com.example.identity.application.TokenIssuer
import com.example.identity.application.TokenResult
import com.example.identity.domain.model.AuthenticatedUser
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.Date
import javax.crypto.SecretKey

@Component
class JwtTokenProvider(
    @param:Value("\${jwt.secret:default-secret-key-must-be-at-least-256-bits-long-for-hmac-sha256}")
    private val secret: String,
    @param:Value("\${jwt.expiration:86400}")
    val expirationSeconds: Long,
) : TokenIssuer {
    private val key: SecretKey by lazy {
        Keys.hmacShaKeyFor(secret.toByteArray(StandardCharsets.UTF_8))
    }

    override fun issueToken(user: AuthenticatedUser): TokenResult {
        val now = Instant.now()
        val validity = now.plus(Duration.ofSeconds(expirationSeconds))
        val token = Jwts.builder()
            .subject(user.userId.toString())
            .claim("username", user.username)
            .issuedAt(Date.from(now))
            .expiration(Date.from(validity))
            .signWith(key)
            .compact()
        return TokenResult(
            token = token,
            tokenType = "Bearer",
            expiresIn = expirationSeconds,
        )
    }
}
