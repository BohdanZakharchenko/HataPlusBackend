package com.services

import Users
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.select
import org.jetbrains.exposed.sql.transactions.transaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Scanner

object TerminalUserService {
    fun startListening() {
        CoroutineScope(Dispatchers.IO).launch {
            val scanner = Scanner(System.`in`)
            println("⌨️  Консоль реєстрації Господаря активована. Для реєстрації введіть: register-host")

            while (true) {
                if (scanner.hasNextLine()) {
                    val line = scanner.nextLine().trim()
                    if (line == "register-host") {
                        println("--- РЕЄСТРАЦІЯ ГОСПОДАРЯ ---")
                        print("Введіть Email: ")
                        val email = scanner.nextLine().trim()
                        print("Введіть Пароль: ")
                        val password = scanner.nextLine().trim()
                        print("Введіть номер телефону: ")
                        val phone = scanner.nextLine().trim()

                        if (email.isEmpty() || password.isEmpty()) {
                            println("❌ Email та пароль не можуть бути порожніми!")
                            continue
                        }

                        try {
                            transaction {
                                val exists = Users.select { Users.email eq email }.any()
                                if (exists) {
                                    println("❌ Користувач з таким email вже існує!")
                                } else {
                                    Users.insert {
                                        it[Users.email] = email
                                        it[Users.password] = password // Рекомендується хешувати
                                        it[Users.phoneNum] = phone
                                        it[Users.role] = "HOST"
                                    }
                                    println("✅ Господаря $email успішно зареєстровано через термінал!")
                                }
                            }
                        } catch (e: Exception) {
                            println("❌ Помилка бази даних: ${e.message}")
                        }
                    }
                }
            }
        }
    }
}