package models

import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(val email: String, val password: String)

@Serializable
data class AuthResponse(val token: String, val user: UserInfo)

@Serializable
data class UserInfo(val userId: Int, val email: String, val role: String)