package ai.antigem.data.local

/** HTTPS archive sources are separate artifacts from the pinned Docker manifest.
 * Only fixed distribution/release/architecture paths may be resolved. */
internal object LinuxImageSources {
    enum class Format { ROOTFS, OCI }
    data class Source(
        val label: String, val base: String, val directory: String,
        val filename: String, val checksum: String, val format: Format,
    )

    fun preferDomestic(networkCountry: String?, region: String): Boolean =
        (networkCountry?.takeIf { it.isNotBlank() } ?: region).equals("CN", ignoreCase = true)

    private fun officialMinimal(
        distro: LinuxTerminalRuntime,
        label: String,
        base: String,
        includeRocky: Boolean,
    ): Source? = when (distro) {
        LinuxTerminalRuntime.UBUNTU -> Source(label, base,
            "ubuntu-cdimage/ubuntu-base/releases/24.04.5/release/",
            "ubuntu-base-24.04.5-base-arm64.tar.gz", "SHA256SUMS", Format.ROOTFS)
        LinuxTerminalRuntime.ALPINE -> Source(label, base,
            "alpine/v3.23/releases/aarch64/", "alpine-minirootfs-3.23.8-aarch64.tar.gz",
            "alpine-minirootfs-3.23.8-aarch64.tar.gz.sha256", Format.ROOTFS)
        LinuxTerminalRuntime.FEDORA -> Source(label, base,
            "fedora/releases/44/Container/aarch64/images/",
            "Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz",
            "Fedora-Container-44-1.7-aarch64-CHECKSUM", Format.OCI)
        LinuxTerminalRuntime.ROCKY -> if (includeRocky) Source(label, base,
            "rockylinux/10.3/images/aarch64/",
            "Rocky-10-Container-Base-10.3-20261112.0.aarch64.oci.tar.xz",
            "Rocky-10-Container-Base-10.3-20261112.0.aarch64.oci.tar.xz.CHECKSUM", Format.OCI) else null
        LinuxTerminalRuntime.DEBIAN -> null
    }

    /** Official distribution archives only; mirrors share the same release artifact. */
    fun domestic(distro: LinuxTerminalRuntime): List<Source> = listOfNotNull(
        officialMinimal(distro, "Aliyun", "https://mirrors.aliyun.com/", includeRocky = true),
        officialMinimal(distro, "Huawei Cloud", "https://mirrors.huaweicloud.com/", includeRocky = true),
        officialMinimal(distro, "Tsinghua", "https://mirrors.tuna.tsinghua.edu.cn/", includeRocky = false),
        officialMinimal(distro, "USTC", "https://mirrors.ustc.edu.cn/", includeRocky = false),
    )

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
            LinuxTerminalRuntime.UBUNTU -> "ubuntu" to "24.04"
            LinuxTerminalRuntime.DEBIAN -> "debian" to "13"
            LinuxTerminalRuntime.ALPINE -> "alpine" to "3.23"
            LinuxTerminalRuntime.FEDORA -> "fedora" to "44"
            LinuxTerminalRuntime.ROCKY -> "rocky" to "10"
        }
        return values["ID"] == id && (version == release || version.startsWith("$release."))
    }
}
