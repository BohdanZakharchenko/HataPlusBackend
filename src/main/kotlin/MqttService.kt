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
                    println("✅ MQTT З'єднання встановлено! Reconnect: $reconnect | URI: $serverURI")
                    // Після (пере)підключення обов'язково підписуємось заново
                    client?.subscribe("home/#")
                    println("📡 Підписка на топіки 'home/#' оновлена")
                }

                override fun connectionLost(cause: Throwable?) {
                    println("🔴 MQTT Connection LOST! Причина: ${cause?.message}")
                    cause?.printStackTrace()
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val payload = message?.toString() ?: ""
                    println("\n📥 --- НОВЕ ПОВІДОМЛЕННЯ ---")
                    println("📝 Топік: $topic")
                    println("📦 Payload (raw): $payload")
                    println("Quality of Service: ${message?.qos}")

                    when {
                        topic == "home/sensors/discovery" || topic == "home/discovery" -> {
                            println("🔍 Тип: DISCOVERY")
                            handleDiscovery(payload)
                        }

                        topic == "home/sensors/data" || topic == "home/telemetry" -> {
                            println("📊 Тип: TELEMETRY")
                            handleTelemetry(payload)
                        }

                        topic?.contains("status") == true -> {
                            println("⚙️ Тип: STATUS UPDATE")
                            handleStatus(payload, topic)
                        }

                        else -> println("ℹ️ Тип: НЕВІДОМИЙ (ігнорується)")
                    }
                    println("--- КІНЕЦЬ ПОВІДОМЛЕННЯ ---\n")
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {
                    println("📤 Доставка повідомлення завершена. ID: ${token?.messageId}")
                }
            })

            client?.connect(options)

        } catch (e: MqttException) {
            println("❌ КРИТИЧНА ПОМИЛКА MQTT: Код ${e.reasonCode} | Повідомлення: ${e.message}")
            e.printStackTrace()
        }
    }

    private fun handleDiscovery(payload: String) {
        try {
            val data = Json.decodeFromString<DiscoveryData>(payload)
            val cleanMac = data.macAddress.trim().lowercase()
            println("🔎 Аналіз Discovery: MAC [$cleanMac], Type [${data.type}]")

            val existsInDb = transaction {
                val count = Devices.select { Devices.macAddress.lowerCase() eq cleanMac }.count()
                println("🗄️ БД Перевірка: Пристрій $cleanMac знайдено $count раз(ів)")
                count > 0
            }

            if (!existsInDb) {
                discoveredDevices[data.macAddress] = Pair(data, System.currentTimeMillis())
                println("✨ ДОДАНО В DISCOVERY LIST: ${data.macAddress}. Зараз у списку: ${discoveredDevices.size}")
                cleanupOldDiscoveredDevices()
            } else {
                println("⏭️ Пропускаємо Discovery: Пристрій вже зареєстрований в БД")
            }
        } catch (e: Exception) {
            println("❌ Помилка парсингу Discovery JSON: ${e.message}")
        }
    }

    private fun handleStatus(payload: String, topic: String) {
        try {
            val macFromTopic = topic.substringAfterLast("/").lowercase()
            val newStatus = payload.trim().lowercase()
            println("📢 Статус-сигнал для [$macFromTopic] -> [$newStatus]")

            val updatedRows = transaction {
                Devices.update({ Devices.macAddress.lowerCase() eq macFromTopic }) {
                    it[status] = newStatus
                    it[lastSeen] = LocalDateTime.now()
                }
            }
            println("🗄️ Оновлено рядків у БД: $updatedRows")

            val statusUpdate = EspDeviceData(
                temperature = 0.0,
                humidity = 0.0,
                macAddress = macFromTopic,
                type = "STATUS"
            )
            broadcastToWebSockets(statusUpdate)
        } catch (e: Exception) {
            println("❌ Помилка в handleStatus: ${e.message}")
        }
    }

    private fun handleTelemetry(payload: String) {
        try {
            val data = Json.decodeFromString<EspDeviceData>(payload)
            val cleanMac = data.macAddress.trim().lowercase()

            transaction {
                val deviceRow = Devices
                    .select { Devices.macAddress.lowerCase() eq cleanMac }
                    .firstOrNull()

                if (deviceRow != null) {
                    val id = deviceRow[Devices.deviceId]
                    val now = LocalDateTime.now()

                    // 1. ЗАВЖДИ оновлюємо поточний стан пристрою для Live-перегляду [cite: 4, 5]
                    Devices.update({ Devices.deviceId eq id }) {
                        it[lastSeen] = now
                        it[status] = "online"
                        it[lastTemperature] = data.temperature
                        it[lastHumidity] = data.humidity
                    }

                    // 2. ПЕРЕВІРКА: Чи потрібно створювати новий запис в історії (Telemetry)? [cite: 10]
                    // Шукаємо останній запис для цього пристрою
                    val lastEntry = DeviceTelemetry
                        .select { DeviceTelemetry.deviceId eq id }
                        .orderBy(DeviceTelemetry.measuredAt to SortOrder.DESC)
                        .limit(1)
                        .firstOrNull()

                    val shouldInsert = if (lastEntry == null) {
                        true // Якщо записів ще немає — додаємо перший
                    } else {
                        val lastTime = lastEntry[DeviceTelemetry.measuredAt]
                        // Додаємо запис лише якщо пройшло більше 5 хвилин
                        lastTime.plusSeconds(5).isBefore(now)
                    }

                    if (shouldInsert) {
                        // Зберігаємо температуру
                        DeviceTelemetry.insert {
                            it[deviceId] = id
                            it[parameterType] = "temperature"
                            it[value] = data.temperature
                            it[measuredAt] = now
                        }
                        // Зберігаємо вологість [cite: 8]
                        DeviceTelemetry.insert {
                            it[deviceId] = id
                            it[parameterType] = "humidity"
                            it[value] = data.humidity
                            it[measuredAt] = now
                        }
                        println("📈 Історію оновлено для MAC: $cleanMac")
                    }

                    broadcastToWebSockets(data)
                }
            }
        } catch (e: Exception) {
            println("❌ Помилка обробки телеметрії: ${e.message}")
        }
    }

    private fun broadcastToWebSockets(data: EspDeviceData) {
        val activeSessionsCount = ConnectionManager.sessions.size
        println("🌐 WebSocket Broadcast: Спроба розіслати дані. Активних сесій: $activeSessionsCount")

        if (activeSessionsCount == 0) {
            println("ℹ️ WebSocket: Немає підключених клієнтів. Розсилка скасована.")
            return
        }

        val message = Json.encodeToString(data)

        CoroutineScope(Dispatchers.IO).launch {
            val deadSessions = mutableListOf<DefaultWebSocketServerSession>()
            var successCount = 0

            ConnectionManager.sessions.forEachIndexed { index, session ->
                try {
                    session.send(Frame.Text(message))
                    successCount++
                } catch (e: Exception) {
                    println("🔌 Сесія №$index виявилася мертвою: ${e.message}")
                    deadSessions.add(session)
                }
            }

            if (deadSessions.isNotEmpty()) {
                println("🧹 Видалення ${deadSessions.size} розірваних WebSocket сесій...")
                ConnectionManager.sessions.removeAll(deadSessions)
            }
            println("🎯 Розсилка завершена: $successCount успішно, ${deadSessions.size} видалено.")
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
        val list = discoveredDevices.values.map { it.first }
        println("📋 Запит списку Discovery. Знайдено активних: ${list.size}")
        return list
    }
}