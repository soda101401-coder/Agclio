package ai.antigem.data.local

/** User-selectable verified Linux image download source. */
enum class LinuxImageSourcePreference(val id: String) {
    AUTO("auto"),
    ALIYUN("aliyun"),
    HUAWEI_CLOUD("huawei"),
    TSINGHUA("tsinghua"),
    BFSU("bfsu"),
    DOCKER_HUB("docker_hub"),
    GCR("gcr"),
    CANONICAL("canonical"),
    LINUX_CONTAINERS("lxc");

    companion object {
        fun fromId(id: String?): LinuxImageSourcePreference =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/** HTTPS archive sources are separate artifacts from the pinned Docker manifest.
 * Only fixed distribution/release/architecture paths may be resolved. */
internal object LinuxImageSources {
    enum class Format { ROOTFS, OCI }
    data class Source(
        val label: String, val base: String, val directory: String,
        val filename: String, val checksum: String, val format: Format,
        val rolling: Boolean = false,
        val preference: LinuxImageSourcePreference = LinuxImageSourcePreference.AUTO,
    )
    data class Candidate(
        val source: Source, val url: String, val digest: String, val size: Long,
    )

    const val NPM_MIRROR_REGISTRY = "https://registry.npmmirror.com"
    const val NPM_OFFICIAL_REGISTRY = "https://registry.npmjs.org"

    private val CHINA_TIMEZONE_IDS = setOf(
        "Asia/Shanghai",
        "Asia/Chongqing",
        "Asia/Harbin",
        "Asia/Urumqi",
        "Asia/Kashgar",
        "PRC",
    )

    /** Pure time-zone check used for automatic Linux image mirror ordering. */
    fun isChinaTimeZone(
        timeZoneId: String = java.util.TimeZone.getDefault().id,
    ): Boolean = timeZoneId in CHINA_TIMEZONE_IDS

    /**
     * Determines domestic mirror preference purely from device language/region and time zone,
     * independent of carrier/SIM or proxy network state.
     */
    fun preferDomestic(
        locale: java.util.Locale = java.util.Locale.getDefault(),
        timeZoneId: String = java.util.TimeZone.getDefault().id,
    ): Boolean {
        if (locale.country.equals("CN", ignoreCase = true)) return true
        if (locale.language.equals("zh", ignoreCase = true) &&
            !locale.country.equals("TW", ignoreCase = true) &&
            !locale.country.equals("HK", ignoreCase = true) &&
            !locale.country.equals("MO", ignoreCase = true)
        ) return true
        return timeZoneId in CHINA_TIMEZONE_IDS
    }

    /** Ordered npm/pnpm registries for package installation with automatic failover. */
    fun npmRegistries(domestic: Boolean = preferDomestic()): List<String> =
        if (domestic) listOf(NPM_MIRROR_REGISTRY, NPM_OFFICIAL_REGISTRY)
        else listOf(NPM_OFFICIAL_REGISTRY, NPM_MIRROR_REGISTRY)

    private fun lxc(
        distro: LinuxTerminalRuntime,
        label: String,
        base: String,
        preference: LinuxImageSourcePreference,
    ): Source {
        val directory = when (distro) {
            LinuxTerminalRuntime.UBUNTU -> "ubuntu/resolute"
            LinuxTerminalRuntime.DEBIAN -> "debian/trixie"
            LinuxTerminalRuntime.ALPINE -> "alpine/3.23"
            LinuxTerminalRuntime.FEDORA -> "fedora/44"
            LinuxTerminalRuntime.ROCKY -> "rockylinux/10"
        }
        return Source(
            label, base, "images/$directory/arm64/default/",
            "rootfs.tar.xz", "SHA256SUMS", Format.ROOTFS, rolling = true, preference = preference,
        )
    }

    private fun ubuntuBase(
        label: String,
        base: String,
        prefix: String,
        preference: LinuxImageSourcePreference,
    ) = Source(
        label, base, "${prefix}ubuntu-base/releases/26.04.1/release/",
        "ubuntu-base-26.04.1-base-arm64.tar.gz", "SHA256SUMS", Format.ROOTFS, preference = preference,
    )

    private fun officialMinimal(
        distro: LinuxTerminalRuntime,
        label: String,
        base: String,
        includeRocky: Boolean,
        preference: LinuxImageSourcePreference,
    ): Source? = when (distro) {
        LinuxTerminalRuntime.UBUNTU -> ubuntuBase(label, base, "ubuntu-cdimage/", preference)
        LinuxTerminalRuntime.ALPINE -> Source(label, base,
            "alpine/v3.23/releases/aarch64/", "alpine-minirootfs-3.23.8-aarch64.tar.gz",
            "alpine-minirootfs-3.23.8-aarch64.tar.gz.sha256", Format.ROOTFS, preference = preference)
        LinuxTerminalRuntime.FEDORA -> Source(label, base,
            "fedora/releases/44/Container/aarch64/images/",
            "Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz",
            "Fedora-Container-44-1.7-aarch64-CHECKSUM", Format.OCI, preference = preference)
        LinuxTerminalRuntime.ROCKY -> if (includeRocky) Source(label, base,
            "rockylinux/10.3/images/aarch64/",
            "Rocky-10-Container-Base-10.3-20261112.0.aarch64.oci.tar.xz",
            "Rocky-10-Container-Base-10.3-20261112.0.aarch64.oci.tar.xz.CHECKSUM", Format.OCI, preference = preference) else null
        LinuxTerminalRuntime.DEBIAN -> null
    }

    /** Verified domestic mirrors serving identical official minimal base/container tarballs (same SHA-256). */
    fun domestic(distro: LinuxTerminalRuntime): List<Source> = listOfNotNull(
        officialMinimal(distro, "Aliyun", "https://mirrors.aliyun.com/", includeRocky = true, LinuxImageSourcePreference.ALIYUN),
        officialMinimal(distro, "Huawei Cloud", "https://mirrors.huaweicloud.com/", includeRocky = true, LinuxImageSourcePreference.HUAWEI_CLOUD),
        officialMinimal(distro, "Tsinghua", "https://mirrors.tuna.tsinghua.edu.cn/", includeRocky = false, LinuxImageSourcePreference.TSINGHUA),
    )

    /** Verified domestic LXC mirrors serving official rolling rootfs with matching SHA-256. */
    fun domesticLxcFallback(distro: LinuxTerminalRuntime): List<Source> = listOf(
        lxc(distro, "Tsinghua", "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/", LinuxImageSourcePreference.TSINGHUA),
        lxc(distro, "BFSU", "https://mirrors.bfsu.edu.cn/lxc-images/", LinuxImageSourcePreference.BFSU),
    )

    /** The first direct archive can be discovered even if registry calls are stuck. */
    fun international(distro: LinuxTerminalRuntime): List<Source> = buildList {
        if (distro == LinuxTerminalRuntime.UBUNTU) {
            add(ubuntuBase("Canonical", "https://cdimage.ubuntu.com/", "", LinuxImageSourcePreference.CANONICAL))
        }
        add(lxc(distro, "Linux Containers", "https://images.linuxcontainers.org/", LinuxImageSourcePreference.LINUX_CONTAINERS))
    }

    /** Verified selectable sources for a given distro, ordered by time zone with Auto first. */
    fun availablePreferences(
        distro: LinuxTerminalRuntime,
        chinaTimeZone: Boolean = isChinaTimeZone(),
    ): List<LinuxImageSourcePreference> {
        val chinaSources = buildList {
            domestic(distro).forEach { add(it.preference) }
            domesticLxcFallback(distro).forEach { add(it.preference) }
        }.distinct()
        val globalSources = buildList {
            if (distro == LinuxTerminalRuntime.UBUNTU) add(LinuxImageSourcePreference.CANONICAL)
            add(LinuxImageSourcePreference.DOCKER_HUB)
            add(LinuxImageSourcePreference.GCR)
            add(LinuxImageSourcePreference.LINUX_CONTAINERS)
        }
        return buildList {
            add(LinuxImageSourcePreference.AUTO)
            if (chinaTimeZone) {
                addAll(chinaSources)
                addAll(globalSources)
            } else {
                addAll(globalSources)
                addAll(chinaSources)
            }
        }.distinct()
    }

    /** Directory listings supply dates, not arbitrary download URLs. */
    fun snapshots(html: String): List<String> {
        val href = Regex("""(?i)href\s*=\s*["'](?:\./)?(\d{8}_\d{2}(?::|%3a)\d{2})/?["']""")
        val encodedColon = Regex("(?i)%3a")
        var newest: String? = null
        var previous: String? = null
        for (match in href.findAll(html)) {
            val snapshot = match.groupValues[1].replace(encodedColon, ":")
            if (newest == null || snapshot > newest) {
                previous = newest
                newest = snapshot
            } else if (snapshot != newest && (previous == null || snapshot > previous)) {
                previous = snapshot
            }
        }
        return listOfNotNull(newest, previous)
    }

    /** Accept GNU sha256sum and BSD/Fedora/Rocky SHA256 (filename) = digest. */
    fun checksum(text: String, filename: String): String? {
        val escaped = Regex.escape(filename)
        val gnu = Regex("""^([a-fA-F0-9]{64})\s+\*?(?:\./)?$escaped\s*$""")
        val bsd = Regex("""^SHA256\s*\((?:\./)?$escaped\)\s*=\s*([a-fA-F0-9]{64})\s*$""")
        return text.lineSequence().mapNotNull { line ->
            (gnu.matchEntire(line.trim()) ?: bsd.matchEntire(line.trim()))?.groupValues?.get(1)
                ?.lowercase()
        }.distinct().toList().singleOrNull()?.let { "sha256:$it" }
    }

    fun archiveHeader(source: Source, sample: ByteArray): Boolean = when {
        source.filename.endsWith(".gz") -> gzipHeader(sample)
        source.filename.endsWith(".xz") -> sample.take(6).toByteArray().contentEquals(
            byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00))
        else -> false
    }

    fun gzipHeader(sample: ByteArray): Boolean = sample.size >= 3 &&
        sample[0] == 0x1f.toByte() && sample[1] == 0x8b.toByte() && sample[2] == 8.toByte()

    fun archiveImage(distro: LinuxTerminalRuntime, hash: String): String =
        distro.image.substringBefore('@') + "@" + hash

    fun releaseMatches(distro: LinuxTerminalRuntime, osRelease: String): Boolean {
        val values = osRelease.lineSequence().mapNotNull { line ->
            val key = line.substringBefore('=', "")
            if (key !in listOf("ID", "VERSION_ID")) null
            else key to line.substringAfter('=').trim().trim('"', '\'')
        }.toMap()
        val version = values["VERSION_ID"] ?: return false
        val (id, release) = when (distro) {
            LinuxTerminalRuntime.UBUNTU -> "ubuntu" to "26.04"
            LinuxTerminalRuntime.DEBIAN -> "debian" to "13"
            LinuxTerminalRuntime.ALPINE -> "alpine" to "3.23"
            LinuxTerminalRuntime.FEDORA -> "fedora" to "44"
            LinuxTerminalRuntime.ROCKY -> "rocky" to "10"
        }
        return values["ID"] == id && (version == release || version.startsWith("$release."))
    }
}
