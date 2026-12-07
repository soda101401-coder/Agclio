package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.withContext

/** Explicit local guest. Reads use owned stdio; mutations use RuntimeHostService
 * and the distribution's native package transaction locks. */
object LinuxSystemManagement {
    enum class PackageFamily { APT, APK, RPM }
    enum class Query { INSTALLED, DETAIL, SEARCH, UPDATES, SOURCES, AUDIT }
    enum class Action { UPDATE_INDEX, INSTALL, REMOVE, UPGRADE_ONE, UPGRADE_SYSTEM, CLEAN_CACHE }
    data class PackageRow(val name: String, val version: String, val status: String, val installedKiB: Long?, val protected: Boolean)
    data class Observation(val exitCode: Int, val output: String)
    data class PackagePlan(val targetIdentity: String, val action: Action, val value: String, val preview: Observation?)
    data class Overview(val image: String?, val source: String?, val executor: String?, val mode: String?,
        val hostKernel: String?, val hostPageSize: Long?, val hostAbi: String?, val guest: Observation,
        val executorDetail: String, val artifacts: List<String>, val executorVersion: String?,
        val hostApi: Int? = null, val targetSdk: Int? = null)

    fun family(distro: LinuxTerminalRuntime): PackageFamily = when (distro) {
        LinuxTerminalRuntime.UBUNTU, LinuxTerminalRuntime.DEBIAN -> PackageFamily.APT
        LinuxTerminalRuntime.ALPINE -> PackageFamily.APK
        LinuxTerminalRuntime.FEDORA, LinuxTerminalRuntime.ROCKY -> PackageFamily.RPM
    }

    private val name = Regex("[a-z0-9][a-z0-9+.-]{1,127}(:[a-z0-9][a-z0-9-]{0,31})?")
    internal fun packageName(value: String): String = value.also {
        require(name.matches(it) && !it.substringBefore(':').endsWith('-') && !it.substringBefore(':').endsWith('+')) {
            "Enter an exact Debian package name (optional architecture)"
        }
    }
    private fun searchTerm(value: String): String = value.also {
        require(it.length in 1..100 && it.none { c -> c.isISOControl() } && !it.startsWith("-"))
    }
    private fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"

    internal fun queryArgv(distro: LinuxTerminalRuntime, query: Query, value: String = ""): List<String> =
        when (family(distro)) {
            PackageFamily.APT -> when (query) {
                Query.INSTALLED -> listOf("dpkg-query", "-W", "-f=\${binary:Package}\\t\${Version}\\t\${db:Status-Abbrev}\\t\${Installed-Size}\\t\${Essential}\\t\${Priority}\\n")
                Query.DETAIL -> listOf("apt-cache", "show", packageName(value))
                Query.SEARCH -> listOf("apt-cache", "search", "--names-only", "--", searchTerm(value))
                Query.UPDATES -> listOf("apt", "list", "--upgradable")
                Query.SOURCES -> listOf("/bin/sh", "-c", "for f in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do [ -f \"\$f\" ] || continue; printf '\\n--- %s ---\\n' \"\$f\"; cat \"\$f\" || exit; done")
                Query.AUDIT -> listOf("dpkg", "--audit")
            }
            PackageFamily.APK -> when (query) {
                Query.INSTALLED -> listOf("apk", "info", "-v")
                Query.SOURCES -> listOf("cat", "/etc/apk/repositories")
                Query.UPDATES -> listOf("apk", "version", "-l", "<")
                else -> error("This operation is not yet supported for Alpine")
            }
            PackageFamily.RPM -> when (query) {
                Query.INSTALLED -> listOf("rpm", "-qa", "--qf", "%{NAME}\\t%{VERSION}-%{RELEASE}\\t%{ARCH}\\n")
                Query.SOURCES -> listOf("/bin/sh", "-c", "for f in /etc/yum.repos.d/*.repo; do [ -f \"\$f\" ] || continue; printf '\\n--- %s ---\\n' \"\$f\"; cat \"\$f\" || exit; done")
                else -> error("This operation is not yet supported for RPM distributions")
            }
        }

    fun supports(distro: LinuxTerminalRuntime, query: Query): Boolean = when (family(distro)) {
        PackageFamily.APT -> true
        PackageFamily.APK -> query in setOf(Query.INSTALLED, Query.SOURCES, Query.UPDATES)
        PackageFamily.RPM -> query in setOf(Query.INSTALLED, Query.SOURCES)
    }

    internal fun mutationArgv(distro: LinuxTerminalRuntime, action: Action, value: String): List<String> {
        require(family(distro) == PackageFamily.APT) { "Use the native terminal for this distribution" }
        val apt = listOf("apt-get", "-o", "DPkg::Lock::Timeout=30", "-o", "Acquire::Retries=0")
        val pkg = when (action) {
            Action.INSTALL, Action.REMOVE, Action.UPGRADE_ONE -> packageName(value)
            else -> { require(value.isEmpty()); "" }
        }
        if (action == Action.REMOVE) require(pkg.substringBefore(':') !in setOf(
            "apt", "dpkg", "libc6", "libc-bin", "bash", "dash", "coreutils", "base-files", "base-passwd")) {
            "Core system package removal must be handled explicitly in the native terminal"
        }
        return apt + when (action) {
            Action.UPDATE_INDEX -> listOf("-o", "APT::Update::Error-Mode=any", "update")
            Action.INSTALL -> listOf("-y", "--no-remove", "install", "--", pkg)
            Action.REMOVE -> listOf("-y", "remove", "--", pkg)
            Action.UPGRADE_ONE -> listOf("-y", "--no-remove", "--only-upgrade", "install", "--", pkg)
            Action.UPGRADE_SYSTEM -> listOf("-y", "--no-remove", "upgrade")
            Action.CLEAN_CACHE -> listOf("clean")
        }
    }

    internal fun packageCommand(distro: LinuxTerminalRuntime, action: Action, value: String): String {
        val argv = mutationArgv(distro, action, value)
        val prefix = "export LC_ALL=C DEBIAN_FRONTEND=noninteractive; " +
            "if [ -n \"\$AGCLIO_APT_PROXY\" ] && [ -z \"\$http_proxy\" ] && [ -z \"\$HTTP_PROXY\" ]; then " +
            "export http_proxy=\"\$AGCLIO_APT_PROXY\"; fi; "
        // APT's fallback pattern matching must not turn a missing exact name
        // into a different package. Resolve a real binary package first.
        val check = if (action in setOf(Action.INSTALL, Action.UPGRADE_ONE, Action.REMOVE)) {
            val pkg = quote(packageName(value))
            val candidate = "apt-cache show --no-all-versions -- $pkg | grep -Fx " + quote("Package: " + value.substringBefore(':')) + " >/dev/null || { echo 'Exact package not found in APT cache'; exit 2; }; "
            if (action == Action.REMOVE || action == Action.UPGRADE_ONE) {
                val format = quote("\${db:Status-Abbrev}\\t\${Essential}\\t\${Priority}\\n")
                val installed = "status=\$(dpkg-query -W -f=$format -- $pkg) || exit; " +
                    "printf '%s\\n' \"\$status\" | grep '^ii' >/dev/null || { echo 'Package is not fully installed; inspect dpkg audit'; exit 2; }; "
                val protected = if (action == Action.REMOVE)
                    "printf '%s\\n' \"\$status\" | grep -E '[[:space:]](yes|required)([[:space:]]|$)' >/dev/null && { echo 'Essential or required package; use native terminal'; exit 2; }; "
                    else ""
                installed + protected
            } else candidate
        } else ""
        return prefix + check + "exec " + argv.joinToString(" ", transform = ::quote)
    }

    /** Simulation is advisory, APT resolves again at execution time. */
    suspend fun preview(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        action: Action, value: String): Observation {
        require(action in setOf(Action.INSTALL, Action.REMOVE, Action.UPGRADE_ONE, Action.UPGRADE_SYSTEM))
        val argv = mutationArgv(distro, action, value)
        return read(context, distro, policy, listOf(argv.first(), "-s") + argv.drop(1).filterNot { it == "-y" })
    }

    suspend fun preparePackage(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        action: Action, value: String): PackagePlan = withContext(Dispatchers.IO) {
        mutationArgv(distro, action, value)
        LinuxEnvironmentLease.use(context, distro).use {
            val identity = requireNotNull(LinuxMaintenanceTransaction.environmentIdentity(context, distro))
            val preview = if (action in setOf(Action.INSTALL, Action.REMOVE, Action.UPGRADE_ONE, Action.UPGRADE_SYSTEM))
                preview(context, distro, policy, action, value) else null
            PackagePlan(identity, action, value, preview)
        }
    }

    fun parseInstalled(output: String): List<PackageRow> = output.lineSequence().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size != 6 || !name.matches(f[0]) || f[2].length !in 2..3) return@mapNotNull null
        PackageRow(f[0], f[1], f[2], f[3].toLongOrNull()?.takeIf { it >= 0 }, f[4] == "yes" || f[5] == "required")
    }.toList()

    suspend fun packages(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        query: Query, value: String = "") = read(context, distro, policy, queryArgv(distro, query, value))

    /** Only short read probes may be cancelled through the ordinary collector. */
    private suspend fun read(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        argv: List<String>, timeout: Long = 30): Observation = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.independentLinux(context, distro, policy)
        val handle = runtime.start(RuntimeLaunchRequest(argv, workingDirectory = "/", environment = mapOf("LC_ALL" to "C"),
            redirectErrorStream = true, owner = RuntimeExecutionOwner(RuntimeExecutionRole.COMMAND)))
        val result = collectRuntimeCommand(handle, System.nanoTime(), timeout, trimOutput = false,
            maxOutputBytes = 2 * 1024 * 1024) {}
        Observation(result.exitCode, result.output)
    }

    suspend fun overview(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Overview =
        withContext(Dispatchers.IO) {
            LinuxEnvironmentLease.use(context, distro).use {
                val selection = LinuxEnvironmentManager.selectExecutor(context, distro, LinuxExecutorSelector.preference(policy), diagnostics = true)
                val root = LinuxEnvironmentManager.rootfs(context, distro)
                val image = selection.availability.image
                val source = if (image == null) null else if (LinuxInstalledImageReceipt.present(root.parentFile!!.toPath()))
                    LinuxInstalledImageReceipt.source(root.parentFile!!.toPath(), distro) else "legacy-marker"
                val guest = if (selection.selected == null) Observation(-1, selection.reason)
                else try {
                    read(context, distro, policy, listOf("/bin/sh", "-c", overviewScript))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Observation(-1, LinuxCompatibility.failureDetail("Guest overview query", failure).take(1024))
                }
                val native = File(context.applicationInfo.nativeLibraryDir)
                val artifacts = (listOf(File(native, "libagclio_runtime_core.so")) +
                    listOf("libagclio_local_bridge.so", "libagclio_codex_cloud.so")
                        .map { File(native, it) }.filter { it.exists() } +
                    selection.attempts.flatMap { LinuxEnvironmentManager.executorFiles(context, it.executor) })
                    .distinctBy { it.absolutePath }.map(::artifactObservation) +
                    (if (selection.attempts.any { it.executor == LinuxExecutor.PROOT })
                        listOf(prootBundleObservation(context)) else emptyList())
                Overview(image, source, selection.executor?.title, selection.selected?.mode?.name,
                    selection.availability.kernel, selection.availability.pageSize, selection.availability.abi,
                    guest, (listOf(selection.reason) + selection.selected?.probedCapabilities.orEmpty()
                        .map { (name, value) -> "$name: $value" }).joinToString("\n"),
                    artifacts,
                    selection.executor?.let { LinuxCompatibility.observedHostVersion(context, LinuxEnvironmentManager.executorFiles(context, it)) },
                    selection.availability.api, context.applicationInfo.targetSdkVersion)
            }
        }

    /** Explicit overview only, never another startup probe or acceptance decision. */
    private fun prootBundleObservation(context: Context): String = runCatching {
        val expectedPaths = LinuxEnvironmentManager.executorFiles(context, LinuxExecutor.PROOT)
            .associateBy { "jniLibs/arm64-v8a/" + it.name }
        fun asset(name: String) = context.assets.open("proot/$name").use { input ->
            val bytes = input.readNBytes(1024 * 1024 + 1)
            require(bytes.size <= 1024 * 1024) { "Oversized PRoot manifest" }
            bytes
        }
        fun digest(input: java.io.InputStream): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) hash.update(buffer, 0, n)
            }
            return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        val entries = asset("SHA256SUMS").decodeToString().lineSequence().filter { it.isNotBlank() }.map { line ->
            val match = checkNotNull(Regex("([0-9a-f]{64})  (jniLibs/arm64-v8a/[^/]+)").matchEntire(line))
            match.groupValues[2] to match.groupValues[1]
        }.toList()
        val sums = entries.toMap()
        require(entries.size == expectedPaths.size && sums.keys == expectedPaths.keys) { "PRoot checksum file set mismatch" }
        val matches = expectedPaths.all { (path, file) ->
            file.isFile && file.inputStream().use(::digest) == sums[path]
        }
        val names = context.assets.list("proot").orEmpty().toSet()
        val origin = when {
            "provenance.json" in names && "packages.tsv" !in names -> {
                val bytes = asset("provenance.json")
                val metadata = org.json.JSONObject(bytes.decodeToString())
                val hashes = metadata.getJSONObject("artifact_sha256")
                require(metadata.getString("origin") == "source" &&
                    hashes.keys().asSequence().toSet() == sums.keys &&
                    sums.all { (path, hash) -> hashes.getString(path) == hash }) { "Candidate provenance mismatch" }
                "source " + metadata.getString("profile") + " · provenance SHA256=" +
                    bytes.inputStream().use(::digest)
            }
            "packages.tsv" in names && "provenance.json" !in names ->
                "stable deb · packages manifest SHA256=" + asset("packages.tsv").inputStream().use(::digest)
            else -> error("Unknown or ambiguous PRoot origin")
        }
        "PRoot $origin · installed hashes " + if (matches) "match packaged record (acceptance not established)" else "MISMATCH"
    }.getOrElse { LinuxCompatibility.failureDetail("PRoot artifact observation", it).take(1024) }

    /** Observation only: inode identity and load geometry do not attest execution. */
    private fun artifactObservation(file: File): String {
        val stamp = LinuxCompatibility.stamp(file)
        val elf = runCatching { RuntimeElf.read(file) }
        val geometry = elf.getOrNull()?.loadGeometry16k?.let { if (it) "aligned" else "mismatch" } ?: "unknown"
        val details = elf.getOrNull()?.let {
            "${it.abi} · PT_INTERP=${it.interpreter ?: "none"}"
        } ?: (elf.exceptionOrNull()?.javaClass?.simpleName ?: "not ELF")
        return "${file.name} · ${stamp.length} bytes · ${stamp.device ?: "?"}:${stamp.inode ?: "?"}" +
            " · mtime=${stamp.modified} · 16KB PT_LOAD=$geometry · $details"
    }

    private val overviewScript = """
        printf '%s\n' '--- Guest release ---'
        if [ -r /etc/os-release ]; then cat /etc/os-release; else printf '%s\n' unknown; fi
        printf '%s\n' '--- Guest identity ---'
        id
        printf 'SHELL=%s\n' "${'$'}SHELL"
        printf 'Guest architecture: '; uname -m
        printf 'Guest page size: '
        if command -v getconf >/dev/null 2>&1; then
            getconf PAGESIZE 2>/dev/null || getconf PAGE_SIZE 2>/dev/null || printf '%s\n' unknown
        else printf '%s\n' unknown; fi
        printf '%s\n' '--- libc ---'
        if command -v getconf >/dev/null 2>&1; then getconf GNU_LIBC_VERSION 2>/dev/null || true; fi
        if command -v ldd >/dev/null 2>&1; then ldd --version 2>&1 | head -n 4; fi
        printf '%s\n' '--- Native dependencies ---'
        for x in sh apt-get dpkg apk rpm dnf dnf5 ps ss netstat git curl; do
            if command -v "${'$'}x" >/dev/null 2>&1; then printf '%s: available\n' "${'$'}x"; else printf '%s: missing\n' "${'$'}x"; fi
        done
        for x in /root /etc /usr /var /tmp /bin/sh; do
            if [ -e "${'$'}x" ]; then printf '%s: present\n' "${'$'}x"; else printf '%s: missing\n' "${'$'}x"; fi
        done
    """.trimIndent()

    suspend fun processes(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy) =
        read(context, distro, policy, listOf("/bin/sh", "-c",
            "if command -v ps >/dev/null 2>&1; then exec ps -eo pid,ppid,stat,comm; else echo 'ps unavailable'; exit 127; fi"))

    enum class Binding { LOOPBACK, ALL_INTERFACES, SPECIFIC_ADDRESS, UNKNOWN }
    data class Port(val protocol: String, val family: String?, val address: String, val port: Int,
        val binding: Binding, val ownerObservation: String?)
    data class PortReport(val sockets: List<Port>, val complete: Boolean, val diagnostics: String, val observedAt: Long)

    /** ss -4/-6 is tagged separately to avoid inventing IPv4/IPv6 for '*' binds.
     * netstat's tcp6/udp6 tokens identify IPv6; ambiguous forms stay unknown. */
    internal fun parsePorts(output: String, exit: Int): PortReport {
        val sockets = mutableListOf<Port>()
        val diagnostics = mutableListOf<String>()
        var family: String? = null
        var source: String? = null
        var unknown = false
        var completed = false
        for (line in output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            when (line) {
                "agclio-sockets=ss4" -> { source = "ss"; family = "IPv4"; continue }
                "agclio-sockets=ss6" -> { source = "ss"; family = "IPv6"; continue }
                "agclio-sockets=netstat" -> { source = "netstat"; family = null; continue }
                "agclio-sockets=complete" -> { completed = true; continue }
            }
            if (line.startsWith("Active Internet") || line.startsWith("Proto ")) continue
            val parts = line.split(Regex("\\s+"), limit = 7)
            val proto = parts.firstOrNull()?.lowercase()
            if (source == null || proto !in setOf("tcp", "udp", "tcp6", "udp6") ||
                parts.size < (if (source == "ss") 6 else 5)) {
                diagnostics.add(line.take(512)); unknown = true; continue
            }
            val endpoint = parts[if (source == "ss") 4 else 3]
            val port = endpoint.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
            val addr = endpoint.substringBeforeLast(':', "").removePrefix("[").removeSuffix("]")
            if (port == null || addr.isEmpty()) { unknown = true; diagnostics.add(line.take(512)); continue }
            val ip = addr.substringBefore('%')
            val token = checkNotNull(proto)
            val protocol = token.removeSuffix("6").uppercase()
            val version = family ?: if (token.endsWith("6") || ip.contains(':')) "IPv6"
                else if (ip.matches(Regex("[0-9]+(\\.[0-9]+){3}"))) "IPv4" else null
            val binding = when {
                ip in setOf("*", "0.0.0.0", "::") -> Binding.ALL_INTERFACES
                ip == "::1" || ip.startsWith("127.") || ip.startsWith("::ffff:127.") -> Binding.LOOPBACK
                ip.contains(':') || ip.matches(Regex("[0-9]+(\\.[0-9]+){3}")) -> Binding.SPECIFIC_ADDRESS
                else -> Binding.UNKNOWN
            }
            val owner = if (source == "ss") parts.getOrNull(6)?.takeIf { it.startsWith("users:") } else null
            sockets.add(Port(protocol, version, addr, port, binding, owner))
        }
        return PortReport(sockets.distinct(), exit == 0 && completed && !unknown,
            diagnostics.take(20).joinToString("\n"), System.currentTimeMillis())
    }

    suspend fun ports(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): PortReport {
        val observed = read(context, distro, policy, listOf("/bin/sh", "-c", """
            if command -v ss >/dev/null 2>&1; then
                printf '%s\n' agclio-sockets=ss4
                ss -4 -H -lntup
                a=${'$'}?
                printf '%s\n' agclio-sockets=ss6
                ss -6 -H -lntup
                b=${'$'}?
                if [ "${'$'}a" = 0 ] && [ "${'$'}b" = 0 ]; then
                    printf '%s\n' agclio-sockets=complete
                    exit 0
                fi
                exit 1
            elif command -v netstat >/dev/null 2>&1; then
                printf '%s\n' agclio-sockets=netstat
                netstat -lntu && printf '%s\n' agclio-sockets=complete
            else
                echo 'Socket observations unavailable'
                exit 127
            fi
        """.trimIndent()))
        return parsePorts(observed.output, observed.exitCode)
    }

    fun systemPaths(distro: LinuxTerminalRuntime): List<String> = listOf("/root", "/etc", "/var/log",
        when (family(distro)) {
            PackageFamily.APT -> "/etc/apt"
            PackageFamily.APK -> "/etc/apk"
            PackageFamily.RPM -> "/etc/yum.repos.d"
        }, "/root/.config", "/opt/agclio")

    suspend fun startPackage(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy,
        plan: PackagePlan): String = withContext(Dispatchers.IO) {
        require(plan.preview == null || plan.preview.exitCode == 0)
        mutationArgv(distro, plan.action, plan.value)
        require(LinuxMaintenanceTransaction.environmentIdentity(context, distro) == plan.targetIdentity) {
            "Environment changed after confirmation"
        }
        RuntimeHostClient.connect(context)
        RuntimeHostClient.startPackage(context, distro, policy, plan.action, plan.value, plan.targetIdentity)
    }
}
