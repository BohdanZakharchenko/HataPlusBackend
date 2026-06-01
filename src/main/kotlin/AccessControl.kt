package com.services

import Rooms
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction

object AccessControl {

    fun getUserPermission(userId: Int, deviceId: Int): String {
        return transaction {
            DeviceAccess.select {
                (DeviceAccess.userId eq userId) and (DeviceAccess.deviceId eq deviceId)
            }.map { it[DeviceAccess.permission] }.firstOrNull() ?: "NONE"
        }
    }

    fun canView(userId: Int, deviceId: Int): Boolean {
        return isHomeOwnerOfDevice(userId, deviceId) ||
                hasPermission(userId, deviceId, listOf("VIEW", "CONTROL"))
    }

    fun canControl(userId: Int, deviceId: Int): Boolean {
        return isHomeOwnerOfDevice(userId, deviceId) ||
                hasPermission(userId, deviceId, listOf("CONTROL"))
    }

    private fun isHomeOwnerOfDevice(userId: Int, deviceId: Int): Boolean {
        return transaction {
            val homeId = Devices
                .innerJoin(Rooms)
                .slice(Rooms.homeId)
                .select { Devices.deviceId eq deviceId }
                .map { it[Rooms.homeId] }
                .firstOrNull()

            homeId?.let { isHomeOwner(userId, it) } ?: false
        }
    }

    private fun hasPermission(userId: Int, deviceId: Int, allowedPermissions: List<String>): Boolean {
        val perm = getUserPermission(userId, deviceId)
        return allowedPermissions.contains(perm.uppercase())
    }

    fun isHomeOwner(userId: Int, homeId: Int): Boolean {
        return transaction {
            Homes.select { (Homes.homeId eq homeId) and (Homes.ownerId eq userId) }.any()
        }
    }
}


//object AccessControl {
//
//    fun getUserPermission(userId: Int, deviceId: Int): String {
//        return transaction {
//            DeviceAccess.select {
//                (DeviceAccess.userId eq userId) and (DeviceAccess.deviceId eq deviceId)
//            }.map { it[DeviceAccess.permission] }.firstOrNull() ?: "NONE"
//        }
//    }
//
//    // === ОСНОВНА ЛОГІКА ДОСТУПУ ===
//    fun canView(userId: Int, deviceId: Int): Boolean {
//        return isHomeOwnerOfDevice(userId, deviceId) ||
//                hasPermission(userId, deviceId, listOf("VIEW", "CONTROL"))
//    }
//
//    fun canControl(userId: Int, deviceId: Int): Boolean {
//        return isHomeOwnerOfDevice(userId, deviceId) ||
//                hasPermission(userId, deviceId, listOf("CONTROL"))
//    }
//
//    // Перевірка, чи користувач є власником будинку, в якому знаходиться пристрій
//    private fun isHomeOwnerOfDevice(userId: Int, deviceId: Int): Boolean {
//        return transaction {
//            val homeId = Devices
//                .innerJoin(Rooms)
//                .slice(Rooms.homeId)
//                .select { Devices.deviceId eq deviceId }
//                .map { it[Rooms.homeId] }
//                .firstOrNull()
//
//            homeId?.let { isHomeOwner(userId, it) } ?: false
//        }
//    }
//
//    private fun hasPermission(userId: Int, deviceId: Int, allowedPermissions: List<String>): Boolean {
//        val perm = getUserPermission(userId, deviceId)
//        return allowedPermissions.contains(perm)
//    }
//
//    // Для власника будинку — завжди повний доступ
//    fun isHomeOwner(userId: Int, homeId: Int): Boolean {
//        return transaction {
//            Homes.select { (Homes.homeId eq homeId) and (Homes.ownerId eq userId) }.any()
//        }
//    }
//}