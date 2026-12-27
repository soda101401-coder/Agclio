package ai.antigem.data.local

import android.os.Bundle
import android.os.Messenger
import kotlinx.coroutines.*

internal fun RuntimeHostService.sendDns(client: Messenger, distro: LinuxTerminalRuntime, state: LinuxDnsState?) =
    send(client, RuntimeHostProtocol.DNS_STATE, RuntimeHostProtocol.envelope().apply {
        putString("distro", distro.name); putSerializable("state", state)
    })

internal fun RuntimeHostService.dnsRequest(reply: Messenger, data: Bundle) {
    val operation = data.getString("operation")
    if (operation == "observe-termux") {
        val binder = reply.binder
        require(binder in clients) { "Runtime client is not registered" }
        scope.launch(dnsDispatcher) {
            val result = runCatching { LinuxGuestDns.observeTermux(this@dnsRequest) }
            main.post {
                if (!destroyed && binder in clients) respond(reply, data) {
                    result.exceptionOrNull()?.let { putString("error", it.message.orEmpty().take(512)) }
                }
            }
        }
        return
    }
    val distro = LinuxTerminalRuntime.valueOf(checkNotNull(data.getString("distro")))
    val servers = data.getStringArrayList("servers")
    require(servers == null || servers.size <= 3 && servers.all { it.length <= 128 })
    val binder = reply.binder
    require(binder in clients) { "Runtime client is not registered" }
    if (operation == "unregister") {
        clientEnvironments[binder]?.remove(distro)
        reconcileDns()
        respond(reply, data) {}
        return
    }
    if (clientEnvironments[binder]?.add(distro) == true) reconcileDns()
    if (operation == "inspect") require(inspections.values.sumOf { it.size } < 4) { "Too many inspections" }
    val work = scope.launch(if (operation == "inspect") Dispatchers.IO else dnsDispatcher,
        start = CoroutineStart.LAZY) {
        val result = runCatching {
            Bundle().apply {
                if (operation == "inspect") {
                    putSerializable("report", LinuxNetworkDiagnostics.inspect(this@dnsRequest, distro,
                        LinuxExecPolicy.valueOf(checkNotNull(data.getString("policy")))))
                } else {
                    val state = when (operation) {
                        "prepare" -> LinuxGuestDns.prepare(this@dnsRequest, distro)
                        "configure" -> LinuxGuestDns.configure(this@dnsRequest, distro, servers)
                        "guest" -> LinuxGuestDns.guest(this@dnsRequest, distro)
                        "android" -> LinuxGuestDns.guest(this@dnsRequest, distro, androidTransport = true)
                        "takeover" -> LinuxGuestDns.takeover(this@dnsRequest, distro, servers)
                        "restore" -> LinuxGuestDns.restore(this@dnsRequest, distro)
                        else -> error("Unknown DNS operation")
                    }
                    putSerializable("state", state)
                }
            }
        }
        main.post {
            if (!destroyed && binder in clients) respond(reply, data) {
                result.fold({ putAll(it) }, { putString("error", it.message.orEmpty().take(512)) })
            }
            reconcileDns()
        }
    }
    if (operation == "inspect") {
        inspections.getOrPut(binder) { mutableSetOf() }.add(work)
        work.invokeOnCompletion { main.post { inspections[binder]?.remove(work) } }
    }
    work.start()
}
