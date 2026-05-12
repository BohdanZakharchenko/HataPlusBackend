package models

import kotlinx.serialization.Serializable

@Serializable
data class EspDeviceData(
    val temperature: Double,
    val humidity: Double,
    val macAddress: String,
    val type: String = "SENSOR"
)

/**
 * Модель для відправки історії показників (п. 8 User-stories)
 */
@Serializable
data class TelemetryResponse(
    val type: String,
    val value: Double,
    val time: String // ISO-дата для відображення графіків
)