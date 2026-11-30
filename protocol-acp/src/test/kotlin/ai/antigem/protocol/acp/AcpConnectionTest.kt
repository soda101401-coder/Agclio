package ai.antigem.protocol.acp

import java.io.EOFException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpConnectionTest {
    @Test
    fun retainsExtensionsAndRoutesResponsesById() = runBlocking {
        val process = shell("""
            read -r first
            read -r second
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"_meta":{"custom":true}}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sequence":2}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"sequence":1}}'
        """)
        val notifications = mutableListOf<JsonObject>()
        AcpConnection(process, { notifications.add(it) }, { error("Unexpected permission request") }, {}).use {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                it.request("first", JsonObject(emptyMap()), 5_000)
            }
            val second = async { it.request("second", JsonObject(emptyMap()), 5_000) }
            val results = listOf(first.await(), second.await())
            assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(2)), results.map { result ->
                (result as JsonObject)["sequence"]
            })
            assertEquals(
                JsonObject(mapOf("custom" to JsonPrimitive(true))),
                (notifications.single()["params"] as JsonObject)["_meta"],
            )
        }
    }

    @Test
    fun processExitFailsPendingRequest() = runBlocking {
        val process = shell("read -r request; exit 3")
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use {
            val result = runCatching { it.request("initialize", JsonObject(emptyMap()), 5_000) }
            assertTrue(result.exceptionOrNull() is EOFException)
        }
    }

    @Test
    fun permissionRequestDoesNotBlockNotificationsAndPreservesStringId() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"permission-1","method":"session/request_permission","params":{"sessionId":"s"}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s"}}'
            read -r decision
            case "${'$'}decision" in
                *'"id":"permission-1"'*'"optionId":"allow"'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"end_turn"}}' ;;
            esac
        """)
        val update = kotlinx.coroutines.CompletableDeferred<Unit>()
        val decision = kotlinx.serialization.json.Json.parseToJsonElement("""{"outcome":{"outcome":"selected","optionId":"allow"}}""") as JsonObject
        AcpConnection(process, { update.complete(Unit) }, {
            update.await()
            decision
        }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("end_turn"), result["stopReason"])
        }
    }

    @Test
    fun orderedAdmissionPrecedesFollowingNotificationWithoutWaitingForUser() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"child-approval","method":"session/request_permission","params":{"sessionId":"child"}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"parent","update":{"sessionUpdate":"subagent_update","sessionId":"child","state":{"state":"idle","stopReason":"cancelled"}}}}'
            read -r decision
            case "${'
        val process = shell("read -r first; read -r second")
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use {
            val result = runCatching { it.request("initialize", JsonObject(emptyMap()), 100) }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            assertTrue(!it.isOpen)
        }
    }

    @Test
    fun agentCanWithdrawPermissionRequestWithoutBlockingPrompt() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"approval","method":"session/request_permission","params":{}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"${'$'}/cancel_request","params":{"requestId":"approval"}}'
            read -r response
            case "${'$'}response" in
                *'"id":"approval"'*'"code":-32800'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"cancelled"}}' ;;
            esac
        """)
        AcpConnection(process, {}, { kotlinx.coroutines.awaitCancellation() }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("cancelled"), result["stopReason"])
        }
    }

    @Test
    fun nativeSessionMetadataSurvivesNewLoadAndResume() = runBlocking {
        // Real JSON-RPC framing, no AGY process, network or model requests.
        for (restoreMethod in listOf("load", "resume")) {
            val capability = if (restoreMethod == "load") """{"loadSession":true}"""
                else """{"sessionCapabilities":{"resume":{}}}"""
            val process = shell("""
                read -r initialization
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":$capability}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/new"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
                    *) exit 11 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/$restoreMethod"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
                    *) exit 12 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"sessionId":"s"}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/new"'*'"_meta"'*) exit 13 ;;
                    *'"method":"session/new"'*) ;;
                    *) exit 14 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"sessionId":"native"}}'
            """)
            val metadata = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"antigravity":{"disabledTools":["run_command"]}}"""
            ) as JsonObject
            AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(JsonPrimitive("s"), client.newSession("/tmp", metadata = metadata)["sessionId"])
                assertEquals(JsonPrimitive("s"), client.restoreSession("s", "/tmp", metadata = metadata)["sessionId"])
                assertEquals(JsonPrimitive("native"), client.newSession("/tmp")["sessionId"])
            }
        }
    }

    @Test
    fun authenticateUsesAdvertisedAgentMethodAndRejectsTerminalMethod() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth-personal","name":"Google"},{"id":"terminal-login","type":"terminal","name":"Terminal"}],"agentCapabilities":{"auth":{"logout":{}}}}}'
            read -r request
            case "${'$'}request" in
                *'"method":"authenticate"'*'"methodId":"oauth-personal"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{}}'
            read -r request
            case "${'$'}request" in
                *'"method":"logout"'*) ;;
                *) exit 12 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertTrue(client.supportsAuthentication("oauth-personal"))
            assertTrue(!client.supportsAuthentication("terminal-login"))
            assertTrue(runCatching { client.authenticate("terminal-login") }.isFailure)
            assertEquals(JsonObject(emptyMap()), client.authenticate("oauth-personal"))
            client.logout()
        }
    }

    @Test
    fun missingAuthCapabilitiesDoNotTriggerUnsupportedRequests() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[]}}'
            read -r request
            case "${'$'}request" in
                *'"method":"session/new"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"Authentication required"}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            assertTrue(!client.canLogout)
            assertTrue(runCatching { client.logout() }.isFailure)
            assertTrue(runCatching { client.authenticate("oauth-personal") }.isFailure)
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
            assertEquals(JsonPrimitive(-32000), ((failure as AcpRpcException).error as JsonObject)["code"])
        }
    }

    @Test
    fun failedGoogleAuthenticationDoesNotReturnSuccess() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth-personal","name":"Google"}]}}'
            read -r request
            case "${'$'}request" in
                *'"method":"authenticate"'*'"methodId":"oauth-personal"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"Authentication required"}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            val failure = runCatching { client.authenticate("oauth-personal") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
            assertEquals(JsonPrimitive(-32000), ((failure as AcpRpcException).error as JsonObject)["code"])
        }
    }

    @Test
    fun sessionLoadBoundaryPrecedesSubsequentLiveNotification() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}'
            read -r load
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"phase":"history"}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"phase":"live"}}'
            read -r done
        """)
        val order = mutableListOf<String>()
        val observed = kotlinx.coroutines.CompletableDeferred<List<String>>()
        AcpConnection(process, { update ->
            val phase = ((update["params"] as JsonObject)["phase"] as JsonPrimitive).content
            order += phase
            if (phase == "live") observed.complete(order.toList())
        }, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            client.restoreSession("root", "/tmp", onSetupResponse = { order += "response" })
            assertEquals(listOf("history", "response", "live"),
                kotlinx.coroutines.withTimeout(5_000) { observed.await() })
        }
    }

    @Test
    fun nativeAgyPromptSteeringVersionIsConservative() {
        assertTrue(supportsNativeAgyPromptSteering("agy_acp_server_1.5.0"))
        assertTrue(supportsNativeAgyPromptSteering("v1.5.20"))
        assertTrue(supportsNativeAgyPromptSteering("2.0.0"))
        assertTrue(!supportsNativeAgyPromptSteering("1.4.9"))
        assertTrue(!supportsNativeAgyPromptSteering(null))
        assertTrue(!supportsNativeAgyPromptSteering("unreported"))
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}decision" in
                *'"id":"child-approval"'*'"outcome":"cancelled"'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"end_turn"}}' ;;
                *) exit 13 ;;
            esac
            read -r done
        """)
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val reply = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        AcpConnection(process, {
            order += "cancelled"
            reply.complete(kotlinx.serialization.json.Json.parseToJsonElement(
                """{"outcome":{"outcome":"cancelled"}}""") as JsonObject)
        }, { error("Expected ordered handler") }, {}, onOrderedInteraction = { _, registered ->
            kotlinx.coroutines.delay(50)
            order += "registered"
            registered()
            reply.await()
        }).use {
            it.request("session/prompt", JsonObject(emptyMap()), 5_000)
            assertEquals(listOf("registered", "cancelled"), order.toList())
        }
    }

    @Test
    fun deadlineClosesUnresponsiveConnection() = runBlocking {
        val process = shell("read -r first; read -r second")
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use {
            val result = runCatching { it.request("initialize", JsonObject(emptyMap()), 100) }
            assertTrue(result.exceptionOrNull() is java.io.IOException)
            assertTrue(!it.isOpen)
        }
    }

    @Test
    fun agentCanWithdrawPermissionRequestWithoutBlockingPrompt() = runBlocking {
        val process = shell("""
            read -r prompt
            printf '%s\n' '{"jsonrpc":"2.0","id":"approval","method":"session/request_permission","params":{}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"${'$'}/cancel_request","params":{"requestId":"approval"}}'
            read -r response
            case "${'$'}response" in
                *'"id":"approval"'*'"code":-32800'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"cancelled"}}' ;;
            esac
        """)
        AcpConnection(process, {}, { kotlinx.coroutines.awaitCancellation() }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("cancelled"), result["stopReason"])
        }
    }

    @Test
    fun nativeSessionMetadataSurvivesNewLoadAndResume() = runBlocking {
        // Real JSON-RPC framing, no AGY process, network or model requests.
        for (restoreMethod in listOf("load", "resume")) {
            val capability = if (restoreMethod == "load") """{"loadSession":true}"""
                else """{"sessionCapabilities":{"resume":{}}}"""
            val process = shell("""
                read -r initialization
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":$capability}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/new"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
                    *) exit 11 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/$restoreMethod"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
                    *) exit 12 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"sessionId":"s"}}'
                read -r request
                case "${'$'}request" in
                    *'"method":"session/new"'*'"_meta"'*) exit 13 ;;
                    *'"method":"session/new"'*) ;;
                    *) exit 14 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"sessionId":"native"}}'
            """)
            val metadata = kotlinx.serialization.json.Json.parseToJsonElement(
                """{"antigravity":{"disabledTools":["run_command"]}}"""
            ) as JsonObject
            AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(JsonPrimitive("s"), client.newSession("/tmp", metadata = metadata)["sessionId"])
                assertEquals(JsonPrimitive("s"), client.restoreSession("s", "/tmp", metadata = metadata)["sessionId"])
                assertEquals(JsonPrimitive("native"), client.newSession("/tmp")["sessionId"])
            }
        }
    }

    @Test
    fun authenticateUsesAdvertisedAgentMethodAndRejectsTerminalMethod() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth-personal","name":"Google"},{"id":"terminal-login","type":"terminal","name":"Terminal"}],"agentCapabilities":{"auth":{"logout":{}}}}}'
            read -r request
            case "${'$'}request" in
                *'"method":"authenticate"'*'"methodId":"oauth-personal"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{}}'
            read -r request
            case "${'$'}request" in
                *'"method":"logout"'*) ;;
                *) exit 12 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertTrue(client.supportsAuthentication("oauth-personal"))
            assertTrue(!client.supportsAuthentication("terminal-login"))
            assertTrue(runCatching { client.authenticate("terminal-login") }.isFailure)
            assertEquals(JsonObject(emptyMap()), client.authenticate("oauth-personal"))
            client.logout()
        }
    }

    @Test
    fun missingAuthCapabilitiesDoNotTriggerUnsupportedRequests() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[]}}'
            read -r request
            case "${'$'}request" in
                *'"method":"session/new"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"Authentication required"}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            assertTrue(!client.canLogout)
            assertTrue(runCatching { client.logout() }.isFailure)
            assertTrue(runCatching { client.authenticate("oauth-personal") }.isFailure)
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
            assertEquals(JsonPrimitive(-32000), ((failure as AcpRpcException).error as JsonObject)["code"])
        }
    }

    @Test
    fun failedGoogleAuthenticationDoesNotReturnSuccess() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth-personal","name":"Google"}]}}'
            read -r request
            case "${'$'}request" in
                *'"method":"authenticate"'*'"methodId":"oauth-personal"'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"Authentication required"}}'
        """)
        AcpConnection(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            val failure = runCatching { client.authenticate("oauth-personal") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
            assertEquals(JsonPrimitive(-32000), ((failure as AcpRpcException).error as JsonObject)["code"])
        }
    }

    @Test
    fun sessionLoadBoundaryPrecedesSubsequentLiveNotification() = runBlocking {
        val process = shell("""
            read -r init
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}'
            read -r load
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"phase":"history"}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"phase":"live"}}'
            read -r done
        """)
        val order = mutableListOf<String>()
        val observed = kotlinx.coroutines.CompletableDeferred<List<String>>()
        AcpConnection(process, { update ->
            val phase = ((update["params"] as JsonObject)["phase"] as JsonPrimitive).content
            order += phase
            if (phase == "live") observed.complete(order.toList())
        }, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            client.restoreSession("root", "/tmp", onSetupResponse = { order += "response" })
            assertEquals(listOf("history", "response", "live"),
                kotlinx.coroutines.withTimeout(5_000) { observed.await() })
        }
    }

    @Test
    fun nativeAgyPromptSteeringVersionIsConservative() {
        assertTrue(supportsNativeAgyPromptSteering("agy_acp_server_1.5.0"))
        assertTrue(supportsNativeAgyPromptSteering("v1.5.20"))
        assertTrue(supportsNativeAgyPromptSteering("2.0.0"))
        assertTrue(!supportsNativeAgyPromptSteering("1.4.9"))
        assertTrue(!supportsNativeAgyPromptSteering(null))
        assertTrue(!supportsNativeAgyPromptSteering("unreported"))
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
