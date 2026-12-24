package ai.antigem.ui.run

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesignPreviewProtocolTest {
    @Test fun actualReceiptFieldsAreRequired() {
        val list=JSONObject("""{"previews":[{"methodFqn":"sample.CatalogKt.CatalogPreview"}]}""")
        assertEquals(listOf("sample.CatalogKt.CatalogPreview"),previewFqns(list))
        assertTrue(previewFqns(JSONObject("""{"name":"fake"}""")).isEmpty())
        val result=JSONObject("""{"results":[{"imagePath":"/tmp/result/CatalogPreview_0.png","componentTreePath":"/tmp/result/CatalogPreview_0.json"}]}""")
        assertEquals("/tmp/result/CatalogPreview_0.json",previewArtifact(result)?.getString("componentTreePath"))
        assertNull(previewArtifact(JSONObject("""{"imagePath":"/tmp/result/fake.png"}""")))
    }
    @Test fun onlyStartedEventYieldsLoopbackPreview() {
        val real="""[{"event":"widget_preview.started","params":{"url":"http://localhost:5173/"}}]"""
        assertEquals("http://localhost:5173/",flutterPreviewUrl(real))
        assertNull(flutterPreviewUrl("""[{"event":"widget_preview.initializing","params":{"url":"http://localhost:5173/"}}]"""))
        assertNull(flutterPreviewUrl("Listening at http://localhost:5173"))
        assertNull(flutterPreviewUrl(real.replace("localhost","example.invalid")))
        assertNull(flutterPreviewUrl(real.replace("localhost","user:secret@localhost")))
    }

    /** Raw component-tree artifact from a real Google Android CLI 1.1.17205650
     * run against Fixture.kt with AGP 9.5.1, Kotlin 2.4.21 and SDK 37.1.
     */
    @Test fun actualTreeSelectsAuthorCallSiteRatherThanSameBoundsFrameworkInternals() {
        val tree=javaClass.getResourceAsStream("/design-preview/actual-compose-1.1.17205650.json")!!.bufferedReader().use{JSONObject(it.readText())}
        val fqn="example.preview.FixtureKt.FixturePreview"
        val text=hitComponent(tree,100f,65f,fqn)!!
        assertEquals("Text",text.getString("name"))
        assertEquals(17,text.getJSONObject("sourceLocation").getInt("lineNumber"))
        val button=hitComponent(tree,50f,115f,fqn)!!
        assertEquals("Button",button.getString("name"))
        assertEquals("Fixture.kt",button.getJSONObject("sourceLocation").getString("fileName"))
        assertEquals(18,button.getJSONObject("sourceLocation").getInt("lineNumber"))
        assertEquals("preview_package_hash_match",previewSourceKind(button,fqn))
        assertEquals("other_package",previewSourceKind(button,"another.package.SomeKt.Preview"))
        assertEquals(18,hitComponent(tree,150f,165f,fqn)!!.getJSONObject("sourceLocation").getInt("lineNumber"))
        assertNull(hitComponent(tree,800f,430f,fqn))
    }
}
