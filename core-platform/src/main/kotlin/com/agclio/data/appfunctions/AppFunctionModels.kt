package com.agclio.data.appfunctions

/**
 * Pure JVM data models and budget constants for Android 16/17 AppFunctions invocation.
 */
object AppFunctionLimits {
    const val MAX_LIST_RESULTS = 30
    const val MAX_PACKAGES = 24
    const val MAX_SCHEMA_AUTO_INCLUDE = 10
    const val MAX_RESPONSE_BYTES = 48 * 1024
    const val MAX_ARGS_BYTES = 32 * 1024
    const val MAX_SHELL_CMD_BYTES = 48 * 1024
    const val MAX_EXEC_RESULT_CHARS = 16_000
    const val MAX_FUNCTION_DESC_CHARS = 512
    const val MAX_APP_LABEL_CHARS = 60
    const val EXECUTE_RATE_LIMIT_COUNT = 10
    const val EXECUTE_RATE_LIMIT_WINDOW_MS = 60_000L
    const val SOURCE_ROLE_METADATA = "untrusted_app_metadata"
    const val SOURCE_ROLE_OUTPUT = "untrusted_app_output"
}

data class AppFunctionParameterSpec(
    val name: String,
    val type: String,
    val description: String = "",
    val required: Boolean = false
)

data class AppFunctionDescriptor(
    val packageName: String,
    val functionId: String,
    val displayName: String = "",
    val description: String = "",
    val appLabel: String = "",
    val enabled: Boolean = true,
    val parameters: List<AppFunctionParameterSpec> = emptyList()
)

data class AppFunctionExecutionResult(
    val success: Boolean,
    val packageName: String,
    val functionId: String,
    val data: Any? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val truncated: Boolean = false,
    val transport: String = "native"
)
