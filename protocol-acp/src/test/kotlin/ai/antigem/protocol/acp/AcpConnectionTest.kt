package ai.antigem.protocol.acp

import java.io.EOFException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    fun oneInitializationCarriesTwoIndependentSessions() = runBlocking {
        val process = shell("""
            read -r init
            case "${'$'}init" in *'"method":"initialize"'*) ;; *) exit 11 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
            read -r first
            case "${'$'}first" in *'"method":"session/new"'*) ;; *) exit 12 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"a"}}'
            read -r second
            case "${'$'}second" in *'"method":"session/new"'*) ;; *) exit 13 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"sessionId":"b"}}'
            read -r promptA
            case "${'$'}promptA" in *'"method":"session/prompt"'*'"sessionId":"a"'*) ;; *) exit 14 ;; esac
            read -r promptB
            case "${'$'}promptB" in *'"method":"session/prompt"'*'"sessionId":"b"'*) ;; *) exit 15 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"b"}}'
            printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"a"}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":5,"result":{"stopReason":"end_turn","owner":"b"}}'
            printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn","owner":"a"}}'
            read -r done
        """)
        val notifications = java.util.concurrent.CopyOnWriteArrayList<String>()
        connect(process, { envelope ->
            notifications += ((envelope["params"] as JsonObject)["sessionId"] as JsonPrimitive).content
        }, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(JsonPrimitive("a"), client.newSession("/tmp")["sessionId"])
            assertEquals(JsonPrimitive("b"), client.newSession("/tmp")["sessionId"])
            val dispatched = kotlinx.coroutines.CompletableDeferred<Unit>()
            val emptyPrompt = kotlinx.serialization.json.JsonArray(emptyList())
            kotlinx.coroutines.withTimeout(5_000) {
                val first = async { client.prompt("a", emptyPrompt) { dispatched.complete(Unit) } }
                dispatched.await()
                val second = async { client.prompt("b", emptyPrompt) }
                assertEquals(JsonPrimitive("a"), first.await()["owner"])
                assertEquals(JsonPrimitive("b"), second.await()["owner"])
                assertEquals(listOf("b", "a"), notifications.toList())
                assertTrue(client.isOpen)
            }
        }
    }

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
        connect(process, { notifications.add(it) }, { error("Unexpected permission request") }, {}).use {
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use {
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
        connect(process, { update.complete(Unit) }, {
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
            case "${'$'}decision" in
                *'"id":"child-approval"'*'"outcome":"cancelled"'*) printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"stopReason":"end_turn"}}' ;;
                *) exit 13 ;;
            esac
            read -r done
        """)
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val reply = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        connect(process, {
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use {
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
        connect(process, {}, { kotlinx.coroutines.awaitCancellation() }, {}).use {
            val result = it.request("session/prompt", JsonObject(emptyMap()), 5_000) as JsonObject
            assertEquals(JsonPrimitive("cancelled"), result["stopReason"])
        }
    }

    @Test
    fun nativeSessionMetadataSurvivesNewAndRestoreRequests() = runBlocking {
        // Real JSON-RPC framing, no AGY process, network or model requests.
        val process = shell("""
            read -r initialization
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}'
            read -r request
            case "${'$'}request" in
                *'"method":"session/new"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
                *) exit 11 ;;
            esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"s"}}'
            read -r request
            case "${'$'}request" in
                *'"method":"session/load"'*'"_meta":{"antigravity":{"disabledTools":["run_command"]}}'*) ;;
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(JsonPrimitive("s"), client.newSession("/tmp", metadata = metadata)["sessionId"])
            assertEquals(JsonPrimitive("s"), client.restoreSession("s", "/tmp", metadata = metadata)["sessionId"])
            assertEquals(JsonPrimitive("native"), client.newSession("/tmp")["sessionId"])
        }
    }

    @Test
    fun accountOperationsUseNativeRpcWithoutCreatingASession() = runBlocking {
        val process = shell("""
            read -r request
            case "${'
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}request" in *'"method":"initialize"'*'"protocolVersion":1'*) ;; *) exit 11 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"authMethods":[{"id":"oauth-personal","type":"agent"}],"agentCapabilities":{"auth":{"status":{},"logout":{}}}}}'
            read -r request
            case "${'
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}request" in *'"method":"authenticate"'*'"methodId":"oauth-personal"'*) ;; *) exit 12 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{}}'
            read -r request
            case "${'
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}request" in *'"method":"auth/status"'*) ;; *) exit 13 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"state":"authenticated"}}'
            read -r request
            case "${'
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}request" in *'"method":"logout"'*) ;; *) exit 14 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":4,"result":{}}'
            read -r request
            case "${'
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
}request" in *'"method":"auth/status"'*) ;; *) exit 15 ;; esac
            printf '%s\n' '{"jsonrpc":"2.0","id":5,"result":{"state":"unauthenticated"}}'
            read -r done
        """)
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            kotlinx.coroutines.withTimeout(5_000) {
                val client = AcpClient.initialize(connection)
                client.authenticate("oauth-personal")
                assertEquals(JsonPrimitive("authenticated"), client.authenticationStatus()?.get("state"))
                client.logout()
                assertEquals(JsonPrimitive("unauthenticated"), client.authenticationStatus()?.get("state"))
            }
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
        connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
            val client = AcpClient.initialize(connection)
            assertEquals(null, client.authenticationStatus())
            assertTrue(runCatching { client.authenticate("oauth-personal") }.isFailure)
            assertTrue(runCatching { client.logout() }.isFailure)
            val failure = runCatching { client.newSession("/tmp") }.exceptionOrNull()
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
        connect(process, { update ->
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
    fun subagentsAreOptInOnlyForTheSessionReceiver() = runBlocking {
        for (enabled in listOf(false, true)) {
            val expected = if (enabled) "\"subagents\":{}" else "\"clientCapabilities\":{}"
            val process = shell("""
                read -r init
                case "${'$'}init" in
                    *'$expected'*) ;;
                    *) exit 19 ;;
                esac
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'
                read -r done
            """)
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection, supportsSubagents = enabled)
                assertEquals(JsonPrimitive(1), client.initialization["protocolVersion"])
            }
        }
    }

    @Test
    fun forkRequiresAdvertisedObjectAndSendsNativeSessionOptions() = runBlocking {
        for (advertised in listOf(false, true)) {
            val capability = if (advertised) """{"fork":{}}""" else """{"fork":null}"""
            val process = shell("""
                read -r init
                printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":$capability}}}'
                read -r request
                case "@request" in
                    *'"method":"session/fork"'*'"sessionId":"source"'*) printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"forked"}}' ;;
                    *) exit 13 ;;
                esac
                read -r done
            """.replace('@', '$'))
            connect(process, {}, { error("Unexpected permission request") }, {}).use { connection ->
                val client = AcpClient.initialize(connection)
                assertEquals(advertised, client.canForkSession)
                if (advertised) assertEquals(JsonPrimitive("forked"), client.forkSession("source", "/workspace")["sessionId"])
                else assertTrue(runCatching { client.forkSession("source", "/workspace") }.isFailure)
            }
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

    @Test
    fun exitedProcessDoesNotWaitIndefinitelyForProtocolEof() = runBlocking {
        // A deterministic stand-in for a descendant retaining the stdout pipe.
        // No actual orphan process or external CLI is started.
        val stdout = java.io.PipedInputStream()
        val retainedWriter = java.io.PipedOutputStream(stdout)
        val exited = java.util.concurrent.CountDownLatch(1)
        val process = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = stdin
            private val stdin = java.io.ByteArrayOutputStream()
            override fun getInputStream(): java.io.InputStream = stdout
            override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf())
            override fun waitFor(): Int { exited.await(); return 7 }
            override fun exitValue(): Int {
                if (exited.count != 0L) throw IllegalThreadStateException()
                return 7
            }
            override fun destroy() { exited.countDown() }
        }
        try {
            connect(process, {}, { error("Unexpected permission request") }, {},
                terminateTree = { throw java.io.IOException("Cleanup not confirmed") }).use { connection ->
                val failure = kotlinx.coroutines.withTimeout(6_000) {
                    runCatching {
                        connection.request("session/prompt", JsonObject(emptyMap()), timeoutMillis = null,
                            onDispatched = { exited.countDown() })
                    }.exceptionOrNull()
                }
                assertTrue(failure is EOFException)
                assertTrue(failure?.message.orEmpty().contains("code 7"))
                assertTrue(!connection.isOpen)
            }
        } finally {
            exited.countDown()
            retainedWriter.close()
            stdout.close()
        }
    }


    private fun connect(
        process: Process,
        onNotification: suspend (JsonObject) -> Unit,
        onPermission: suspend (JsonObject) -> JsonObject,
        onDiagnostic: (String) -> Unit,
        terminateTree: () -> Unit = { process.destroyForcibly() },
        onOrderedInteraction: (suspend (JsonObject, () -> Unit) -> JsonObject)? = null,
        terminals: AcpV1TerminalHandler? = null,
    ): AcpConnection {
        val io = CoroutineScope(Dispatchers.IO)
        val writer = process.outputStream.bufferedWriter()
        val transport = object : AcpConnection.Transport {
            override val isOpen: Boolean get() = process.isAlive

            override fun send(message: String) {
                synchronized(writer) {
                    writer.write(message)
                    writer.newLine()
                    writer.flush()
                }
            }


            override suspend fun receive(onMessage: suspend (String) -> Unit, onDiagnostic: (String) -> Unit): String {
                val finished = CompletableDeferred<String>()
                io.launch {
                    try {
                        process.inputStream.bufferedReader().use { reader ->
                            while (true) onMessage(reader.readLine() ?: break)
                        }
                        finished.complete(runCatching { "ACP CLI exited (code ${process.exitValue()})" }
                            .getOrDefault("ACP CLI closed its protocol output"))
                    } catch (failure: Exception) {
                        finished.completeExceptionally(failure)
                    }
                }
                io.launch { process.errorStream.bufferedReader().useLines { it.forEach(onDiagnostic) } }
                io.launch {
                    val code = process.waitFor()
                    delay(2_000)
                    finished.complete("ACP CLI exited (code $code); protocol drain deadline reached")
                }
                return finished.await()
            }

            override fun close(force: Boolean) {
                io.cancel()
                runCatching { terminateTree() }
            }
        }
        return AcpConnection(transport, onNotification, onPermission, onDiagnostic,
            onOrderedInteraction = onOrderedInteraction, terminals = terminals)
    }

    private fun shell(script: String): Process = ProcessBuilder("sh", "-c", script.trimIndent()).start()
}
