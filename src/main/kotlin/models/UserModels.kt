package models

import kotlinx.serialization.Serializable

@Serializable
data class AuthRequest(val email: String, val password: String)

@Serializable
data class AuthResponse(val token: String, val role: String, val userId: Int)

@Serializable
data class DeviceAccessRequest(
    val deviceId: Int,
    val permission: String
)

@Serializable
data class RegisterGuestRequest(
    val email: String,
    val password: String,
    val phoneNum: String,
    val deviceAccesses: List<DeviceAccessRequest>
)