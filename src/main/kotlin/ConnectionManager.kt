package com.services

import io.ktor.server.websocket.*
import java.util.*
import java.util.concurrent.ConcurrentHashMap

object ConnectionManager {
    // Зберігаємо всі активні сесії додатків
    val sessions = Collections.newSetFromMap(ConcurrentHashMap<DefaultWebSocketServerSession, Boolean>())
}