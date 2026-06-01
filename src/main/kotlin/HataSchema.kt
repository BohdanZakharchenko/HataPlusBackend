import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.datetime
import java.time.LocalDateTime

// 1. Користувачі
object Users : Table("user") {
    val userId = integer("user_id").autoIncrement()
    val email = varchar("email", 100).uniqueIndex()
    val password = varchar("password", 200)
    val phoneNum = varchar("phone_num", 20)
    val role = varchar("role", 10).default("GUEST")
    override val primaryKey = PrimaryKey(userId)
}

// 2. Будинки (прив'язані до користувача)
object Homes : Table("home") {
    val homeId = integer("home_id").autoIncrement()
    val ownerId = integer("owner_id").references(Users.userId)
    val address = text("address") // Для адреси краще text, якщо вона довга
    override val primaryKey = PrimaryKey(homeId)
}

// 3. Кімнати (прив'язані до будинку)
object Rooms : Table("room") {
    val roomId = integer("room_id").autoIncrement()
    val homeId = integer("home_id").references(Homes.homeId)
    val name = varchar("name", 40)
    override val primaryKey = PrimaryKey(roomId)
}

// 4. Пристрої (прив'язані до кімнати)
object Devices : Table("device") {
    val deviceId = integer("device_id").autoIncrement()
    val roomId = integer("room_id").references(Rooms.roomId)
    val name = varchar("name", 100)
    val type = varchar("type", 30)
    val macAddress = varchar("mac_address", 17).uniqueIndex()
    val status = varchar("status", 20)
    val lastSeen = datetime("last_seen").nullable()

    // ДОДАЙТЕ ЦІ ДВА РЯДКИ:
    val lastTemperature = double("last_temperature").default(0.0)
    val lastHumidity = double("last_humidity").default(0.0)

    override val primaryKey = PrimaryKey(deviceId)
}

// 5. Телеметрія (дані від MQTT -> БД)
object DeviceTelemetry : Table("device_telemetry") {
    val readingId = long("reading_id").autoIncrement()
    val deviceId = integer("device_id").references(Devices.deviceId)
    val parameterType = varchar("parameter_type", 20)
    val value = double("value")
    val measuredAt = datetime("measured_at").default(LocalDateTime.now())
    override val primaryKey = PrimaryKey(readingId)
}

// 6. Команди (БД -> MQTT -> Пристрій)
object DeviceCommands : Table("device_commands") {
    val commandId = integer("command_id").autoIncrement()
    val deviceId = integer("device_id").references(Devices.deviceId)
    val commandName = varchar("command_name", 50)
    val payload = varchar("payload", 255)
    val status = varchar("status", 20)
    val createdAt = datetime("created_at").default(LocalDateTime.now())
    override val primaryKey = PrimaryKey(commandId)
}

// === НОВА ТАБЛИЦЯ: ЗАПЛАНОВАНІ ДІЇ (ТАЙМЕРИ) ===
object DeviceSchedules : Table("device_schedules") {
    val scheduleId = integer("schedule_id").autoIncrement()
    val deviceId = integer("device_id").references(Devices.deviceId)

    val action = varchar("action", 10)           // "ON" або "OFF"
    val hour = integer("hour")
    val minute = integer("minute")

    val isActive = bool("is_active").default(true)
    val createdAt = datetime("created_at").default(LocalDateTime.now())
    val lastExecuted = datetime("last_executed").nullable()

    override val primaryKey = PrimaryKey(scheduleId)
}
// === ТАБЛИЦЯ ДОСТУПУ КОРИСТУВАЧІВ ДО ПРИСТРОЇВ ===
object DeviceAccess : Table("device_access") {
    val accessId = integer("access_id").autoIncrement()

    val userId = integer("user_id").references(Users.userId)
    val deviceId = integer("device_id").references(Devices.deviceId)

    val permission = varchar("permission", 10).default("VIEW")  // NONE, VIEW, CONTROL

    override val primaryKey = PrimaryKey(accessId)

    // Унікальність: один користувач — один пристрій
    init {
        uniqueIndex(userId, deviceId)
    }
}