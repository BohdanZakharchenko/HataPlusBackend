package com

import com.services.ConnectionManager
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import models.*
import com.services.MqttService // Імпортуємо ваш сервіс
import io.ktor.server.websocket.*
import java.time.LocalDateTime
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import models.AuthRequest
import models.AuthResponse
import models.RegisterGuestRequest

fun Application.configureRouting(mqttService: MqttService) { // Додаємо параметр сервісу
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.respondText(text = "500: $cause" , status = HttpStatusCode.InternalServerError)
        }
    }

    routing {

        // 1. ВХІД ДЛЯ ВСІХ (Господар та Гість через мобільний додаток)
        post("/api/auth/login") {
            val loginReq = call.receive<AuthRequest>()

            val userFromDb = transaction {
                Users.select { (Users.email eq loginReq.email) and (Users.password eq loginReq.password) }
                    .map {
                        Triple(it[Users.userId], it[Users.email], it[Users.role])
                    }
                    .singleOrNull()
            }

            if (userFromDb != null) {
                val (id, email, role) = userFromDb
                val token = JwtConfig.generateToken(id, email, role)
                call.respond(AuthResponse(token = token, role = role, userId = id))
            } else {
                call.respond(HttpStatusCode.Unauthorized, "Невірний email або пароль")
            }
        }

// 2. ЗАХИЩЕНІ МАРШРУТИ
        authenticate("auth-jwt") {

            // РЕЄСТРАЦІЯ ГІСТЯ (Тільки Господар має доступ)
            post("/api/host/register-guest") {
                val principal = call.principal<JWTPrincipal>()
                val callerRole = principal?.payload?.getClaim("role")?.asString()

                if (callerRole != "HOST") {
                    return@post call.respond(HttpStatusCode.Forbidden, "Тільки Господар може реєструвати гостей!")
                }

                val guestReq = call.receive<RegisterGuestRequest>()

                try {
                    val guestId = transaction {
                        // Перевірка на унікальність email
                        val exists = Users.select { Users.email eq guestReq.email }.any()
                        if (exists) return@transaction null

                        Users.insert {
                            it[email] = guestReq.email
                            it[password] = guestReq.password // Теж бажано хешувати
                            it[phoneNum] = guestReq.phoneNum
                            it[role] = "GUEST" // Явно вказуємо роль гість
                        } get Users.userId
                    }

                    if (guestId != null) {
                        call.respond(HttpStatusCode.Created, mapOf("status" to "success", "guestId" to guestId))
                    } else {
                        call.respond(HttpStatusCode.Conflict, "Користувач з таким email вже існує")
                    }

                } catch (e: Exception) {
                    call.respond(HttpStatusCode.BadRequest, "Помилка реєстрації: ${e.message}")
                }
            }

            // За бажанням: сюди ж можна загорнути інші критичні ендпоінти, наприклад видалення таймерів,
            // або керування пристроями, обернувши їх перевіркою ролі, якщо гість має обмежені права.
        }

        get("/") {
            call.respondText("HataPlus API is running!")
        }

        // --- АВТОМАТИЧНИЙ ПОШУК ПРИСТРОЇВ З ФІЛЬТРАЦІЄЮ ---
        get("/api/devices/discovered") {
            val requestedType = call.request.queryParameters["type"]

            // Викликаємо метод сервісу, який спочатку видалить старі пристрої (TTL),
            // а потім поверне список тих, що залишилися в мережі.
            val list = mqttService.getActiveDiscoveredDevices()
                .filter { device ->
                    // Фільтруємо за типом, якщо він вказаний у запиті від Android
                    requestedType == null || device.type.equals(requestedType, ignoreCase = true)
                }
                .map { it.macAddress } // Повертаємо список MAC-адрес для мобільного додатка

            call.respond(list)
        }

        // --- ТЕЛЕМЕТРІЯ ---
        get("/api/telemetry/{deviceName}") {
            val deviceName = call.parameters["deviceName"] ?: return@get call.respondText("Missing name", status = HttpStatusCode.BadRequest)

            val history = transaction {
                val deviceIdFromDb = Devices
                    .slice(Devices.deviceId)
                    .select { Devices.name eq deviceName }
                    .map { it[Devices.deviceId] }
                    .firstOrNull()

                if (deviceIdFromDb == null) return@transaction null

                DeviceTelemetry
                    .select { DeviceTelemetry.deviceId eq deviceIdFromDb }
                    .orderBy(DeviceTelemetry.measuredAt to SortOrder.DESC)
                    .limit(20)
                    .map {
                        TelemetryResponse(
                            type = it[DeviceTelemetry.parameterType],
                            value = it[DeviceTelemetry.value],
                            time = it[DeviceTelemetry.measuredAt].toString()
                        )
                    }
            }

            if (history != null) call.respond(history)
            else call.respond(HttpStatusCode.NotFound, "Device not found")
        }

        // --- КІМНАТИ ТА ПРИСТРОЇ ---
        route("/api/rooms") {
            get {
                val roomsList = transaction {
                    Rooms.select { Rooms.homeId eq 1 }.map {
                        RoomDto(
                            roomId = it[Rooms.roomId],
                            homeId = it[Rooms.homeId],
                            name = it[Rooms.name]
                        )
                    }
                }
                call.respond(roomsList)
            }

            post {
                val roomData = call.receive<RoomDto>()
                val newRoom = transaction {
                    val generatedId = Rooms.insert {
                        it[homeId] = roomData.homeId
                        it[name] = roomData.name
                    } get Rooms.roomId

                    RoomDto(roomId = generatedId, homeId = roomData.homeId, name = roomData.name)
                }
                call.respond(HttpStatusCode.Created, newRoom)
            }

            get("/{roomId}/devices") {
                val roomId = call.parameters["roomId"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)

                val devices = transaction {
                    Devices.select { Devices.roomId eq roomId }.map { deviceRow ->
                        DeviceWithTelemetry(
                            deviceId = deviceRow[Devices.deviceId],
                            name = deviceRow[Devices.name],
                            type = deviceRow[Devices.type],
                            macAddress = deviceRow[Devices.macAddress], // ДОДАНО
                            lastTemperature = deviceRow[Devices.lastTemperature],
                            lastHumidity = deviceRow[Devices.lastHumidity],
                            status = deviceRow[Devices.status] ?: "offline"
                        )
                    }
                }
                call.respond(devices)
            }
        }

        post("/api/devices") {
            val deviceData = call.receive<DeviceCreateDto>()

            // 1. Перевіряємо, чи вже є такий пристрій в БД
            val existingId = transaction {
                Devices.select { Devices.macAddress eq deviceData.macAddress }
                    .map { it[Devices.deviceId] }
                    .singleOrNull()
            }

            if (existingId != null) {
                // Якщо пристрій вже є, видаляємо його з discovery (про всяк випадок)
                mqttService.discoveredDevices.remove(deviceData.macAddress)
                // Повертаємо 409 Conflict або 200 OK з існуючим ID
                return@post call.respond(HttpStatusCode.Conflict, "Пристрій з таким MAC вже додано")
            }

            // 2. Якщо пристрою немає, додаємо його
            val newId = transaction {
                Devices.insert {
                    it[roomId] = deviceData.roomId
                    it[name] = deviceData.name
                    it[type] = deviceData.type
                    it[macAddress] = deviceData.macAddress
                    it[status] = "Online"
                    it[lastSeen] = LocalDateTime.now()
                } get Devices.deviceId
            }

            // 3. Видаляємо зі списку знайдених
            mqttService.discoveredDevices.remove(deviceData.macAddress)

            call.respond(HttpStatusCode.Created, mapOf("id" to newId))
        }

        get("/api/devices/{macAddress}/history") {
            val macAddress = call.parameters["macAddress"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val period = call.request.queryParameters["period"] ?: "D"

            println("🌐 HISTORY REQUEST: MAC=$macAddress, period=$period")

            val history = transaction {
                val deviceId = Devices
                    .slice(Devices.deviceId)
                    .select { Devices.macAddress.lowerCase() eq macAddress.lowercase() }
                    .map { it[Devices.deviceId] }
                    .firstOrNull()

                if (deviceId == null) {
                    println("❌ Пристрій з MAC $macAddress не знайдено")
                    return@transaction emptyList<TelemetryResponse>()
                }

                val startTime = when (period.lowercase()) {
                    "D", "day" -> LocalDateTime.now().withHour(0).withMinute(0).withSecond(0) // тільки сьогодні з 00:00
                    "W", "week" -> LocalDateTime.now().minusWeeks(1)
                    "M", "month" -> LocalDateTime.now().minusMonths(1)
                    else -> LocalDateTime.now().withHour(0).withMinute(0).withSecond(0)
                }

                DeviceTelemetry
                    .select {
                        (DeviceTelemetry.deviceId eq deviceId) and
                                (DeviceTelemetry.measuredAt greaterEq startTime)
                    }
                    .orderBy(DeviceTelemetry.measuredAt to SortOrder.ASC)
                    .map {
                        TelemetryResponse(
                            type = it[DeviceTelemetry.parameterType],
                            value = it[DeviceTelemetry.value],
                            time = it[DeviceTelemetry.measuredAt].toString()
                        )
                    }
            }

            println("📊 Повертаємо ${history.size} записів за період $period")
            call.respond(history)
        }

        // --- КЕРУВАННЯ АКТУАТОРАМИ (РОЗЕТКОЮ) ---
        post("/api/devices/command") {
            try {
                val commandRequest = call.receive<DeviceCommandRequest>()
                println("📥 Отримано команду: ${commandRequest.command} | payload=${commandRequest.payload}")

                val macAddress = transaction {
                    Devices.select { Devices.deviceId eq commandRequest.deviceId }
                        .map { it[Devices.macAddress] }
                        .firstOrNull()
                } ?: return@post call.respond(HttpStatusCode.NotFound, "Device not found")

                when (commandRequest.command.uppercase()) {
                    "TOGGLE", "ON", "OFF" -> {
                        val status = when (commandRequest.command.uppercase()) {
                            "TOGGLE" -> if (commandRequest.payload.uppercase() == "ON") "ON" else "OFF"
                            else -> commandRequest.command.uppercase()
                        }
                        mqttService.publishCommand(macAddress, status)
                    }

                    "SCHEDULE" -> {
                        val parts = commandRequest.payload.split("|")
                        if (parts.size == 2) {
                            val action = parts[0].uppercase() // ON або OFF
                            val timeParts = parts[1].split(":")

                            if (timeParts.size == 2) {
                                val hour = timeParts[0].toIntOrNull() ?: 0
                                val minute = timeParts[1].toIntOrNull() ?: 0

                                mqttService.scheduleCommand(
                                    deviceId = commandRequest.deviceId,
                                    macAddress = macAddress,
                                    action = action,
                                    hour = hour,
                                    minute = minute
                                )
                            }
                        }
                    }

                    else -> {
                        mqttService.publishCommand(macAddress, commandRequest.payload)
                    }
                }

                // Зберігаємо в історію команд
                transaction {
                    DeviceCommands.insert {
                        it[deviceId] = commandRequest.deviceId
                        it[commandName] = commandRequest.command
                        it[payload] = commandRequest.payload
                        it[status] = "SENT"
                        it[createdAt] = LocalDateTime.now()
                    }
                }

                call.respond(HttpStatusCode.OK, mapOf("status" to "success"))

            } catch (e: Exception) {
                println("❌ Помилка обробки команди: ${e.message}")
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
            }
        }

        get("/api/devices/{deviceId}/schedules") {
            val deviceId = call.parameters["deviceId"]?.toIntOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest)

            val schedules = transaction {
                DeviceSchedules.select {
                    (DeviceSchedules.deviceId eq deviceId) and
                            (DeviceSchedules.isActive eq true)
                }
                    .map {
                        ScheduledActionResponse(
                            id = it[DeviceSchedules.scheduleId],
                            action = it[DeviceSchedules.action],
                            time = "${it[DeviceSchedules.hour].toString().padStart(2, '0')}:${it[DeviceSchedules.minute].toString().padStart(2, '0')}"
                        )
                    }
            }
            call.respond(schedules)
        }

        delete("/api/devices/schedules/{scheduleId}") {
            val scheduleId = call.parameters["scheduleId"]?.toIntOrNull()
                ?: return@delete call.respond(HttpStatusCode.BadRequest)

            val deleted = transaction {
                DeviceSchedules.deleteWhere { DeviceSchedules.scheduleId eq scheduleId }
            }

            if (deleted > 0) {
                call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
            } else {
                call.respond(HttpStatusCode.NotFound, mapOf("error" to "Schedule not found"))
            }
        }

    }
}