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
            val nativeEnv = LinuxGuestCertificates.environment(root, emptyMap()) { error("must not export") }
            assertEquals("/etc/ssl/certs/ca-certificates.crt", nativeEnv.getValue("SSL_CERT_FILE"))
            assertEquals(nativeEnv.getValue("SSL_CERT_FILE"), nativeEnv.getValue("NODE_EXTRA_CA_CERTS"))
            assertEquals(nativeEnv.getValue("SSL_CERT_FILE"), nativeEnv.getValue("GIT_SSL_CAINFO"))
            assertEquals("distribution trust", native.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun termuxUsesPrefixTrustAndFallsBackToPrivateSystemBundle() {
        val prefix = Files.createTempDirectory("agclio-termux-ca").toFile()
        try {
            val etc = prefix.resolve("etc").apply { mkdir() }
            val fallback = LinuxGuestCertificates.termuxEnvironment(prefix, emptyMap()) { "system".toByteArray() }
            assertEquals("system", java.io.File(fallback.getValue("SSL_CERT_FILE")).readText())
            val native = etc.resolve("tls/cert.pem")
            native.parentFile.mkdirs()
            native.writeText("termux trust")
            val env = LinuxGuestCertificates.termuxEnvironment(prefix, emptyMap()) { error("must not export") }
            assertEquals(native.absolutePath, env.getValue("SSL_CERT_FILE"))
            assertEquals(native.absolutePath, env.getValue("NODE_EXTRA_CA_CERTS"))
            assertTrue(LinuxGuestCertificates.termuxEnvironment(prefix, mapOf("SSL_CERT_FILE" to "/custom")) {
                error("must not export")
            }.isEmpty())
        } finally { prefix.deleteRecursively() }
    }

    @Test fun normalLaunchUsesOnlyPreparedTrustWithoutExportingAndroidRoots() {
        val root = Files.createTempDirectory("agclio-launch-ca").toFile()
        try {
            root.resolve("etc").mkdir()
            assertTrue(LinuxGuestCertificates.launchEnvironment(root, emptyMap()).isEmpty())
            assertTrue(LinuxGuestCertificates.termuxEnvironment(root, emptyMap(), systemBundle = null).isEmpty())
            LinuxGuestCertificates.environment(root, emptyMap()) { "prepared".toByteArray() }
            assertTrue(LinuxGuestCertificates.launchEnvironment(root, emptyMap()).containsKey("SSL_CERT_FILE"))
            assertTrue(LinuxGuestCertificates.launchEnvironment(root, mapOf("SSL_CERT_FILE" to "/custom")).isEmpty())
            val native = root.resolve("etc/ssl/certs/ca-certificates.crt")
            native.parentFile.mkdirs()
            native.writeText("native")
            assertEquals("/etc/ssl/certs/ca-certificates.crt",
                LinuxGuestCertificates.launchEnvironment(root, emptyMap()).getValue("SSL_CERT_FILE"))
        } finally { root.deleteRecursively() }
    }

    @Test fun nativeTrustWorksWithoutPreparedFallback() {
        val root = Files.createTempDirectory("agclio-native-launch-ca").toFile()
        try {
            val native = root.resolve("etc/ssl/certs/ca-certificates.crt")
            native.parentFile.mkdirs()
            native.writeText("distribution trust")
            val env = LinuxGuestCertificates.launchEnvironment(root, emptyMap())
            assertEquals("/etc/ssl/certs/ca-certificates.crt", env.getValue("SSL_CERT_FILE"))
            assertEquals(env.getValue("SSL_CERT_FILE"), env.getValue("NODE_EXTRA_CA_CERTS"))
            assertFalse(root.resolve("etc/.agclio-android-system-ca-v1.pem").exists())
            assertTrue(LinuxGuestCertificates.launchEnvironment(root, mapOf("CODEX_CA_CERTIFICATE" to "/custom")).isEmpty())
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
