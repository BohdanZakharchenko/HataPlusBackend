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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.time.ZoneId

class MqttService(private val brokerUrl: String = "tcp://localhost:1883") {
    private var client: MqttClient? = null
    private val scheduler = Executors.newScheduledThreadPool(10)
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
        val cleanStatus = status.lowercase().trim()
        println("📡 [LWT СТАТУС] Пристрій $macAddress → $cleanStatus")

        transaction {
            Devices.update({ Devices.macAddress.upperCase() eq macAddress.uppercase() }) {
                it[Devices.status] = cleanStatus
                it[Devices.lastSeen] = LocalDateTime.now()
            }
        }

        // Явно передаємо статус
        val statusData = EspDeviceData(
            macAddress = macAddress,
            temperature = 0.0,
            humidity = 0.0,
            socketState = null,
            state = cleanStatus,           // ← головне поле
            type = "STATUS"
        )

        broadcastToWebSockets(statusData)
        println("📤 [LWT] Broadcast статусу $cleanStatus для $macAddress")
    }

    private fun handleTelemetryMessage(payload: String) {
        try {
            println("📊 [RAW] Отримано: $payload")

            val json = Json {
                ignoreUnknownKeys = true
                isLenient = true
            }

            val data = json.decodeFromString<EspDeviceData>(payload)
            val macAddress = data.macAddress.uppercase()

            println("✅ Розпарсено: MAC=$macAddress | Temp=${data.temperature} | Hum=${data.humidity}")

            transaction {
                val deviceRow = Devices.select { Devices.macAddress.upperCase() eq macAddress }.firstOrNull()

                if (deviceRow != null) {
                    val deviceId = deviceRow[Devices.deviceId]

                    // Оновлюємо поточний стан пристрою
                    Devices.update({ Devices.macAddress.upperCase() eq macAddress }) {
                        it[status] = "online"
                        it[lastSeen] = LocalDateTime.now()
                        if (data.temperature > 0) it[lastTemperature] = data.temperature
                        if (data.humidity > 0) it[lastHumidity] = data.humidity
                    }

                    // ЗАПИС В ІСТОРІЮ
                    if (data.temperature > 0) {
                        DeviceTelemetry.insert {
                            it[DeviceTelemetry.deviceId] = deviceId
                            it[DeviceTelemetry.parameterType] = "TEMPERATURE"
                            it[DeviceTelemetry.value] = data.temperature
                            it[DeviceTelemetry.measuredAt] = LocalDateTime.now()
                        }
                        println("💾 Збережено TEMPERATURE = ${data.temperature}")
                    }

                    if (data.humidity > 0) {
                        DeviceTelemetry.insert {
                            it[DeviceTelemetry.deviceId] = deviceId
                            it[DeviceTelemetry.parameterType] = "HUMIDITY"
                            it[DeviceTelemetry.value] = data.humidity
                            it[DeviceTelemetry.measuredAt] = LocalDateTime.now()
                        }
                        println("💾 Збережено HUMIDITY = ${data.humidity}")
                    }

                } else {
                    println("⚠️ Пристрій $macAddress не знайдено в БД")
                }
            }

            broadcastToWebSockets(data)

        } catch (e: Exception) {
            println("❌ Помилка обробки телеметрії: ${e.message}")
            e.printStackTrace()
        }
    }

    private fun broadcastToWebSockets(data: EspDeviceData) {
        try {
            val message = Json.encodeToString(data)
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
            println("📤 Broadcasted to ${ConnectionManager.sessions.size} clients")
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
    // === ЗАПЛАНОВАНА КОМАНДА ===
    fun scheduleCommand(deviceId: Int, macAddress: String, action: String, hour: Int, minute: Int) {
        try {
            // Використовуємо ZoneId для правильного часового поясу
            val zone = java.time.ZoneId.of("Europe/Kiev")  // або "UTC+3"
            val now = LocalDateTime.now(zone)

            var targetTime = now.withHour(hour)
                .withMinute(minute)
                .withSecond(0)
                .withNano(0)

            // Якщо час вже пройшов — переносимо на завтра
            if (targetTime.isBefore(now) || targetTime.isEqual(now)) {
                targetTime = targetTime.plusDays(1)
            }

            val delayMillis = java.time.Duration.between(now, targetTime).toMillis()

            println("⏰ [ТАЙМЕР] Заплановано: $action о $hour:$minute (через ${delayMillis / 1000 / 60} хвилин) | Поточний час: $now")

            // Зберігаємо в БД
            transaction {
                DeviceSchedules.insert {
                    it[DeviceSchedules.deviceId] = deviceId
                    it[DeviceSchedules.action] = action
                    it[DeviceSchedules.hour] = hour
                    it[DeviceSchedules.minute] = minute
                    it[DeviceSchedules.isActive] = true
                    it[DeviceSchedules.createdAt] = LocalDateTime.now()
                }
            }

            // Плануємо виконання
            // Плануємо виконання
            scheduler.schedule({
                try {
                    println("⏰ [ТАЙМЕР] === ВИКОНУЄМО === $action для $macAddress")

                    publishCommand(macAddress, action)

                    transaction {
                        DeviceSchedules.update({
                            (DeviceSchedules.deviceId eq deviceId) and
                                    (DeviceSchedules.action eq action) and
                                    (DeviceSchedules.isActive eq true)
                        }) {
                            it[DeviceSchedules.lastExecuted] = LocalDateTime.now()
                            it[DeviceSchedules.isActive] = false   // ← ДЕАКТИВУЄМО
                        }
                    }

                    println("✅ Таймер виконано і деактивовано")

                } catch (e: Exception) {
                    println("❌ Помилка виконання таймера: ${e.message}")
                }
            }, delayMillis, TimeUnit.MILLISECONDS)

        } catch (e: Exception) {
            println("❌ Помилка планування таймера: ${e.message}")
            e.printStackTrace()
        }
    }
}