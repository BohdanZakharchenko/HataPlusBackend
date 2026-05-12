package models


import kotlinx.serialization.Serializable
@Serializable
data class DeviceDto(
    val deviceId: Int? = null,
    val roomId: Int,
    val name: String,
    val type: String, // "SENSOR" або "SOCKET"
    val macAddress: String,
    val status: String = "offline"
)

@Serializable
data class DeviceWithTelemetry(
    val deviceId: Int,
    val name: String,
    val type: String,
    val status: String, // "online" або "offline"
    val lastTemperature: Double? = null,
    val lastHumidity: Double? = null,
    val macAddress: String,
    val socketState: Boolean? = null // true - ввімкнено, false - вимкнено
)

@Serializable
data class DeviceCommandRequest(
    val deviceId: Int,
    val command: String, // "TOGGLE", "SET_TIMER"[cite: 1]
    val payload: String
)

@Serializable
data class DeviceCreateDto(
    val roomId: Int,
    val name: String,
    val type: String,
    val macAddress: String
)

@Serializable
data class DiscoveryData(
    val macAddress: String,
    val type: String
)