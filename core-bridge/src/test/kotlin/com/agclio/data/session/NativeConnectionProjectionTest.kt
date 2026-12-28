package com.agclio.data.session
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
class NativeConnectionProjectionTest {
 @Test fun onlyTypedRunningCommandCanExposeNativeConnection() {
    val wire = """{"id":"tool","kind":"bash","name":"commandExecution","status":"RUNNING","command":"gh auth login --web","output":"raw","meta":{"externalConnectionRequest":{"kind":"githubDevice","url":"https://github.com/login/device"}}}"""
    val record=Json.decodeFromString<ToolRecord>(wire)
    val call=record.toToolCall()
    assertEquals("GitHub",call.connectionRequest?.service)
    assertEquals("https://github.com/login/device",call.connectionRequest?.url)
    assertNull(record.copy(status="SUCCESS",exitCode=0).toToolCall().connectionRequest)
    assertNull(record.copy(name="other").toToolCall().connectionRequest)
    assertNull(record.copy(meta=kotlinx.serialization.json.JsonNull,output="https://github.com/login/device").toToolCall().connectionRequest)
 }
}
