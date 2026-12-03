package ai.antigem.data.local

enum class LinuxNetworkStatus { UNKNOWN, OFFLINE, UNVALIDATED, VALIDATED, BLOCKED }
enum class LinuxNetworkTransport { WIFI, CELLULAR, VPN, ETHERNET, OTHER }
enum class LinuxPrivateDns { UNKNOWN, OFF, OPPORTUNISTIC, STRICT }
enum class LinuxDnsConfiguration { UNKNOWN, WRITTEN, GUEST, UNAVAILABLE }
enum class LinuxResolverStatus { UNKNOWN, MISSING, FILE, LINK, BROKEN_LINK, SYSTEMD_STUB, UNSAFE }

data class LinuxNetworkSnapshot(
    val network: Long? = null,
    val present: Boolean? = null,
    val validated: Boolean? = null,
    val transports: Set<LinuxNetworkTransport> = emptySet(),
    val capabilitiesKnown: Boolean = false,
    val linkKnown: Boolean = false,
    val blocked: Boolean? = null,
    val servers: List<String> = emptyList(),
    val privateDns: LinuxPrivateDns = LinuxPrivateDns.UNKNOWN,
    val interfaceName: String? = null,
    val nat64Prefix: String? = null,
    val ipv4: Boolean = false,
    val ipv6: Boolean = false,
    val excludedServers: Int = 0,
    val searchDomains: List<String> = emptyList()
) : java.io.Serializable {
    val status: LinuxNetworkStatus get() = when {
        present == false -> LinuxNetworkStatus.OFFLINE
        present == null -> LinuxNetworkStatus.UNKNOWN
        blocked == true -> LinuxNetworkStatus.BLOCKED
        validated == true -> LinuxNetworkStatus.VALIDATED
        else -> LinuxNetworkStatus.UNVALIDATED
    }
    /** The app's default network supplies the resolver, including VPN DNS.
     * Encrypted Android DNS cannot be represented by a plain nameserver entry. */
    val directAllowed: Boolean get() = present == true && linkKnown &&
        blocked != true && privateDns == LinuxPrivateDns.OFF

    /** Only when the app's resolver cannot be translated into ordinary nameservers. */
    val requiresAndroidHttps: Boolean get() = present == true && linkKnown && blocked != true &&
        (privateDns == LinuxPrivateDns.STRICT || privateDns == LinuxPrivateDns.OPPORTUNISTIC || servers.isEmpty())

    fun available(id: Long) = LinuxNetworkSnapshot(network = id, present = true)
    fun lost(id: Long) = if (network == id) LinuxNetworkSnapshot(present = false) else this
    fun capabilities(id: Long, validated: Boolean, transports: Set<LinuxNetworkTransport>) =
        if (network != id) this else copy(validated = validated, transports = transports, capabilitiesKnown = true)
    fun links(id: Long, servers: List<String>, privateDns: LinuxPrivateDns, interfaceName: String?,
        nat64Prefix: String?, ipv4: Boolean, ipv6: Boolean, excluded: Int, domains: List<String> = emptyList()) =
        if (network != id) this else copy(servers = servers, privateDns = privateDns, linkKnown = true,
            interfaceName = interfaceName, nat64Prefix = nat64Prefix, ipv4 = ipv4, ipv6 = ipv6,
            excludedServers = excluded, searchDomains = domains)
    fun blocked(id: Long, blocked: Boolean) = if (network != id) this else copy(blocked = blocked)
    fun directServers(manual: List<String>?) = manual ?: if (directAllowed) servers else emptyList()
}
