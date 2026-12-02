package dev.cem.runtime.resource

import dev.cem.contract.DocumentKey
import dev.cem.contract.ExecutionScope
import dev.cem.contract.ExtensionInstallation
import dev.cem.contract.FrameKey
import dev.cem.contract.InstallationRef
import dev.cem.contract.ProfileKey
import dev.cem.contract.TransportSessionId
import dev.cem.runtime.manifest.MatchPattern
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Test

class ResourceManagerTest {
    private val id = "a".repeat(32)
    private val profile = ProfileKey("regular")
    private val installation = InstallationRef(ExtensionInstallation(id, "generation"), 1)
    private var current = installation
    private var available = true
    private var onRead: () -> Unit = {}
    private var reads = 0
    private val manager = ResourceManager(
        catalog = { key, extension ->
            if (key != profile || extension != id) null else ResourceManager.Snapshot(
                current,
                listOf(ResourceManager.PublicRule(ResourceManager.ResourceGlob("public/*.css"), listOf(MatchPattern.parse("https://*.example.test/*")))),
                "script-src 'self'",
            ) { path, _ ->
                reads++
                onRead()
                path.toByteArray()
            }
        },
        liveExtension = { available },
        liveWebDocument = { available },
    )

    @Test fun privateResourcesRequireTheOwnerAndCurrentInstallGeneration() {
        val owner = ResourceManager.Requester.Extension(scope())
        val path = url("options.html")
        val loaded = manager.load(owner, path) as ResourceManager.Result.Loaded
        assertEquals("text/html", loaded.mime)
        assertEquals("options.html", loaded.data.decodeToString())
        assertEquals("script-src 'self'", loaded.extensionPagesCsp)
        assertEquals(ResourceManager.Result.Denied, manager.load(web("https://a.example.test"), path))
        assertEquals(ResourceManager.Result.Denied, manager.load(owner.copy(scope = scope(installation.copy(generation = 2))), path))
        assertEquals(ResourceManager.Result.Denied, manager.load(owner.copy(scope = scope().copy(profile = ProfileKey("other"))), path))
        assertEquals(1, reads)
        onRead = { current = current.copy(generation = 2) }
        assertEquals(ResourceManager.Result.Denied, manager.load(owner, path))
    }

    @Test fun webResourcesRequireBothTheDeclaredPathAndTheTrustedOrigin() {
        val path = url("public/site.css")
        val loaded = manager.load(web("https://a.example.test/"), path) as ResourceManager.Result.Loaded
        assertEquals("text/css", loaded.mime)
        assertEquals(ResourceManager.Result.Denied, manager.load(web("https://a.example.test.attacker.test/"), path))
        assertEquals(ResourceManager.Result.Denied, manager.load(web("http://a.example.test/"), path))
        assertEquals(ResourceManager.Result.Denied, manager.load(web("https://a.example.test/path"), path))
        assertEquals(ResourceManager.Result.Denied, manager.load(web("https://a.example.test/"), url("public/site.js")))
        available = false
        assertEquals(ResourceManager.Result.Denied, manager.load(web("https://a.example.test/"), path))
        assertEquals(1, reads)
    }

    @Test fun malformedUrlsDoNotOpenASnapshotResource() {
        val owner = ResourceManager.Requester.Extension(scope())
        val prefix = "chrome-extension://$id"
        listOf("$prefix/../a", "$prefix/%2e%2e/a", "$prefix/public%2fa", "$prefix//a", "$prefix/a?x", "$prefix:8/a", "https://$id/a")
            .forEach { assertEquals(it, ResourceManager.Result.Denied, manager.load(owner, it)) }
        assertEquals(0, reads)
    }

    private fun scope(revision: InstallationRef = installation) =
        ExecutionScope(TransportSessionId("session"), profile, FrameKey("frame"), DocumentKey("doc"), revision)

    private fun web(origin: String) = ResourceManager.Requester.Web(ResourceManager.WebDocument(profile, DocumentKey("web"), URI(origin)))
    private fun url(path: String) = "chrome-extension://$id/$path"
}
