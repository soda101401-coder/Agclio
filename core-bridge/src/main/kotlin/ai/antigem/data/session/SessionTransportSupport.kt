package ai.antigem.data.session

import ai.antigem.data.local.SharedHttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import java.net.Proxy
import java.util.concurrent.TimeUnit

const val AGCLIO_PROFILE_HEADER = "x-agclio-persistence-environment"

internal fun noProxyHttpClientBuilder(
    connectTimeoutSeconds: Long? = null,
    readTimeoutSeconds: Long? = null,
    writeTimeoutSeconds: Long? = null,
    retryOnConnectionFailure: Boolean = false,
): OkHttpClient.Builder = SharedHttpClient.root.newBuilder()
    .proxy(Proxy.NO_PROXY)
    .retryOnConnectionFailure(retryOnConnectionFailure)
    .apply {
        connectTimeoutSeconds?.let { connectTimeout(it, TimeUnit.SECONDS) }
        readTimeoutSeconds?.let { readTimeout(it, TimeUnit.SECONDS) }
        writeTimeoutSeconds?.let { writeTimeout(it, TimeUnit.SECONDS) }
    }

internal data class BridgeErrorEnvelope(
    val message: String,
    val code: String?,
    val numericCode: Int?,
    val outcome: String?,
    val wakeRequired: Boolean,
)

internal fun isRuntimeSleepingSignal(obj: JsonObject?, code: String?): Boolean =
    (obj?.get("wakeRequired") as? JsonPrimitive)?.booleanOrNull == true ||
        code.equals("RUNTIME_SLEEPING", ignoreCase = true)

internal fun decodeBridgeErrorEnvelope(
    obj: JsonObject?,
    fallbackMessage: String,
    includeTopLevelMessage: Boolean = false,
    preferCodeForNumeric: Boolean = false,
): BridgeErrorEnvelope {
    val errorEl = obj?.get("error")
    val errorObj = errorEl as? JsonObject
    val message = (errorEl as? JsonPrimitive)?.contentOrNull
        ?: (errorObj?.get("message") as? JsonPrimitive)?.contentOrNull
        ?: (if (includeTopLevelMessage) (obj?.get("message") as? JsonPrimitive)?.contentOrNull else null)
        ?: fallbackMessage
    val code = (obj?.get("code") as? JsonPrimitive)?.contentOrNull
        ?: (errorObj?.get("code") as? JsonPrimitive)?.contentOrNull
        ?: (obj?.get("errorCode") as? JsonPrimitive)?.contentOrNull
    val errorCodeInt = (obj?.get("errorCode") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    val codeInt = code?.toIntOrNull()
    val numericCode = if (preferCodeForNumeric) codeInt ?: errorCodeInt else errorCodeInt ?: codeInt
    val outcome = (obj?.get("outcome") as? JsonPrimitive)?.contentOrNull
    return BridgeErrorEnvelope(
        message = message,
        code = code,
        numericCode = numericCode,
        outcome = outcome,
        wakeRequired = isRuntimeSleepingSignal(obj, code),
    )
}
