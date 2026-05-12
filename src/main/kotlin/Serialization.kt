package com

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.*

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.exposed.sql.*


fun Application.configureSerialization() {
    // 1. Встановлюємо плагін ContentNegotiation — це ОБОВ'ЯЗКОВО для роботи з JSON
    install(ContentNegotiation) {
        json() // Дозволяє Ktor автоматично конвертувати об'єкти (Data Classes) у JSON
    }

    // 2. Налаштовуємо маршрути (можна винести в Routing.kt, але для тесту залишимо тут)
    routing {
        get("/json/kotlinx-serialization") {
            // Тепер це поверне {"hello":"world"} з правильним заголовком Content-Type: application/json
            call.respond(mapOf("hello" to "world"))
        }
    }
}
