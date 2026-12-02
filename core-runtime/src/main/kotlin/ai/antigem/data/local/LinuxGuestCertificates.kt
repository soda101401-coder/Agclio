package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64

/** Use the distribution's trust store first. A minimal image without a CA
 * bundle may use Android's system roots as a private fallback, not a TLS bypass.
 * Never import user-installed Android roots or overwrite the guest trust store. */
internal object LinuxGuestCertificates {
    private val nativeBundles = listOf(
        "/etc/ssl/certs/ca-certificates.crt",
        "/etc/pki/tls/certs/ca-bundle.crt",
        "/etc/ssl/cert.pem",
        "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem"
    )
    private const val fallback = "/etc/.agclio-android-system-ca-v1.pem"
    private val overrides = setOf("SSL_CERT_FILE", "SSL_CERT_DIR", "CODEX_CA_CERTIFICATE",
        "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "NODE_EXTRA_CA_CERTS", "GIT_SSL_CAINFO")

    internal fun environment(root: File, explicit: Map<String, String>,
        systemBundle: (() -> ByteArray)? = ::androidSystemBundle): Map<String, String> {
        // Explicit trust configuration is authoritative for the launch.
        if (explicit.keys.any { it in overrides }) return emptyMap()
        nativeBundles.firstOrNull { path ->
            LinuxRootfsIdentity.resolve(root, path)?.let { it.isFile && it.length() > 0 && it.canRead() } == true
        }?.let { return bundleEnvironment(it) }
        val etc = File(root, "etc")
        if (!Files.isDirectory(etc.toPath(), NOFOLLOW_LINKS) ||
            etc.canonicalFile != File(root.canonicalFile, "etc")) return emptyMap()
        return fallbackEnvironment(etc, fallback, systemBundle)
    }

    internal fun launchEnvironment(root: File, explicit: Map<String, String>): Map<String, String> {
        if (explicit.keys.any { it in overrides }) return emptyMap()
        val prepared = File(root, fallback.removePrefix("/"))
        if (!Files.isRegularFile(prepared.toPath(), NOFOLLOW_LINKS) || prepared.length() == 0L)
            return emptyMap()
        return environment(root, explicit, systemBundle = null)
    }

    /** Termux has no conventional /etc trust store. Prefer its package-managed CA. */
    internal fun termuxEnvironment(prefix: File, explicit: Map<String, String>,
        systemBundle: (() -> ByteArray)? = ::androidSystemBundle): Map<String, String> {
        if (explicit.keys.any { it in overrides }) return emptyMap()
        val etc = File(prefix, "etc")
        val root = prefix.canonicalFile.toPath()
        listOf("tls/cert.pem", "tls/certs/ca-certificates.crt", "ssl/cert.pem", "ssl/certs/ca-certificates.crt").forEach { relative ->
            val candidate = File(etc, relative)
            if (candidate.isFile && candidate.canRead() && candidate.length() > 0 &&
                candidate.canonicalFile.toPath().startsWith(root)) return bundleEnvironment(candidate.absolutePath)
        }
        if (!Files.isDirectory(etc.toPath(), NOFOLLOW_LINKS) ||
            etc.canonicalFile != File(prefix.canonicalFile, "etc")) return emptyMap()
        return fallbackEnvironment(etc, File(etc, fallback.substringAfterLast('/')).absolutePath, systemBundle)
    }

    private fun fallbackEnvironment(etc: File, launchPath: String,
        systemBundle: (() -> ByteArray)?): Map<String, String> {
        val target = File(etc, fallback.substringAfterLast('/')).toPath()
        if (Files.exists(target, NOFOLLOW_LINKS) && !Files.isRegularFile(target, NOFOLLOW_LINKS))
            return emptyMap()
        if (systemBundle == null) return if (Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) > 0)
            bundleEnvironment(launchPath) else emptyMap()
        val bundle = systemBundle()
        if (bundle.isEmpty()) return emptyMap()
        if (!Files.isRegularFile(target, NOFOLLOW_LINKS) ||
            Files.size(target) != bundle.size.toLong() || !Files.readAllBytes(target).contentEquals(bundle)) {
            val temp = Files.createTempFile(etc.toPath(), ".agclio-ca-", ".tmp")
            try {
                Files.write(temp, bundle)
                Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        return bundleEnvironment(launchPath)
    }

    private fun bundleEnvironment(path: String): Map<String, String> = mapOf(
        "SSL_CERT_FILE" to path, "CURL_CA_BUNDLE" to path,
        "REQUESTS_CA_BUNDLE" to path, "NODE_EXTRA_CA_CERTS" to path)

    private fun androidSystemBundle(): ByteArray {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
        val encoder = Base64.getMimeEncoder(64, byteArrayOf(10))
        val pem = buildString {
            val aliases = store.aliases().toList().filter { it.startsWith("system:") }.sorted()
            for (alias in aliases) {
                val certificate = store.getCertificate(alias) as? X509Certificate ?: continue
                if (certificate.basicConstraints < 0) continue
                append("-----BEGIN CERTIFICATE-----\n")
                append(encoder.encodeToString(certificate.encoded))
                append("\n-----END CERTIFICATE-----\n")
            }
        }
        return pem.toByteArray(Charsets.US_ASCII)
    }
}
