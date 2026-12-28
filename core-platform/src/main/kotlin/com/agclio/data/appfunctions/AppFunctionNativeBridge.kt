package com.agclio.data.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionManager
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Isolated Android 16/17 native AppFunctionManager bridge.
 * Platform API classes are quarantined inside `@RequiresApi(36)` so ART verification stays safe on API 35.
 */
internal object AppFunctionNativeBridge {
    private const val ACTION_APP_FUNCTION_SERVICE = "android.app.appfunctions.AppFunctionService"
    private const val PERMISSION_BIND_APP_FUNCTION = "android.permission.BIND_APP_FUNCTION_SERVICE"
    private const val CACHE_TTL_MS = 30_000L

    sealed interface NativeExecOutcome {
        data object Unavailable : NativeExecOutcome
        data class Dispatched(val result: AppFunctionExecutionResult) : NativeExecOutcome
    }

    @Volatile private var cachedProvidersAtMs = 0L
    @Volatile private var cachedProviders: List<String> = emptyList()

    fun listInstalledProviderPackages(context: Context): List<String> {
        val now = System.currentTimeMillis()
        if (now - cachedProvidersAtMs < CACHE_TTL_MS && cachedProviders.isNotEmpty()) {
            return cachedProviders
        }
        val intent = Intent(ACTION_APP_FUNCTION_SERVICE)
        val services = runCatching {
            context.packageManager.queryIntentServices(intent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
        val packages = services
            .asSequence()
            .filter { it.serviceInfo?.permission == PERMISSION_BIND_APP_FUNCTION }
            .mapNotNull { it.serviceInfo?.packageName }
            .filter { AppFunctionMetadataParser.isValidPackageName(it) }
            .distinct()
            .take(AppFunctionLimits.MAX_PACKAGES)
            .toList()
        cachedProviders = packages
        cachedProvidersAtMs = now
        return packages
    }

    suspend fun executeNative(
        context: Context,
        packageName: String,
        functionId: String,
        arguments: JSONObject,
        admitted: () -> Boolean
    ): NativeExecOutcome {
        if (Build.VERSION.SDK_INT < 36) return NativeExecOutcome.Unavailable
        // Cross-app execution is a platform permission, not installation or API availability.
        // Select the separately authorized shell before any native call if this caller lacks it.
        if (packageName != context.packageName && !hasPlatformPermission(context)) return NativeExecOutcome.Unavailable
        return Api36.execute(context, packageName, functionId, arguments, admitted)
    }

    private fun hasPlatformPermission(context: Context): Boolean =
        context.checkSelfPermission("android.permission.EXECUTE_APP_FUNCTIONS") == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission("android.permission.EXECUTE_APP_FUNCTIONS_SYSTEM") == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission("android.permission.EXECUTE_APP_FUNCTIONS_TRUSTED") == PackageManager.PERMISSION_GRANTED

    @RequiresApi(36)
    private object Api36 {
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Agclio-AppFunction-Native").apply { isDaemon = true }
        }

        suspend fun execute(
            context: Context,
            packageName: String,
            functionId: String,
            arguments: JSONObject,
            admitted: () -> Boolean
        ): NativeExecOutcome {
            val manager = context.getSystemService(AppFunctionManager::class.java)
                ?: return NativeExecOutcome.Unavailable

            // Only empty-argument requests can be built without an AppSearch GenericDocument schema;
            // requests with structured parameters defer to the shell transport until schema mapping is populated.
            if (arguments.length() > 0) return NativeExecOutcome.Unavailable

            val request = runCatching {
                ExecuteAppFunctionRequest.Builder(packageName, functionId).build()
            }.getOrNull() ?: return NativeExecOutcome.Unavailable

            // Once executeAppFunction is dispatched, NEVER fall back to shell replay.
            val dispatched = withTimeoutOrNull(25_000L) {
                suspendCancellableCoroutine<AppFunctionExecutionResult> { cont ->
                    val signal = CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    try {
                        check(admitted()) { "Tool authorization changed" }
                        manager.executeAppFunction(
                            request,
                            executor,
                            signal,
                            object : OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> {
                                override fun onResult(response: ExecuteAppFunctionResponse) {
                                    if (!cont.isActive) return
                                    val doc = runCatching { response.resultDocument.toString() }.getOrDefault("{}")
                                    val hasExtras = runCatching { !response.extras.isEmpty }.getOrDefault(false)
                                    val payload = JSONObject()
                                        .put("document", AppFunctionMetadataParser.sanitizeSingleLine(doc, AppFunctionLimits.MAX_EXEC_RESULT_CHARS))
                                        .put("has_extras", hasExtras)
                                    cont.resume(
                                        AppFunctionExecutionResult(
                                            success = true,
                                            packageName = packageName,
                                            functionId = functionId,
                                            data = payload,
                                            transport = "native_api36"
                                        )
                                    )
                                }

                                override fun onError(error: AppFunctionException) {
                                    if (!cont.isActive) return
                                    cont.resume(
                                        AppFunctionExecutionResult(
                                            success = false,
                                            packageName = packageName,
                                            functionId = functionId,
                                            errorCode = "APP_FUNCTION_${error.errorCode}",
                                            errorMessage = AppFunctionMetadataParser.sanitizeSingleLine(error.message, 512),
                                            transport = "native_api36"
                                        )
                                    )
                                }
                            }
                        )
                    } catch (se: SecurityException) {
                        if (cont.isActive) {
                            cont.resume(
                                AppFunctionExecutionResult(
                                    success = false,
                                    packageName = packageName,
                                    functionId = functionId,
                                    errorCode = "NATIVE_PERMISSION_DENIED",
                                    errorMessage = AppFunctionMetadataParser.sanitizeSingleLine(se.message, 256),
                                    transport = "native_api36"
                                )
                            )
                        }
                    }
                }
            } ?: AppFunctionExecutionResult(
                success = false,
                packageName = packageName,
                functionId = functionId,
                errorCode = "TIMEOUT",
                errorMessage = "AppFunction execution timed out after 25s",
                transport = "native_api36"
            )

            // Once the manager was called, failure or timeout is a native result,
            // not permission to perform the same operation through a second transport.
            return NativeExecOutcome.Dispatched(dispatched)
        }
    }
}
