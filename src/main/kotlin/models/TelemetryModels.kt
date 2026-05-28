package models

import kotlinx.serialization.Serializable

@Serializable
data class EspDeviceData(
    val temperature: Double = 0.0,
    val humidity: Double = 0.0,
    val macAddress: String,
    val type: String = "SENSOR",
    val socketState: Boolean? = null,
    val state: String? = null          // ← Додаємо для підтримки твоєї прошивки
)

/**
 * Модель для відправки історії показників
 */
@Serializable
data class TelemetryResponse(
    val type: String,
    val value: Double,
    val time: String
)

@Serializable
data class ScheduledActionResponse(
    val id: Int,
    val action: String,
    val time: String
)