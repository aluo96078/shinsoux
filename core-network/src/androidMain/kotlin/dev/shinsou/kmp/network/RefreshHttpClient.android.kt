package dev.shinsou.kmp.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import dev.shinsou.kmp.network.okhttp.configureRefreshOkHttp
import io.ktor.client.plugins.HttpTimeout

public actual fun createRefreshHttpClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = 15_000
        connectTimeoutMillis = 10_000
        socketTimeoutMillis = 15_000
    }
    engine {
        config { configureRefreshOkHttp(this) }
    }
}
