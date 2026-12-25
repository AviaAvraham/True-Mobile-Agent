// Kotlin - tools/FileToolsTest.kt - Phase 5a port of tools_test.dart file tools
// plus deferred safety_test.dart write/delete cases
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

class FileToolsTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private val confirms = mutableListOf<Pair<String, String>>()
    private var confirmAnswer = true
    private var cancelled = false

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("file_tools_test").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        confirms.clear()
        confirmAnswer = true
        cancelled = false
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun ctx(
        settings: Settings = Settings(),
        platform: ToolPlatform? = null,
    ): ToolContext = testCtx(
        storageRoot = root,
        settings = settings,
        platform = platform,
        confirm = { title, body ->
            confirms.add(title to body)
            confirmAnswer
        },
        isCancelled = { cancelled },
    )

    private suspend fun run(
        name: String,
        args: kotlinx.serialization.json.JsonObject,
        settings: Settings = Settings(),
        platform: ToolPlatform? = null,
    ): ToolResult = tool(name).run(args, ctx(settings, platform))

    private fun file(relative: String): File = File("$root/$relative")

    private fun newFile(relative: String, content: String) {
        val f = file(relative)
        f.parentFile?.mkdirs()
        f.writeText(content)
    }

    // ---- file tools (tools_test.dart group 'file tools') -------------------

    @Test
    fun writeFileThenReadFileRoundTripWithOffsetLimit() = runBlocking {
        val wrote = run(
            "write_file",
            argsOf("path" to "~/notes/a.txt", "content" to "hello\nworld\nthird\n"),
        )
        assertFalse(wrote.isError)
        assertTrue(wrote.content.contains("Wrote 18 chars to"))
        assertEquals("hello\nworld\nthird\n", file("notes/a.txt").readText())

        val read = run("read_file", argsOf("path" to "~/notes/a.txt"))
        assertFalse(read.isError)
        // The trailing newline makes an empty final line, hence 4.
        assertTrue(read.content.contains("4 lines, 18 B"))
        assertTrue(read.content.contains("| hello"))
        assertTrue(read.content.contains("| third"))

        val slice = run(
            "read_file",
            argsOf("path" to "~/notes/a.txt", "offset" to 2, "limit" to 1),
        )
        assertTrue(slice.content.contains("| world"))
        assertFalse(slice.content.contains("| hello"))
        assertTrue(slice.content.contains("... 2 more lines"))
    }

    @Test
    fun appendAddsAtTheEndInsteadOfReplacing() = runBlocking {
        run("write_file", argsOf("path" to "log.txt", "content" to "first\n"))
        val appended = run(
            "write_file",
            argsOf("path" to "log.txt", "content" to "second", "append" to true),
        )
        assertFalse(appended.isError)
        assertTrue(appended.content.contains("Appended"))
        assertEquals("first\nsecond", file("log.txt").readText())
    }

    @Test
    fun overwriteAsksFirstCancelKeepsOldContentYesRewrites() = runBlocking {
        run("write_file", argsOf("path" to "doc.txt", "content" to "old"))

        confirmAnswer = false
        val refused = run("write_file", argsOf("path" to "doc.txt", "content" to "new"))
        assertEquals(1, confirms.size)
        assertEquals("Overwrite file?", confirms.single().first)
        assertFalse(refused.isError)
        assertTrue(refused.content.contains("Cancelled by the user"))
        assertEquals("old", file("doc.txt").readText())

        confirmAnswer = true
        cancelled = true
        val halted = run("write_file", argsOf("path" to "doc.txt", "content" to "new"))
        assertTrue(halted.content.contains("Cancelled by the user"))
        assertEquals("old", file("doc.txt").readText())

        cancelled = false
        val ok = run("write_file", argsOf("path" to "doc.txt", "content" to "new"))
        assertFalse(ok.isError)
        assertEquals("new", file("doc.txt").readText())
    }

    @Test
    fun writeFileRefusesWhenWritesAreDisabled() = runBlocking {
        val result = run(
            "write_file",
            argsOf("path" to "x.txt", "content" to "y"),
            settings = Settings(allowWrites = false),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("Writes are off"))
        assertFalse(file("x.txt").exists())
    }

    @Test
    fun deletePathRefusesTheStorageRoot() = runBlocking {
        val result = run("delete_path", argsOf("path" to "~"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("storage root or too close"))
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun deletePathAsksRespectsTheAnswerThenDeletes() = runBlocking {
        newFile("junk.txt", "x")

        confirmAnswer = false
        val refused = run("delete_path", argsOf("path" to "junk.txt"))
        assertEquals("Delete permanently?", confirms.single().first)
        assertTrue(refused.content.contains("Cancelled by the user"))
        assertTrue(file("junk.txt").exists())

        confirmAnswer = true
        val deleted = run("delete_path", argsOf("path" to "junk.txt"))
        assertFalse(deleted.isError)
        assertTrue(deleted.content.contains("Deleted"))
        assertFalse(file("junk.txt").exists())
    }

    @Test
    fun deletePathDeletesFoldersRecursivelyAndSkipsConfirmWhenOff() = runBlocking {
        file("tree/inner").mkdirs()
        newFile("tree/inner/deep.txt", "d")
        val result = run(
            "delete_path",
            argsOf("path" to "tree"),
            settings = Settings(
                permissionMode = com.mobileagent.model.PermissionMode.MANUAL,
                confirmDestructive = false,
            ),
        )
        assertFalse(result.isError)
        assertTrue(confirms.isEmpty())
        assertFalse(File("$root/tree").exists())
    }

    @Test
    fun deletePathReportsAMissingPath() = runBlocking {
        val result = run("delete_path", argsOf("path" to "ghost.txt"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("Nothing to delete"))
    }

    @Test
    fun movePathErrorsWhenTheTargetExists() = runBlocking {
        newFile("m1.txt", "data")
        newFile("m2.txt", "other")
        val result = run("move_path", argsOf("from" to "m1.txt", "to" to "m2.txt"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("already exists"))
        assertEquals("data", file("m1.txt").readText())
        assertEquals("other", file("m2.txt").readText())
    }

    @Test
    fun movePathRenamesIntoAFreshTargetReportingMissingSources() = runBlocking {
        newFile("m1.txt", "data")
        val missing = run("move_path", argsOf("from" to "ghost", "to" to "x.txt"))
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("Missing:"))

        val moved = run("move_path", argsOf("from" to "m1.txt", "to" to "sub/m3.txt"))
        assertFalse(moved.isError)
        assertTrue(moved.content.contains("Moved to"))
        assertFalse(file("m1.txt").exists())
        assertEquals("data", file("sub/m3.txt").readText())
    }

    @Test
    fun listDirSortsDirectoriesFirstAndFilesAfterAlphabetically() = runBlocking {
        File("$root/zzz").mkdirs()
        File("$root/mmm").mkdirs()
        newFile("bbb.txt", "b")
        newFile("aaa.txt", "a")

        val result = run("list_dir", argsOf("path" to "~"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("(4 entries)"))
        val lines = result.content.split("\n")
        val mmm = lines.indexOfFirst { it.contains("mmm/") }
        val zzz = lines.indexOfFirst { it.contains("zzz/") }
        val aaa = lines.indexOfFirst { it.contains("aaa.txt") }
        val bbb = lines.indexOfFirst { it.contains("bbb.txt") }
        assertTrue(mmm > 0)
        assertTrue(zzz > mmm)
        assertTrue(aaa > zzz)
        assertTrue(bbb > aaa)
    }

    @Test
    fun listDirHandlesEmptyAndMissingDirectories() = runBlocking {
        File("$root/empty").mkdirs()
        val empty = run("list_dir", argsOf("path" to "empty"))
        assertFalse(empty.isError)
        assertTrue(empty.content.contains("is empty."))

        val missing = run("list_dir", argsOf("path" to "~/nope"))
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("Not a directory:"))
    }

    @Test
    fun readFileReportsMissingAndBinaryFiles() = runBlocking {
        val missing = run("read_file", argsOf("path" to "ghost.txt"))
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("No such file"))

        File("$root/blob.bin").writeBytes(byteArrayOf(0, 1, 2))
        val binary = run("read_file", argsOf("path" to "blob.bin"))
        assertTrue(binary.isError)
        assertTrue(binary.content.contains("Binary file"))
    }

    // ---- deferred safety_test.dart write/delete cases -----------------------

    @Test
    fun writeFileCancelsThroughTheGateAndChangesNothing() = runBlocking {
        newFile("note.txt", "keep")
        confirmAnswer = false
        val result = run(
            "write_file",
            argsOf("path" to "~/note.txt", "content" to "overwritten"),
            settings = testSettings(),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("Cancelled by the user"))
        assertEquals("keep", file("note.txt").readText())
        assertEquals(1, confirms.size)
    }

    @Test
    fun writeFileWritesAfterTheGateAndTheUserApprove() = runBlocking {
        newFile("note.txt", "keep")
        confirmAnswer = true
        val result = run(
            "write_file",
            argsOf("path" to "~/note.txt", "content" to "overwritten"),
            settings = testSettings(),
        )
        assertFalse(result.isError)
        assertEquals("overwritten", file("note.txt").readText())
    }

    @Test
    fun deletePathRefusesTheStorageRootItself() = runBlocking {
        confirmAnswer = false
        val result = run("delete_path", argsOf("path" to "~"), settings = testSettings())
        assertTrue(result.isError)
        assertTrue(result.content.contains("Refusing to delete"))
        assertTrue(tempRoot.exists())
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun deletePathAsksBeforeANormalPathAndHonoursTheCancel() = runBlocking {
        newFile("doomed.txt", "bye")
        confirmAnswer = false
        val result = run(
            "delete_path",
            argsOf("path" to "~/doomed.txt"),
            settings = testSettings(),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("Nothing was deleted"))
        assertTrue(file("doomed.txt").exists())
        assertEquals(1, confirms.size)
    }

    @Test
    fun deletePathRefusesTheFilesystemRootProtectedSet() = runBlocking {
        val result = run("delete_path", argsOf("path" to "/"), settings = testSettings())
        assertTrue(result.isError)
        assertTrue(result.content.contains("outside the shared-storage root"))
        assertTrue(confirms.isEmpty())
    }

    // ---- extras: stat/search/grep/make_dir ----------------------------------

    @Test
    fun statPathReportsDirFileAndMissing() = runBlocking {
        File("$root/dir").mkdirs()
        newFile("dir/a.txt", "hi")
        val dir = run("stat_path", argsOf("path" to "dir"))
        assertFalse(dir.isError)
        assertTrue(dir.content.startsWith("dir  "))
        assertTrue(dir.content.contains("(1 entries)"))

        val fileResult = run("stat_path", argsOf("path" to "dir/a.txt"))
        assertFalse(fileResult.isError)
        assertTrue(fileResult.content.contains("size: 2 (2 B)"))
        assertTrue(fileResult.content.contains("extension: txt"))

        val missing = run("stat_path", argsOf("path" to "ghost"))
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("Does not exist"))
    }

    @Test
    fun searchFilesFindsByNameAndSkipsDotAndAndroidFolders() = runBlocking {
        newFile("docs/readme.md", "a")
        newFile("docs/notes.txt", "b")
        newFile("docs/.hidden/secret-readme.txt", "c")
        newFile("Android/readme-android.txt", "d")

        val result = run("search_files", argsOf("query" to "README", "root" to "~"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("1 matches under"))
        assertTrue(result.content.contains("readme.md"))
        assertFalse(result.content.contains("secret-readme"))
        assertFalse(result.content.contains("readme-android"))

        val none = run("search_files", argsOf("query" to "zzz"))
        assertTrue(none.content.contains("No match for"))
    }

    @Test
    fun grepFilesMatchesRegexCaseInsensitivelyAndRejectsBadRegex() = runBlocking {
        newFile("a.txt", "Alpha\nsecond line with needle\n")
        newFile("b.bin", "needle in binary extension")

        val result = run("grep_files", argsOf("pattern" to "NEEDLE", "root" to "~"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("a.txt:2: second line with needle"))
        assertFalse(result.content.contains("b.bin"))

        val bad = run("grep_files", argsOf("pattern" to "(", "root" to "~"))
        assertTrue(bad.isError)
        assertTrue(bad.content.contains("Bad regex:"))

        val none = run("grep_files", argsOf("pattern" to "unfindable", "root" to "~"))
        assertTrue(none.content.contains("No matches for"))
    }

    @Test
    fun makeDirCreatesRecursivelyAndRefusesWritesOff() = runBlocking {
        val created = run("make_dir", argsOf("path" to "one/two"))
        assertFalse(created.isError)
        assertTrue(created.content.contains("Created"))
        assertTrue(File("$root/one/two").isDirectory)

        val refused = run(
            "make_dir",
            argsOf("path" to "three"),
            settings = Settings(allowWrites = false),
        )
        assertTrue(refused.isError)
        assertTrue(refused.content.contains("Writes are off in Settings."))
    }
}
