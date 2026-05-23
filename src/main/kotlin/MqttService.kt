package com.services

import io.ktor.server.websocket.*
import kotlinx.serialization.encodeToString
import models.EspDeviceData
import models.DiscoveryData
import models.*
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import io.ktor.websocket.*

class MqttService(private val brokerUrl: String = "tcp://localhost:1883") {
    private var client: MqttClient? = null

    val discoveredDevices = ConcurrentHashMap<String, Pair<DiscoveryData, Long>>()

    fun connect() {
        try {
            val clientId = "HataPlusBackendServer"
            println("🔌 Спроба підключення до MQTT брокера: $brokerUrl з ID: $clientId")

            client = MqttClient(brokerUrl, clientId, MemoryPersistence())

            val options = MqttConnectOptions().apply {
                isCleanSession = true
                connectionTimeout = 15
                keepAliveInterval = 60
                isAutomaticReconnect = true
            }

            client?.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    println("✅ MQTT з'єднання встановлено успішно! Reconnect: $reconnect")
                    // Підписуємося на всі потрібні топіки: телеметрія, пошук пристроїв та статус
                    client?.subscribe("home/sensors/data", 1)
                    client?.subscribe("home/sensors/discovery", 1)
                    client?.subscribe("home/sensors/status/+", 1)
                    println("📡 Підписка на топіки оформлена")
                }

                override fun connectionLost(cause: Throwable?) {
                    println("⚠️ З'єднання з MQTT брокером втрачено: ${cause?.message}")
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val payload = message?.payload?.let { String(it) } ?: return
                    val currentTopic = topic ?: return

                    // Обробка Discovery
                    if (currentTopic == "home/sensors/discovery") {
                        handleDiscoveryMessage(payload)
                        return
                    }



                    // Обробка статусів LWT (online/offline)
                    if (currentTopic.startsWith("home/sensors/status/")) {
                        val macAddress = currentTopic.substringAfter("home/sensors/status/").uppercase()
                        handleStatusMessage(macAddress, payload)
                        return
                    }

                    // Обробка даних телеметрії (датчики та стан розетки)
                    if (currentTopic == "home/sensors/data") {
                        handleTelemetryMessage(payload)
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })

            client?.connect(options)

        } catch (e: Exception) {
            println("❌ Помилка ініціалізації MQTT Клієнта: ${e.message}")
            e.printStackTrace()
        }
    }

    // === НОВИЙ МЕТОД: ВІДПРАВКА КОМАНДИ НА ESP32 ===
    fun publishCommand(macAddress: String, statusCommand: String) {
        try {
            if (client == null || client?.isConnected == false) {
                println("❌ Немає підключення до MQTT брокера. Команда скасована.")
                return
            }

            // Формуємо JSON {"status": "ON"} або {"status": "OFF"}
            val payload = "{\"status\":\"$statusCommand\"}"
            // Топік відповідно до прошивки: home/sockets/commands/esp32-socket-001
            val topic = "home/sockets/commands/${macAddress.lowercase()}"

            val mqttMessage = MqttMessage(payload.toByteArray()).apply {
                qos = 1
                isRetained = false
            }

            client?.publish(topic, mqttMessage)
            println("🚀 [MQTT Команда] Надіслано в топік $topic -> $payload")
        } catch (e: Exception) {
            println("❌ Помилка під час публікації команди MQTT: ${e.message}")
        }
    }

    private fun handleDiscoveryMessage(payload: String) {
        try {
            val data = Json.decodeFromString<DiscoveryData>(payload)
            val cleanedMac = data.macAddress.uppercase()
            val cleanedData = data.copy(macAddress = cleanedMac)

            discoveredDevices[cleanedMac] = Pair(cleanedData, System.currentTimeMillis())
            println("✨ [Discovery] Знайдено пристрій: MAC=$cleanedMac, Type=${data.type}")
            cleanupOldDiscoveredDevices()
        } catch (e: Exception) {
            println("❌ Помилка парсингу Discovery JSON: ${e.message}")
        }
    }

    private fun handleStatusMessage(macAddress: String, status: String) {
        println("📡 [LWT СТАТУС] Пристрій $macAddress звіт про стан: $status")
        transaction {
            Devices.update({ Devices.macAddress eq macAddress }) {
                it[Devices.status] = status
                it[Devices.lastSeen] = LocalDateTime.now()
            }
        }
        // Можна додатково сповістити додаток через WebSocket про зміну статусу
    }

    private fun handleTelemetryMessage(payload: String) {
        try {
            println("📊 [Телеметрія] Отримано: $payload")

            // Використовуємо Json з налаштуванням ігнорування невідомих ключів
            val json = Json {
                ignoreUnknownKeys = true
                isLenient = true
            }

            val telemetry = json.decodeFromString<EspDeviceData>(payload)
            val macAddress = telemetry.macAddress.uppercase()

            println("✅ Успішно розпарсено: MAC=$macAddress, Type=${telemetry.type}, Socket=${telemetry.socketState}")

            transaction {
                val deviceRow = Devices.select { Devices.macAddress.upperCase() eq macAddress }.firstOrNull()

                if (deviceRow != null) {
                    Devices.update({ Devices.macAddress.upperCase() eq macAddress }) {
                        it[status] = "online"
                        it[lastSeen] = LocalDateTime.now()

                        if (telemetry.temperature > 0.0) it[lastTemperature] = telemetry.temperature
                        if (telemetry.humidity > 0.0) it[lastHumidity] = telemetry.humidity
                        // Якщо є socketState — можна оновлювати, якщо додаси колонку
                    }
                    println("✅ Оновлено пристрій у БД: $macAddress")
                } else {
                    println("⚠️ Пристрій $macAddress не знайдено в БД")
                }
            }

            // Додаємо розетку в discovered, щоб вона з'являлася в списку
            if (telemetry.type.contains("SOCKET", ignoreCase = true)) {
                discoveredDevices[macAddress] = Pair(
                    DiscoveryData(macAddress = macAddress, type = "SOCKET"),
                    System.currentTimeMillis()
                )
            }

            broadcastToWebSockets(telemetry)

        } catch (e: Exception) {
            println("❌ Помилка обробки телеметрії: ${e.message}")
            e.printStackTrace()
        }
    }

    private fun broadcastToWebSockets(data: EspDeviceData) {
        try {
            val message = Json.encodeToString(data)   // перетворюємо об'єкт у JSON-рядок
            CoroutineScope(Dispatchers.IO).launch {
                val deadSessions = mutableListOf<WebSocketServerSession>()

                ConnectionManager.sessions.forEach { session ->
                    try {
                        session.send(Frame.Text(message))
                    } catch (e: Exception) {
                        deadSessions.add(session)
                    }
                }

                if (deadSessions.isNotEmpty()) {
                    ConnectionManager.sessions.removeAll(deadSessions)
                }
            }
        } catch (e: Exception) {
            println("❌ Помилка broadcast: ${e.message}")
        }
    }

    private fun cleanupOldDiscoveredDevices() {
        val now = System.currentTimeMillis()
        val expirationTime = now - 45_000
        val iterator = discoveredDevices.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.second < expirationTime) {
                println("🕒 ТАЙМАУТ: Пристрій ${entry.key} видалено зі списку Discovery (немає сигналу >45с)")
                iterator.remove()
            }
        }
    }

    fun getActiveDiscoveredDevices(): List<DiscoveryData> {
        cleanupOldDiscoveredDevices() // Очищаємо перед поверненням
        return discoveredDevices.values.map { it.first }
    }
}