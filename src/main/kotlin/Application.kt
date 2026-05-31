package com

import com.services.MqttService
import io.ktor.server.application.*
import io.ktor.server.websocket.* // 1. Обов'язково додай цей імпорт
import java.time.Duration

fun main(args: Array<String>) {
    io.ktor.server.netty.EngineMain.main(args)
}

fun Application.module() {
    // 2. ВСТАНОВЛЮЄМО ПІДТРИМКУ WEBSOCKETS
    // Це має бути зроблено ДО того, як запрацює роутинг
    install(WebSockets) {
        pingPeriod = Duration.ofSeconds(15)
        timeout = Duration.ofSeconds(15)
        maxFrameSize = Long.MAX_VALUE
        masking = false
    }

    configureSerialization()
    configureDatabases()
    com.services.TerminalUserService.startListening()
    configureSecurity()
    configureHTTP()

    // Якщо у тебе є функція configureSockets(), переконайся, що вона всередині робить install(WebSockets)
    // Якщо ні — залиш install(WebSockets) прямо тут, як я написав вище.
    configureSockets()

    val mqttService = MqttService(brokerUrl = "tcp://localhost:1883")
    mqttService.connect()

    configureRouting(mqttService)
}
