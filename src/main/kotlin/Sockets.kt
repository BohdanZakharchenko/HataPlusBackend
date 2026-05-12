package com

import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import com.services.ConnectionManager

fun Application.configureSockets() {
    routing {
        // Головний робочий маршрут для додатку
        webSocket("/ws/devices") {
            ConnectionManager.sessions.add(this)
            println("📱 [WS] Клієнт підключився до /ws/devices")

            try {
                for (frame in incoming) {
                    // Можна обробляти команди від додатка пізніше
                    if (frame is Frame.Text) {
                        val text = frame.readText()
                        println("📨 Отримана команда від клієнта: $text")
                    }
                }
            } catch (e: Exception) {
                println("📱 Помилка WebSocket: ${e.message}")
            } finally {
                ConnectionManager.sessions.remove(this)
                println("📱 [WS] Клієнт відключився від /ws/devices")
            }
        }

        // Тестовий маршрут (залиште для перевірки)
        webSocket("/ws") {
            println("📱 Тестове підключення до /ws")
            for (frame in incoming) {
                if (frame is Frame.Text) {
                    val text = frame.readText()
                    outgoing.send(Frame.Text("ECHO: $text"))
                }
            }
        }
    }
}