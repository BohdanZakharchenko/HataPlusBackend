package com

import io.ktor.server.application.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.plugins.openapi.*
import io.ktor.server.routing.*

fun Application.configureHTTP() {
    routing {
        // Стандартний Swagger UI від Ktor 2.3.x
        // swaggerFile вказує на шлях до файлу у ваших ресурсах (resources)
        swaggerUI(path = "swagger", swaggerFile = "openapi/documentation.yaml")

        // Додатково можна відкрити доступ до самого файлу специфікації
        openAPI(path = "openapi", swaggerFile = "openapi/documentation.yaml")
    }
}