package com

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import java.util.*

object JwtConfig {
    const val secret = "super-secret-hata-plus-key-2026" // Змініть на свій або беріть з yaml
    const val issuer = "https://hata-plus.local/"
    const val audience = "hata-plus-app"

    fun generateToken(userId: Int, email: String, role: String): String {
        return JWT.create()
            .withAudience(audience)
            .withIssuer(issuer)
            .withClaim("userId", userId)
            .withClaim("email", email)
            .withClaim("role", role)
            .withExpiresAt(Date(System.currentTimeMillis() + 365L * 24 * 60 * 60 * 1000)) // 1 рік для зручності IoT-додатків
            .sign(Algorithm.HMAC256(secret))
    }
}

fun Application.configureSecurity() {
    authentication {
        jwt("auth-jwt") { // Даємо унікальне ім'я конфігурації
            verifier(
                JWT.require(Algorithm.HMAC256(JwtConfig.secret))
                    .withAudience(JwtConfig.audience)
                    .withIssuer(JwtConfig.issuer)
                    .build()
            )
            validate { credential ->
                // Перевіряємо наявність потрібных клеймів
                if (credential.payload.getClaim("userId").asInt() != null) {
                    JWTPrincipal(credential.payload)
                } else null
            }
        }
    }
}
