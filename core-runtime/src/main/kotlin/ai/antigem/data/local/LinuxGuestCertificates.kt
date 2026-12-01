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
        systemBundle: () -> ByteArray = ::androidSystemBundle): Map<String, String> {
        // Explicit trust configuration is authoritative for the launch.
        if (explicit.keys.any { it in overrides }) return emptyMap()
        if (nativeBundles.any { path ->
                LinuxRootfsIdentity.resolve(root, path)?.let { it.isFile && it.length() > 0 && it.canRead() } == true
            }) return emptyMap()
        val etc = File(root, "etc")
        if (!Files.isDirectory(etc.toPath(), NOFOLLOW_LINKS) ||
            etc.canonicalFile != File(root.canonicalFile, "etc")) return emptyMap()
        val target = File(root, fallback.removePrefix("/")).toPath()
        if (Files.exists(target, NOFOLLOW_LINKS) && !Files.isRegularFile(target, NOFOLLOW_LINKS))
            return emptyMap()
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
        return mapOf("SSL_CERT_FILE" to fallback, "CURL_CA_BUNDLE" to fallback,
            "REQUESTS_CA_BUNDLE" to fallback, "NODE_EXTRA_CA_CERTS" to fallback)
    }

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
