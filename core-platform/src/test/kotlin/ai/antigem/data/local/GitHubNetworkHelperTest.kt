package ai.antigem.data.local

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class GitHubNetworkHelperTest {
    @Test fun realHttp404RetainsRouteAndStatusForTextAndDownload() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/missing") { exchange -> exchange.sendResponseHeaders(404, -1); exchange.close() }
        server.start()
        val file = Files.createTempFile("gh-error", ".tmp").toFile()
        try {
            val url = "http://127.0.0.1:${server.address.port}/missing"
            val textError = GitHubNetworkHelper.fetchTextWithFailover(url).exceptionOrNull()
            assertTrue(textError?.message.orEmpty().contains("GitHub 直连: HTTP 404"))
            val downloadError = runCatching { GitHubNetworkHelper.downloadFileWithFailover(url, file) }.exceptionOrNull()
            assertTrue(downloadError?.message.orEmpty().contains("GitHub 直连: HTTP 404"))
            assertEquals(0L, file.length())
        } finally {
            server.stop(0)
            file.delete()
        }
    }

    @Test fun officialReleaseRoutesKeepExistingDirectFirstOrder() {
        val url = "https://github.com/cli/cli/releases/download/v2.108.0/gh_2.108.0_linux_arm64.tar.gz"
        assertEquals(listOf("GitHub 直连", "gh-proxy.com", "hk.gh-proxy.com", "ghfast.top"),
            GitHubNetworkHelper.buildRoutes(url).map { it.label })
    }
}
