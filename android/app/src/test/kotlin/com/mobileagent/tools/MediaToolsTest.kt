// Kotlin - tools/MediaToolsTest.kt - Phase 5a list_media / view_image coverage
package com.mobileagent.tools

import com.mobileagent.model.Settings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaToolsTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private lateinit var platform: FakeToolPlatform

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("media_tools_test").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        platform = FakeToolPlatform()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private suspend fun run(
        name: String,
        args: kotlinx.serialization.json.JsonObject,
        settings: Settings = Settings(),
    ): ToolResult = tool(name).run(
        args,
        testCtx(storageRoot = root, settings = settings, platform = platform),
    )

    @Test
    fun listMediaFormatsItemsAndForwardsKindAndLimit() = runBlocking {
        platform.mediaResult = listOf(
            mapOf(
                "uri" to "content://media/external/video/media/7",
                "name" to "clip.mp4",
                "size" to 2048L,
                "date" to 1_700_000_000_000L,
                "album" to "Camera",
            ),
        )
        val result = run("list_media", argsOf("kind" to "video", "limit" to 5))
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("1 video items (newest first)\n"))
        assertTrue(result.content.contains("clip.mp4"))
        assertTrue(result.content.contains("album=Camera"))
        assertTrue(result.content.contains("content://media/external/video/media/7"))
        assertTrue(result.content.contains("2.0 KB"))
        val sent = platform.calls.single { it.method == "media" }
        assertEquals("video", sent.args["kind"])
        assertEquals(5, sent.args["limit"])

        platform.mediaResult = emptyList()
        val empty = run("list_media", argsOf())
        assertTrue(empty.content.contains("No image items in the gallery."))
    }

    @Test
    fun listMediaSurfacesThePlatformError() = runBlocking {
        platform.mediaError = IllegalStateException(
            "No media access. Grant Photos access in Settings > Apps > Mobile Agent > Permissions.",
        )
        val result = run("list_media", argsOf())
        assertTrue(result.isError)
        assertTrue(result.content.contains("No media access"))
    }

    @Test
    fun viewImageRefusesTextOnlyModels() = runBlocking {
        val result = run(
            "view_image",
            argsOf("path" to "pic.jpg"),
            settings = Settings(vision = false),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("marked as text-only"))
        assertTrue(platform.calls.none { it.method == "encodeImage" })
    }

    @Test
    fun viewImageAttachesAndAcceptsContentUris() = runBlocking {
        val result = run("view_image", argsOf("path" to "~/pic.jpg"), settings = Settings(vision = true))
        assertFalse(result.isError)
        assertEquals(
            "Attached: $root/pic.jpg (100x50, sent at 80x40). Look at the image.",
            result.content,
        )
        assertEquals(1, result.images.size)
        assertEquals("aW1n", result.images.single().base64)
        assertEquals("pic.jpg", result.images.single().label)
        assertEquals("$root/pic.jpg", platform.calls.single { it.method == "encodeImage" }.args["path"])

        val uri = "content://media/external/images/media/42"
        val fromUri = run("view_image", argsOf("path" to uri), settings = Settings(vision = true))
        assertFalse(fromUri.isError)
        assertTrue(fromUri.content.startsWith("Attached: $uri "))
        assertEquals(uri, platform.calls.last { it.method == "encodeImage" }.args["path"])
        // content:// skips resolvePath and the storage guard.
        assertTrue(platform.calls.none { it.method == "allFiles" })
    }

    @Test
    fun viewImageReportsEmptyOrFailedEncodes() = runBlocking {
        platform.encodeResult = mapOf(
            "base64" to "",
            "width" to 0,
            "height" to 0,
            "scaledWidth" to 0,
            "scaledHeight" to 0,
        )
        val empty = run("view_image", argsOf("path" to "~/pic.jpg"), settings = Settings(vision = true))
        assertTrue(empty.isError)
        assertTrue(empty.content.contains("Could not read image"))

        platform.encodeError = IllegalArgumentException("File not found: $root/missing.jpg")
        val failed = run("view_image", argsOf("path" to "~/missing.jpg"), settings = Settings(vision = true))
        assertTrue(failed.isError)
        assertTrue(failed.content.contains("File not found"))
    }
}
