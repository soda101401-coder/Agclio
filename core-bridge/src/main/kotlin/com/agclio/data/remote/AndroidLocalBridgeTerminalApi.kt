package com.agclio.data.remote

import com.agclio.data.local.LocalTerminalBridge
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

internal suspend fun executeTerminalMcpToolCall(toolName: String, args: JSONObject): JSONObject {

    val tBridge = LocalTerminalBridge.instance
    val content = JSONArray()
    var failed = false

    try {
        when (toolName) {
            "terminal_list_sessions" -> {
                val sessions = tBridge.listSessionsJson()
                content.put(JSONObject().apply {
                    put("type", "text")
                    put("text", sessions.toString(2))
                })
            }
            "terminal_send_command" -> {
                val sessionId = if (args.has("session_id")) args.optString("session_id", "") else null
                val command = args.optString("command", "")
                val ctrlKey = args.optString("control_key").ifBlank { null }
                val appendEnter = args.optBoolean("append_enter", true)

                if (!ctrlKey.isNullOrBlank()) {
                    val res = tBridge.sendControlKey(sessionId, ctrlKey)
                    failed = res.isFailure
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) "Sent control key $ctrlKey" else "Failed: ${res.exceptionOrNull()?.message}")
                    })
                } else {
                    val res = tBridge.sendCommand(sessionId, command, appendEnter)
                    failed = res.isFailure
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) "Submitted terminal input (command completion unknown)" else "Failed: ${res.exceptionOrNull()?.message}")
                    })
                }
            }
            "terminal_kill_process" -> {
                val sessionId = if (args.has("session_id")) args.optString("session_id", "") else null
                val signal = args.optString("signal", "SIGINT")
                val res = tBridge.killProcess(sessionId, signal)
                failed = res.isFailure
                content.put(JSONObject().apply {
                    put("type", "text")
                    put("text", if (res.isSuccess) "Submitted $signal (process exit not confirmed)" else "Failed to kill process: ${res.exceptionOrNull()?.message}")
                })
            }
            "terminal_close_session" -> {
                val sessionId = args.optString("session_id", "")
                val res = tBridge.closeSession(sessionId)
                failed = res.isFailure
                content.put(JSONObject().apply {
                    put("type", "text")
                    put("text", if (res.isSuccess) "Closed terminal session $sessionId" else "Failed to close session: ${res.exceptionOrNull()?.message}")
                })
            }
            "terminal_read_output" -> {
                val sessionId = args.optString("session_id").ifBlank { null }
                val linesCount = args.optInt("lines_count", 100)
                val mode = args.optString("mode", "last_command")
                if (mode == "raw") {
                    val res = tBridge.readTranscript(sessionId, linesCount)
                    failed = res.isFailure
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) res.getOrNull() ?: "" else "Error: ${res.exceptionOrNull()?.message}")
                    })
                } else {
                    val res = tBridge.getLastExecution(sessionId, linesCount)
                    failed = res.isFailure
                    content.put(JSONObject().apply {
                        put("type", "text")
                        put("text", if (res.isSuccess) res.getOrNull()!!.toString(2) else "Error: ${res.exceptionOrNull()?.message}")
                    })
                }
            }
            "terminal_create_session" -> {
                val workingDir = args.optString("working_dir").ifBlank { null }
                val forceShell = args.optString("force_shell").ifBlank { null }
                val res = tBridge.createSession(workingDir, forceShell)
                failed = res.isFailure
                content.put(JSONObject().apply {
                    put("type", "text")
                    put("text", if (res.isSuccess) res.getOrNull()!!.toJsonObject().toString(2) else "Error: ${res.exceptionOrNull()?.message}")
                })
            }
            else -> {
                return JSONObject().apply {
                    put("isError", true)
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", "Unknown tool: $toolName")
                        })
                    })
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        return JSONObject().apply {
            put("isError", true)
            put("content", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", "Tool execution error: ${e.message}")
                })
            })
        }
    }

    return JSONObject().apply {
        put("content", content)
        if (failed) put("isError", true)
    }
}

internal suspend fun handleTerminalRest(
    subPath: String,
    httpMethod: String,
    body: String,
    query: String,
    out: OutputStream,
    sendResponse: (OutputStream, Int, String, String) -> Unit,
) {
    val tBridge = LocalTerminalBridge.instance
    val bodyJson = try { JSONObject(body) } catch (_: Exception) { JSONObject() }

    when (subPath) {
        "sessions" -> {
            sendResponse(out, 200, "application/json", tBridge.listSessionsJson().toString())
        }
        "send" -> {
            val sessionId = if (bodyJson.has("session_id")) bodyJson.optString("session_id", "") else null
            val cmd = bodyJson.optString("command", "")
            val ctrlKey = bodyJson.optString("control_key").ifBlank { null }
            val appendEnter = bodyJson.optBoolean("append_enter", true)

            val res = if (!ctrlKey.isNullOrBlank()) {
                tBridge.sendControlKey(sessionId, ctrlKey)
            } else {
                tBridge.sendCommand(sessionId, cmd, appendEnter)
            }
            sendResponse(out, if (res.isSuccess) 200 else 500, "application/json", "{\"success\": ${res.isSuccess}}")
        }
        "read" -> {
            val sessionId = bodyJson.optString("session_id").ifBlank { null }
            val lines = bodyJson.optInt("lines_count", 100)
            val mode = bodyJson.optString("mode", "last_command")
            if (mode == "raw") {
                val res = tBridge.readTranscript(sessionId, lines)

                if (res.isSuccess) {
                    val json = JSONObject().apply {
                        put("success", true)
                        put("transcript", res.getOrNull())
                    }
                    sendResponse(out, 200, "application/json", json.toString())
                } else {
                    sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
                }
            } else {
                val res = tBridge.getLastExecution(sessionId, lines)

                if (res.isSuccess) {
                    val json = JSONObject().apply {
                        put("success", true)
                        put("execution", res.getOrNull())
                    }
                    sendResponse(out, 200, "application/json", json.toString())
                } else {
                    sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
                }
            }
        }
        "create" -> {
            val workingDir = bodyJson.optString("working_dir").ifBlank { null }
            val forceShell = bodyJson.optString("force_shell").ifBlank { null }
            val res = tBridge.createSession(workingDir, forceShell)

            if (res.isSuccess) {
                sendResponse(out, 200, "application/json", res.getOrNull()!!.toJsonObject().toString())
            } else {
                sendResponse(out, 500, "application/json", "{\"error\": \"${res.exceptionOrNull()?.message}\"}")
            }
        }
        else -> {
            sendResponse(out, 404, "application/json", "{\"error\": \"Unknown terminal API\"}")
        }
    }
}
