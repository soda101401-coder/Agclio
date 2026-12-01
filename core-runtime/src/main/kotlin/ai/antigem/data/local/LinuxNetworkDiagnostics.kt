package ai.antigem.data.local

import android.content.Context
import android.net.DnsResolver
import android.os.CancellationSignal
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LinuxNetworkCheck { PASSED, FAILED, NO_DATA, MISSING, SKIPPED, STALE, TIMEOUT }
data class LinuxNetworkObservation(val status: LinuxNetworkCheck, val detail: String = "", val rcode: Int? = null) : java.io.Serializable
data class LinuxNetworkReport(val configuration: LinuxDnsConfiguration, val network: LinuxNetworkSnapshot,
    val systemA: LinuxNetworkObservation, val systemAAAA: LinuxNetworkObservation,
    val guestDns: LinuxNetworkObservation, val https: LinuxNetworkObservation,
    val openAiAuth: LinuxNetworkObservation = https, val googleAuth: LinuxNetworkObservation = https) : java.io.Serializable

/** Explicit diagnostics, not a DNS forwarding service. Never issue raw port-53
 * requests from the Android side; use the current default system resolver. */
internal object LinuxNetworkDiagnostics {
    private const val HOST = "example.com"
    private val directExecutor = Executor { it.run() }

    internal fun classify(addresses: List<String>, rcode: Int): LinuxNetworkObservation = when {
        rcode != 0 -> LinuxNetworkObservation(LinuxNetworkCheck.FAILED, "DNS RCODE " + rcode, rcode)
        addresses.isEmpty() -> LinuxNetworkObservation(LinuxNetworkCheck.NO_DATA, "No address answer", rcode)
        else -> LinuxNetworkObservation(LinuxNetworkCheck.PASSED, addresses.joinToString(", "), rcode)
    }

    private val stale = LinuxNetworkObservation(LinuxNetworkCheck.STALE, "Network changed")

    private suspend fun untilChanged(target: LinuxGuestDns.QueryTarget,
        block: suspend () -> LinuxNetworkObservation): LinuxNetworkObservation = coroutineScope {
        if (!LinuxGuestDns.isCurrent(target)) return@coroutineScope stale
        val work = async { block() }
        val changed = async { LinuxGuestDns.revisions.first { it != target.revision }; stale }
        try {
            val observed = select<LinuxNetworkObservation> {
                work.onAwait { it }
                changed.onAwait { it }
            }
            if (LinuxGuestDns.isCurrent(target)) observed else stale
        } finally {
            work.cancel()
            changed.cancel()
        }
    }

    private suspend fun query(target: LinuxGuestDns.QueryTarget, type: Int): LinuxNetworkObservation = untilChanged(target) {
        withTimeoutOrNull(8000) {
            suspendCancellableCoroutine<LinuxNetworkObservation> { continuation ->
                val cancel = CancellationSignal()
                continuation.invokeOnCancellation { cancel.cancel() }
                fun complete(value: LinuxNetworkObservation) {
                    if (continuation.isActive) continuation.resume(value)
                }
                try {
                    // null = app's default network; do not pin a stale physical
                    // network or use bypassPrivateDns. A handover invalidates the report.
                    DnsResolver.getInstance().query(null, HOST, type,
                        DnsResolver.FLAG_NO_CACHE_LOOKUP or DnsResolver.FLAG_NO_CACHE_STORE,
                        directExecutor, cancel, object : DnsResolver.Callback<List<InetAddress>> {
                            override fun onAnswer(answer: List<InetAddress>, rcode: Int) =
                                complete(classify(answer.mapNotNull { it.hostAddress }, rcode))
                            override fun onError(error: DnsResolver.DnsException) =
                                complete(LinuxNetworkObservation(LinuxNetworkCheck.FAILED, "Android DNS error " + error.code))
                        })
                } catch (error: Exception) {
                    complete(LinuxNetworkObservation(LinuxNetworkCheck.FAILED, error.message.orEmpty().take(300)))
                }
            }
        } ?: LinuxNetworkObservation(LinuxNetworkCheck.TIMEOUT, "Android DNS timeout")
    }

    internal val guestDnsScript = """
        command -v getent >/dev/null 2>&1 || { printf '%s\n' 'agclio-network=missing'; exit 127; }
        getent hosts example.com && printf '%s\n' 'agclio-network=ready'
    """.trimIndent()
    internal val httpsScript = """
        command -v curl >/dev/null 2>&1 || { printf '%s\n' 'agclio-network=missing'; exit 127; }
        curl -sS --no-insecure --no-proxy-insecure --proto '=https' --proto-redir '=https' --connect-timeout 5 --max-time 12 -o /dev/null -w 'HTTP %{http_code}\n' https://example.com/ &&
            printf '%s\n' 'agclio-network=ready'
    """.trimIndent()

    internal enum class AuthEndpoint(val url: String) {
        OPENAI("https://auth.openai.com/oauth/token"),
        GOOGLE("https://oauth2.googleapis.com/token")
    }

    /** Deliberately empty request; never read or submit an actual authorization code,
     * access token, refresh token, cookies, or the endpoint response body. */
    internal fun authProbeScript(endpoint: AuthEndpoint): String = """
        command -v curl >/dev/null 2>&1 || { printf '%s\n' 'agclio-network=missing'; exit 127; }
        curl -q -s --no-insecure --no-proxy-insecure --proto '=https' --connect-timeout 5 --max-time 12 \
            --request POST --data '' -o /dev/null -w 'HTTP %{http_code} · CONNECT %{http_connect} · TLS %{ssl_verify_result}\n' '${endpoint.url}'
        status=$?
        printf 'curl exit=%s\n' "${'"
        [ "$status" -eq 0 ] || exit "$status"
        printf '%s\n' 'agclio-network=ready'
    """.trimIndent()

    internal fun guestResult(exit: Int, output: String): LinuxNetworkObservation = when {}status"
        [ "${'" -eq 0 ] || exit "$status"
        printf '%s\n' 'agclio-network=ready'
    """.trimIndent()

    internal fun guestResult(exit: Int, output: String): LinuxNetworkObservation = when {}status" -eq 0 ] || exit "${'"
        printf '%s\n' 'agclio-network=ready'
    """.trimIndent()

    internal fun guestResult(exit: Int, output: String): LinuxNetworkObservation = when {}status"
        printf '%s\n' 'agclio-network=ready'
    """.trimIndent()

    internal fun guestResult(exit: Int, output: String): LinuxNetworkObservation = when {
        output.lineSequence().any { it == "agclio-network=missing" } && exit == 127 ->
            LinuxNetworkObservation(LinuxNetworkCheck.MISSING, "Required guest tool unavailable")
        exit == 0 && output.lineSequence().any { it == "agclio-network=ready" } ->
            LinuxNetworkObservation(LinuxNetworkCheck.PASSED, output.takeLast(300))
        else -> LinuxNetworkObservation(LinuxNetworkCheck.FAILED, "exit=" + exit + " " + output.takeLast(300))
    }

    suspend fun inspect(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): LinuxNetworkReport =
        withContext(Dispatchers.IO) {
            val (state, target) = LinuxGuestDns.prepareInspection(context, distro)
            val skipped = LinuxNetworkObservation(LinuxNetworkCheck.SKIPPED, "No safe current network")
            if (target == null) return@withContext LinuxNetworkReport(state.configuration, state.network,
                skipped, skipped, skipped, skipped)
            val (a, aaaa) = coroutineScope {
                val a = async { query(target, DnsResolver.TYPE_A) }
                val aaaa = async { query(target, DnsResolver.TYPE_AAAA) }
                a.await() to aaaa.await()
            }
            if (!LinuxGuestDns.isCurrent(target)) return@withContext LinuxNetworkReport(state.configuration,
                state.network, stale, stale, stale, stale)
            // Raw DNS still cannot represent Android Private DNS or VPN policy.
            // HTTPS in automatic mode can be tested through the Android transport.
            val direct = state.network.directAllowed && state.configuration != LinuxDnsConfiguration.UNAVAILABLE &&
                state.resolver !in setOf(LinuxResolverStatus.MISSING, LinuxResolverStatus.BROKEN_LINK, LinuxResolverStatus.UNSAFE)
            val systemHttps = LinuxGuestDns.systemHttpsEnabled(context, distro, state)
            val reason = LinuxNetworkObservation(LinuxNetworkCheck.SKIPPED, "Guest resolver or network policy not suitable")
            if (!direct && !systemHttps) return@withContext LinuxNetworkReport(state.configuration,
                state.network, a, aaaa, reason, reason)
            val runtime = RuntimeEnvironments.independentLinux(context, distro, policy)
            suspend fun guest(script: String): LinuxNetworkObservation = untilChanged(target) {
                try {
                    val observed = runtime.executeArgv(listOf("/bin/sh", "-c", script), timeoutSeconds = 20,
                        workingDir = "/")
                    guestResult(observed.exitCode, observed.output)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LinuxNetworkObservation(LinuxNetworkCheck.FAILED, failure.message.orEmpty().take(300))
                }
            }
            val resolution = if (direct) guest(guestDnsScript) else reason
            // Require the actual transport in automatic mode. A missing proxy
            // must not cause this diagnostic to fall back to prohibited raw DNS.
            suspend fun httpsProbe(script: String): LinuxNetworkObservation =
                if (systemHttps) guest("test -n \"\$HTTPS_PROXY\" || { echo \"Android HTTPS transport unavailable\"; exit 1; };\n" + script)
                else guest(script)
            val https = httpsProbe(httpsScript)
            val openAi = httpsProbe(authProbeScript(AuthEndpoint.OPENAI))
            val google = httpsProbe(authProbeScript(AuthEndpoint.GOOGLE))
            if (!LinuxGuestDns.isCurrent(target)) LinuxNetworkReport(state.configuration, state.network,
                stale, stale, stale, stale, stale, stale)
            else LinuxNetworkReport(state.configuration, state.network, a, aaaa, resolution, https, openAi, google)
        }
}
