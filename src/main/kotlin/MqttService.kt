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

                    if (currentTopic == "home/sensors/discovery") {
                        handleDiscoveryMessage(payload)
                        return
                    }

                    if (currentTopic.startsWith("home/sensors/status/")) {
                        val macAddress = currentTopic.substringAfter("home/sensors/status/").uppercase()
                        handleStatusMessage(macAddress, payload)
                        return
                    }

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

    // === ПУБЛІКАЦІЯ КОМАНДИ НА ESP32 ===
    fun publishCommand(macAddress: String, statusCommand: String) {
        try {
            if (client == null || client?.isConnected == false) {
                println("❌ Помилка: Немає підключення до MQTT брокера. Команда $statusCommand для $macAddress скасована.")
                return
            }

            val payload = "{\"status\":\"$statusCommand\"}"
            // Приведення до нижнього регістру MAC для топіку, як вимагає прошивка розетки
            val topic = "home/sockets/commands/${macAddress.lowercase()}"

            val mqttMessage = MqttMessage(payload.toByteArray()).apply {
                qos = 1
                isRetained = false
            }

            client?.publish(topic, mqttMessage)
            println("🚀 [MQTT COMMAND SUCCESS] Надіслано в топік $topic -> $payload")
        } catch (e: Exception) {
            println("❌ Помилка під час публікації команди MQTT для MAC $macAddress: ${e.message}")
            e.printStackTrace()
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

        val statusData = EspDeviceData(
            macAddress = macAddress,
            temperature = 0.0,
            humidity = 0.0,
            socketState = null,
            state = cleanStatus,
            type = "STATUS"
        )

        broadcastToWebSockets(statusData)
        println("📤 [LWT] Broadcast статусу $cleanStatus для $macAddress")
    }

    private fun handleTelemetryMessage(payload: String) {
        try {
            println("📊 [RAW TELEMETRY] Отримано: $payload")

            val json = Json {
                ignoreUnknownKeys = true
                isLenient = true
            }

            val data = json.decodeFromString<EspDeviceData>(payload)
            val macAddress = data.macAddress.uppercase()

            transaction {
                val deviceRow = Devices.select { Devices.macAddress.upperCase() eq macAddress }.firstOrNull()

                if (deviceRow != null) {
                    val deviceId = deviceRow[Devices.deviceId]

                    Devices.update({ Devices.macAddress.upperCase() eq macAddress }) {
                        it[status] = "online"
                        it[lastSeen] = LocalDateTime.now()
                        if (data.temperature > 0) it[lastTemperature] = data.temperature
                        if (data.humidity > 0) it[lastHumidity] = data.humidity
                    }

                    if (data.temperature > 0) {
                        DeviceTelemetry.insert {
                            it[DeviceTelemetry.deviceId] = deviceId
                            it[DeviceTelemetry.parameterType] = "TEMPERATURE"
                            it[DeviceTelemetry.value] = data.temperature
                            it[DeviceTelemetry.measuredAt] = LocalDateTime.now()
                        }
                    }

                    if (data.humidity > 0) {
                        DeviceTelemetry.insert {
                            it[DeviceTelemetry.deviceId] = deviceId
                            it[DeviceTelemetry.parameterType] = "HUMIDITY"
                            it[DeviceTelemetry.value] = data.humidity
                            it[DeviceTelemetry.measuredAt] = LocalDateTime.now()
                        }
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
        } catch (e: Exception) {
            println("❌ Помилка broadcast через WebSocket: ${e.message}")
        }
    }

    private fun cleanupOldDiscoveredDevices() {
        val now = System.currentTimeMillis()
        val expirationTime = now - 45_000
        val iterator = discoveredDevices.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.second < expirationTime) {
                iterator.remove()
            }
        }
    }

    fun getActiveDiscoveredDevices(): List<DiscoveryData> {
        cleanupOldDiscoveredDevices()
        return discoveredDevices.values.map { it.first }
    }

    // === ПЛАНУВАННЯ ТАЙМЕРІВ ІЗ ЛОГУВАННЯМ ===
    fun scheduleCommand(deviceId: Int, macAddress: String, action: String, hour: Int, minute: Int) {
        try {
            val zone = ZoneId.of("Europe/Kiev")
            val now = LocalDateTime.now(zone)

            var targetTime = now.withHour(hour)
                .withMinute(minute)
                .withSecond(0)
                .withNano(0)

            if (targetTime.isBefore(now) || targetTime.isEqual(now)) {
                targetTime = targetTime.plusDays(1)
            }

            val delayMillis = java.time.Duration.between(now, targetTime).toMillis()
            println("⏰ [ТАЙМЕР ЗАПЛАНОВАНО] Пристрій: $macAddress | Дія: $action о $hour:$minute (Виконання через ${delayMillis / 1000 / 60} хв). Поточний серверний час: $now")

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

            scheduler.schedule({
                try {
                    println("⏰ [ТАЙМЕР СУТТЄВИЙ СТАРТ] === ВИКОНАННЯ === Дія: $action для пристрою MAC: $macAddress")

                    publishCommand(macAddress, action)

                    transaction {
                        DeviceSchedules.update({
                            (DeviceSchedules.deviceId eq deviceId) and
                                    (DeviceSchedules.action eq action) and
                                    (DeviceSchedules.isActive eq true)
                        }) {
                            it[DeviceSchedules.lastExecuted] = LocalDateTime.now()
                            it[DeviceSchedules.isActive] = false
                        }
                    }
                    println("✅ [ТАЙМЕР УСПІШНО ЗАВЕРШЕНО] Деактивовано запис розкладу для deviceId=$deviceId")

                } catch (e: Exception) {
                    println("❌ Помилка безпосереднього виконання відкладеного таймера: ${e.message}")
                    e.printStackTrace()
                }
            }, delayMillis, TimeUnit.MILLISECONDS)

        } catch (e: Exception) {
            println("❌ Критична помилка ініціалізації розкладу: ${e.message}")
            e.printStackTrace()
        }
    }
}