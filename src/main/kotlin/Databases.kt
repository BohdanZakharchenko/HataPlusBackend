package com

import DeviceAccess
import DeviceCommands
import DeviceSchedules
import DeviceTelemetry
import Devices
import Homes
import Rooms
import Users
import io.ktor.server.application.*
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.SchemaUtils
import java.time.LocalDateTime
import kotlinx.serialization.json.Json

fun Application.configureDatabases() {
    // 1. Отримуємо налаштування з application.yaml
    val url = environment.config.propertyOrNull("postgres.url")?.getString()
        ?: "jdbc:postgresql://localhost:5432/hata_plus"
    val user = environment.config.propertyOrNull("postgres.user")?.getString() ?: "postgres"
    val password = environment.config.propertyOrNull("postgres.password")?.getString() ?: "password"

    // 2. Підключаємо Exposed до PostgreSQL
    Database.connect(
        url = url,
        driver = "org.postgresql.Driver",
        user = user,
        password = password
    )

    // 3. Робота з даними
    transaction {
        // Створюємо таблиці, якщо вони ще не існують
        SchemaUtils.create(Users, Homes, Rooms, Devices, DeviceTelemetry, DeviceCommands, DeviceSchedules,DeviceAccess)

        // Перевіряємо, чи є вже наш тестовий користувач
        val existingUser = Users.select { Users.email eq "bohdan@example.com" }.singleOrNull()

        if (existingUser == null) {
            // Використовуємо синтаксис "insert { ... } get Column", бо у вас звичайні Table

            // 1. Створюємо Користувача
            // У файлі Databases.kt всередині transaction, де створюється тестовий користувач:
            val userIdVal = Users.insert {
                it[Users.email] = "bohdan@example.com"
                it[Users.password] = "secure_password" // У реальному житті тут має бути хеш!
                it[Users.phoneNum] = "+380990000000"
                it[Users.role] = "HOST" // Робимо його господарем
            } get Users.userId

            // 2. Створюємо Будинок
            val homeIdVal = Homes.insert {
                it[ownerId] = userIdVal
                it[address] = "Ivano-Frankivsk, Ukraine"
            } get Homes.homeId

            // 3. Створюємо Кімнату
            val roomIdVal = Rooms.insert {
                it[homeId] = homeIdVal
                it[name] = "Living Room"
            } get Rooms.roomId

            // 4. Створюємо Пристрій
            Devices.insert {
                it[roomId] = roomIdVal
                it[name] = "ESP32_Local"
                it[type] = "DHT22_Sensor"
                it[macAddress] = "AA:BB:CC:DD:EE:FF"
                it[status] = "online"
                it[lastSeen] = LocalDateTime.now()
            }

            println("--- Тестову структуру HataPlus успішно ініціалізовано! ---")
        } else {
            println("--- Тестові дані вже існують у базі. ---")
        }
    }
}
