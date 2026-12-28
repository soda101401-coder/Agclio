package com.agclio.data.remote

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.SharedHttpClient
import com.agclio.data.local.routeSharedBridge
import com.agclio.data.preferences.AuthPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal class SharedBridgeHttpFailure(val statusCode: Int, message: String) : IllegalStateException(message)

/** Shared JSON/HTTP transport for thin Rust-owned catalog bridge clients. */
internal object SharedBridgeJsonClient {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    fun baseUrl(): String = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    suspend fun <T> executeJson(
        req: Request,
        scope: String,
        capability: String,
        parse: (JsonObject) -> T,
    ): T {
        val routed = RustPublicServices.routeSharedBridge(req, scope, capability)
        client.newCall(routed).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = if (raw.isNotBlank()) {
                runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            } else {
                null
            }
            val ok = obj?.get("success")?.jsonPrimitive?.booleanOrNull == true
            if (!resp.isSuccessful || !ok || obj == null) {
                val msg = obj?.get("error")?.jsonPrimitive?.contentOrNull
                    ?: "HTTP ${resp.code}"
                throw SharedBridgeHttpFailure(resp.code, msg)
            }
            return parse(obj)
        }
    }
}
