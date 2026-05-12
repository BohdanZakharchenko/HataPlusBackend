package models

import kotlinx.serialization.Serializable

@Serializable
data class RoomDto(
    val roomId: Int? = null,
    val homeId: Int,
    val name: String
)