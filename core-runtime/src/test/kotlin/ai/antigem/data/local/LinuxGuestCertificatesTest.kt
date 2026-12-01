package ai.antigem.data.local

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class LinuxGuestCertificatesTest {
    @Test fun fallbackIsSeparateAndDoesNotReplaceNativeTrust() {
        val root = Files.createTempDirectory("agclio-ca").toFile()
        try {
            val etc = root.resolve("etc").apply { mkdir() }
            val bundle = "test bundle".toByteArray()
            val env = LinuxGuestCertificates.environment(root, emptyMap()) { bundle }
            val fallback = root.resolve(env.getValue("SSL_CERT_FILE").removePrefix("/"))
            assertArrayEquals(bundle, fallback.readBytes())
            val native = etc.resolve("ssl/certs/ca-certificates.crt")
            native.parentFile.mkdirs()
            native.writeText("distribution trust")
            assertTrue(LinuxGuestCertificates.environment(root, emptyMap()) { error("must not export") }.isEmpty())
            assertEquals("distribution trust", native.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun explicitTrustAndSymlinkTargetsAreNotOverwritten() {
        val root = Files.createTempDirectory("agclio-ca").toFile()
        try {
            val etc = root.resolve("etc").apply { mkdir() }
            assertTrue(LinuxGuestCertificates.environment(root, mapOf("CODEX_CA_CERTIFICATE" to "/custom")) {
                error("must not export")
            }.isEmpty())
            val target = root.resolve("outside").apply { writeText("untouched") }
            Files.createSymbolicLink(etc.resolve(".agclio-android-system-ca-v1.pem").toPath(), target.toPath())
            assertTrue(LinuxGuestCertificates.environment(root, emptyMap()) { error("must not export") }.isEmpty())
            assertEquals("untouched", target.readText())
        } finally { root.deleteRecursively() }
    }
}
