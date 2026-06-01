package com

import com.services.AccessControl
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import models.*
import com.services.MqttService
import java.time.LocalDateTime
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq

fun Application.configureRouting(mqttService: MqttService) {
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            println("❌ Критичний збій обробки маршруту: ${cause.message}")
            cause.printStackTrace()
            call.respondText(text = "500 Internal Server Error: ${cause.message}", status = HttpStatusCode.InternalServerError)
        }
    }

    routing {
        // Публічний логін
        post("/api/auth/login") {
            val loginReq = call.receive<AuthRequest>()
            val userFromDb = transaction {
                Users.select { (Users.email eq loginReq.email) and (Users.password eq loginReq.password) }
                    .map { Triple(it[Users.userId], it[Users.email], it[Users.role]) }
                    .singleOrNull()
            }

            if (userFromDb != null) {
                val (id, email, role) = userFromDb
                val token = JwtConfig.generateToken(id, email, role)
                println("🔑 GENERATED TOKEN for user $id, role='$role'")
                call.respond(AuthResponse(token = token, role = role, userId = id))
            } else {
                call.respond(HttpStatusCode.Unauthorized, "Невірний email або пароль")
            }
        }

        // Захищені маршрути
        authenticate("auth-jwt") {
            get("/") {
                call.respondText("HataPlus API is running!")
            }

//            post("/api/host/register-guest") {
//                val principal = call.principal<JWTPrincipal>() ?: return@post call.respond(HttpStatusCode.Unauthorized)
//                val callerRole = principal.payload.getClaim("role").asString()
//
//                if (callerRole != "HOST") {
//                    return@post call.respond(HttpStatusCode.Forbidden, "Тільки Господар може реєструвати гостей!")
//                }
//
//                val guestReq = call.receive<RegisterGuestRequest>()
//                try {
//                    val guestId = transaction {
//                        val exists = Users.select { Users.email eq guestReq.email }.any()
//                        if (exists) return@transaction null
//
//                        Users.insert {
//                            it[email] = guestReq.email
//                            it[password] = guestReq.password
//                            it[phoneNum] = guestReq.phoneNum
//                            it[role] = "GUEST"
//                        } get Users.userId
//                    }
//
//                    if (guestId != null) {
//                        call.respond(HttpStatusCode.Created, mapOf("status" to "success", "guestId" to guestId))
//                    } else {
//                        call.respond(HttpStatusCode.Conflict, "Користувач з таким email вже існує")
//                    }
//                } catch (e: Exception) {
//                    call.respond(HttpStatusCode.BadRequest, "Помилка реєстрації: ${e.message}")
//                }
//            }
            // Знайдіть у вашому Routing.kt блок authenticate("auth-jwt") і додайте/замініть маршрут:

            post("/api/auth/register-guest") {
                val principal = call.principal<JWTPrincipal>()
                    ?: return@post call.respond(HttpStatusCode.Unauthorized, "Неавторизовано")

                val userRole = principal.payload.getClaim("role").asString()!!

                // Перевірка: тільки HOST може реєструвати гостей
                if (userRole != "HOST") {
                    return@post call.respond(HttpStatusCode.Forbidden, "Тільки власник будинку може реєструвати гостей")
                }

                val request = call.receive<RegisterGuestRequest>()

                try {
                    val result = transaction {
                        // 1. Перевіряємо чи такий користувач вже існує
                        val exists = Users.select { Users.email eq request.email }.any()
                        if (exists) return@transaction null

                        // 2. Створюємо обліковий запис гостя
                        val newGuestId = Users.insert {
                            it[email] = request.email
                            it[password] = request.password // У продакшені рекомендується хешувати
                            it[phoneNum] = request.phoneNum
                            it[role] = "GUEST"
                        }[Users.userId]

                        // 3. Надаємо доступ до обраних пристроїв
                        request.deviceAccesses.forEach { access ->
                            DeviceAccess.insert {
                                it[userId] = newGuestId
                                it[deviceId] = access.deviceId
                                it[permission] = access.permission.uppercase()
                            }
                        }
                        newGuestId
                    }

                    if (result != null) {
                        call.respondText(
                            text = "Гостя успішно зареєстровано",
                            status = HttpStatusCode.Created
                        )
                    } else {
                        call.respondText(
                            text = "Користувач з таким Email вже існує",
                            status = HttpStatusCode.BadRequest
                        )

                    }

                } catch (e: Exception) {
                    println("❌ Помилка при реєстрації гостя: ${e.message}")
                    call.respond(HttpStatusCode.InternalServerError, "Помилка сервера: ${e.message}")
                }
            }

            get("/api/devices/discovered") {
                val requestedType = call.request.queryParameters["type"]
                val list = mqttService.getActiveDiscoveredDevices()
                    .filter { requestedType == null || it.type.equals(requestedType, ignoreCase = true) }
                    .map { it.macAddress }
                call.respond(list)
            }

            post("/api/devices") {
                val principal = call.principal<JWTPrincipal>() ?: return@post call.respond(HttpStatusCode.Unauthorized)
                val userRole = principal.payload.getClaim("role").asString()!!

                if (userRole != "HOST") return@post call.respond(HttpStatusCode.Forbidden, "Тільки господар може додавати пристрої")

                val deviceData = call.receive<DeviceCreateDto>()
                val existingId = transaction {
                    Devices.select { Devices.macAddress eq deviceData.macAddress }
                        .map { it[Devices.deviceId] }.singleOrNull()
                }

                if (existingId != null) {
                    mqttService.discoveredDevices.remove(deviceData.macAddress)
                    return@post call.respond(HttpStatusCode.Conflict, "Пристрій з таким MAC вже додано")
                }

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

                mqttService.discoveredDevices.remove(deviceData.macAddress)
                call.respond(HttpStatusCode.Created, mapOf("id" to newId))
            }

            get("/api/telemetry/{deviceName}") {
                val principal = call.principal<JWTPrincipal>() ?: return@get call.respond(HttpStatusCode.Unauthorized)
                val userId = principal.payload.getClaim("userId").asInt()!!
                val deviceName = call.parameters["deviceName"] ?: return@get call.respondText("Missing name", status = HttpStatusCode.BadRequest)

                val history = transaction {
                    val deviceIdFromDb = Devices
                        .slice(Devices.deviceId)
                        .select { Devices.name eq deviceName }
                        .map { it[Devices.deviceId] }
                        .firstOrNull() ?: return@transaction null

                    if (!AccessControl.canView(userId, deviceIdFromDb)) {
                        return@transaction null
                    }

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
                else call.respond(HttpStatusCode.NotFound, "Device not found or no access")
            }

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
                    val principal = call.principal<JWTPrincipal>() ?: return@post call.respond(HttpStatusCode.Unauthorized)
                    val userRole = principal.payload.getClaim("role").asString()!!

                    if (userRole != "HOST") return@post call.respond(HttpStatusCode.Forbidden, "Тільки господар може створювати кімнати")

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

//                get("/{roomId}/devices") {
//                    val principal = call.principal<JWTPrincipal>()
//                        ?: return@get call.respond(HttpStatusCode.Unauthorized)
//
//                    val userId = principal.payload.getClaim("userId").asInt()
//                        ?: principal.payload.getClaim("id").asInt()
//                        ?: return@get call.respond(HttpStatusCode.BadRequest, "Missing user ID in token")
//
//                    val userRole = principal.payload.getClaim("role").asString() ?: "GUEST"
//                    val roomId = call.parameters["roomId"]?.toIntOrNull()
//                        ?: return@get call.respond(HttpStatusCode.BadRequest, "Invalid room ID")
//
//                    val roomHomeId = transaction {
//                        Rooms
//                            .slice(Rooms.homeId)
//                            .select { Rooms.roomId eq roomId }
//                            .map { it[Rooms.homeId] }
//                            .firstOrNull()
//                    } ?: return@get call.respond(HttpStatusCode.NotFound, "Room not found")
//
//                    val canSeeAllDevices =
//                        userRole.equals("HOST", ignoreCase = true) ||
//                                AccessControl.isHomeOwner(userId, roomHomeId)
//
//                    val devicesInRoom = transaction {
//                        Devices.select { Devices.roomId eq roomId }.map { deviceRow ->
//                            DeviceWithTelemetry(
//                                deviceId = deviceRow[Devices.deviceId],
//                                name = deviceRow[Devices.name],
//                                type = deviceRow[Devices.type],
//                                macAddress = deviceRow[Devices.macAddress],
//                                lastTemperature = deviceRow[Devices.lastTemperature],
//                                lastHumidity = deviceRow[Devices.lastHumidity],
//                                status = deviceRow[Devices.status] ?: "offline"
//                            )
//                        }
//                    }
//
//                    val filteredDevices = if (canSeeAllDevices) {
//                        devicesInRoom
//                    } else {
//                        devicesInRoom.filter { device ->
//                            AccessControl.getUserPermission(userId, device.deviceId) != "NONE"
//                        }
//                    }
//
//                    call.respond(filteredDevices)
//                }

                get("/{roomId}/devices") {
                    val principal = call.principal<JWTPrincipal>()
                        ?: return@get call.respond(HttpStatusCode.Unauthorized)

                    val userId = principal.payload.getClaim("userId").asInt()
                        ?: principal.payload.getClaim("id").asInt()
                        ?: return@get call.respond(HttpStatusCode.BadRequest, "Missing user ID in token")

                    val userRole = principal.payload.getClaim("role").asString() ?: "GUEST"
                    val roomId = call.parameters["roomId"]?.toIntOrNull()
                        ?: return@get call.respond(HttpStatusCode.BadRequest, "Invalid room ID")

                    val roomHomeId = transaction {
                        Rooms.slice(Rooms.homeId)
                            .select { Rooms.roomId eq roomId }
                            .map { it[Rooms.homeId] }
                            .firstOrNull()
                    } ?: return@get call.respond(HttpStatusCode.NotFound, "Room not found")

                    val isHost = userRole.equals("HOST", ignoreCase = true)
                    val isHomeOwner = AccessControl.isHomeOwner(userId, roomHomeId)
                    val canSeeAllDevices = isHost || isHomeOwner

                    println("🔍 [ACCESS DEBUG] UserId=$userId | Role='$userRole' | isHost=$isHost | isHomeOwner=$isHomeOwner | canSeeAll=$canSeeAllDevices | Room=$roomId")

                    val devicesInRoom = transaction {
                        Devices.select { Devices.roomId eq roomId }.map { deviceRow ->
                            val devId = deviceRow[Devices.deviceId]
                            val devName = deviceRow[Devices.name]
                            DeviceWithTelemetry(
                                deviceId = devId,
                                name = devName,
                                type = deviceRow[Devices.type],
                                macAddress = deviceRow[Devices.macAddress],
                                lastTemperature = deviceRow[Devices.lastTemperature],
                                lastHumidity = deviceRow[Devices.lastHumidity],
                                status = deviceRow[Devices.status] ?: "offline"
                            )
                        }
                    }

                    val filteredDevices = if (canSeeAllDevices) {
                        println("✅ [ACCESS] Повний доступ для HOST/власника")
                        devicesInRoom
                    } else {
                        println("🔒 [ACCESS] Фільтрація для GUEST user=$userId")
                        devicesInRoom.filter { device ->
                            val perm = AccessControl.getUserPermission(userId, device.deviceId)
                            println("   └─ Device ${device.deviceId} (${device.name}) → Permission='$perm'")
                            perm != "NONE"
                        }
                    }

                    println("📊 [ACCESS] Повернено ${filteredDevices.size} пристроїв з ${devicesInRoom.size} (User $userId)")

                    call.respond(filteredDevices)
                }
            }

            get("/api/devices/{macAddress}/history") {
                val principal = call.principal<JWTPrincipal>() ?: return@get call.respond(HttpStatusCode.Unauthorized)
                val userId = principal.payload.getClaim("userId").asInt()!!
                val userRole = principal.payload.getClaim("role").asString() ?: "GUEST"

                val macAddress = call.parameters["macAddress"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                val period = call.request.queryParameters["period"] ?: "D"

                val history = transaction {
                    val deviceId = Devices.slice(Devices.deviceId)
                        .select { Devices.macAddress.lowerCase() eq macAddress.lowercase() }
                        .map { it[Devices.deviceId] }
                        .firstOrNull() ?: return@transaction emptyList<TelemetryResponse>()

                    if (userRole == "HOST" || AccessControl.canView(userId, deviceId)) {
                        val startTime = when (period.lowercase()) {
                            "D", "day" -> LocalDateTime.now().withHour(0).withMinute(0).withSecond(0)
                            "W", "week" -> LocalDateTime.now().minusWeeks(1)
                            "M", "month" -> LocalDateTime.now().minusMonths(1)
                            else -> LocalDateTime.now().withHour(0).withMinute(0).withSecond(0)
                        }

                        DeviceTelemetry
                            .select { (DeviceTelemetry.deviceId eq deviceId) and (DeviceTelemetry.measuredAt greaterEq startTime) }
                            .orderBy(DeviceTelemetry.measuredAt to SortOrder.ASC)
                            .map {
                                TelemetryResponse(
                                    type = it[DeviceTelemetry.parameterType],
                                    value = it[DeviceTelemetry.value],
                                    time = it[DeviceTelemetry.measuredAt].toString()
                                )
                            }
                    } else {
                        emptyList()
                    }
                }
                call.respond(history)
            }

            // === КЕРУВАННЯ РОЗЕТКОЮ ТА ПЛАНУВАННЯ З ЛОГАМИ ===
            // 1. Оновлений ендпоінт відправки команд
            post("/api/devices/command") {
                val principal = call.principal<JWTPrincipal>() ?: return@post call.respond(HttpStatusCode.Unauthorized)

                val userId = principal.payload.getClaim("userId").asInt()
                    ?: principal.payload.getClaim("id").asInt()
                    ?: return@post call.respond(HttpStatusCode.BadRequest, "Missing user ID in token")

                val userRole = principal.payload.getClaim("role").asString() ?: "GUEST"

                try {
                    val commandRequest = call.receive<DeviceCommandRequest>()
                    println("📥 [REST COMMAND API] Отримано запит: deviceId=${commandRequest.deviceId}, command=${commandRequest.command} від userId=$userId ($userRole)")

                    // Дозволяємо команду, якщо користувач HOST АБО якщо canControl повернув true
                    val hasAccess = userRole == "HOST" || AccessControl.canControl(userId, commandRequest.deviceId)

                    if (!hasAccess) {
                        println("⛔ [REST COMMAND ACCESS DENIED] Користувач userId=$userId ($userRole) не має прав CONTROL для пристрою deviceId=${commandRequest.deviceId}")
                        return@post call.respond(HttpStatusCode.Forbidden, "Недостатньо прав для керування цим пристроєм")
                    }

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
                                val action = parts[0].uppercase()
                                val timeParts = parts[1].split(":")
                                if (timeParts.size == 2) {
                                    val hour = timeParts[0].toIntOrNull() ?: 0
                                    val minute = timeParts[1].toIntOrNull() ?: 0
                                    mqttService.scheduleCommand(commandRequest.deviceId, macAddress, action, hour, minute)
                                }
                            }
                        }
                        else -> mqttService.publishCommand(macAddress, commandRequest.payload)
                    }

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
                    println("❌ [COMMAND PROCESSING CRASH] Помилка: ${e.message}")
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
                }
            }

// 2. Оновлений ендпоінт отримання розкладів
            get("/api/devices/{deviceId}/schedules") {
                val principal = call.principal<JWTPrincipal>() ?: return@get call.respond(HttpStatusCode.Unauthorized)

                val userId = principal.payload.getClaim("userId").asInt()
                    ?: principal.payload.getClaim("id").asInt()
                    ?: return@get call.respond(HttpStatusCode.BadRequest, "Missing user ID in token")

                val userRole = principal.payload.getClaim("role").asString() ?: "GUEST"
                val deviceId = call.parameters["deviceId"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)

                // Дозволяємо перегляд розкладів, якщо користувач HOST АБО якщо canView повернув true
                val hasAccess = userRole == "HOST" || AccessControl.canView(userId, deviceId)

                if (!hasAccess) {
                    println("⛔ [SCHEDULE ACCESS DENIED] Користувач userId=$userId ($userRole) не має прав перегляду розкладів для пристрою $deviceId")
                    return@get call.respond(HttpStatusCode.Forbidden, "Немає доступу до розкладів цього пристроєм")
                }

                val schedules = transaction {
                    DeviceSchedules.select {
                        (DeviceSchedules.deviceId eq deviceId) and (DeviceSchedules.isActive eq true)
                    }.map {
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
                val principal = call.principal<JWTPrincipal>() ?: return@delete call.respond(HttpStatusCode.Unauthorized)
                val userId = principal.payload.getClaim("userId").asInt()!!
                val userRole = principal.payload.getClaim("role").asString()!!
                val scheduleId = call.parameters["scheduleId"]?.toIntOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest)

                val hasAccess = transaction {
                    val deviceId = DeviceSchedules
                        .slice(DeviceSchedules.deviceId)
                        .select { DeviceSchedules.scheduleId eq scheduleId }
                        .map { it[DeviceSchedules.deviceId] }
                        .firstOrNull()

                    deviceId != null && (userRole == "HOST" || AccessControl.canControl(userId, deviceId))
                }

                if (!hasAccess) {
                    return@delete call.respond(HttpStatusCode.Forbidden, "Недостатньо прав для видалення цього розкладу")
                }

                val deleted = transaction {
                    DeviceSchedules.deleteWhere { DeviceSchedules.scheduleId eq scheduleId }
                }

                if (deleted > 0) call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
                else call.respond(HttpStatusCode.NotFound, mapOf("error" to "Schedule not found"))
            }
        }
    }
}