// Kotlin - storage/PersistenceTest.kt - Phase 1 port of test/persistence_test.dart
package com.mobileagent.storage

import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.Macro
import com.mobileagent.model.MacroStep
import com.mobileagent.model.MemoryNotes
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.ReturnToChatMode
import com.mobileagent.model.Role
import com.mobileagent.model.Routine
import com.mobileagent.model.RuntimeConfig
import com.mobileagent.model.Settings
import com.mobileagent.model.ThreadMeta
import com.mobileagent.model.ToolCall
import com.mobileagent.model.Usage
import com.mobileagent.model.tolerantJson
import com.mobileagent.support.Fixtures
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.util.Base64

private class MemorySettingsStorage(var value: String? = null) : SettingsStorage {
    override suspend fun read(): String? = value

    override suspend fun write(value: String) {
        this.value = value
    }
}

private class PlainCipher : AtRestCipher {
    override fun encrypt(plain: String): String = plain

    override fun decrypt(stored: String): String? = stored
}

private class PrefixedBase64Cipher : AtRestCipher {
    override fun encrypt(plain: String): String =
        KeystoreAtRestCipher.PREFIX +
            Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith(KeystoreAtRestCipher.PREFIX)) return stored
        return try {
            String(
                Base64.getDecoder().decode(stored.removePrefix(KeystoreAtRestCipher.PREFIX)),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            null
        }
    }
}

class PersistenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- settings ----------------------------------------------------------

    @Test
    fun everyFieldSurvivesJsonRoundTrip() {
        val settings = Settings(
            provider = "openrouter",
            baseUrl = "https://example.test/v1",
            apiKey = "sk-test",
            model = "vendor/model-a",
            temperature = 0.7,
            maxTokens = 2048,
            maxSteps = 25,
            stream = false,
            allowWrites = false,
            confirmDestructive = false,
            permissionMode = PermissionMode.AUTO,
            returnToChatMode = ReturnToChatMode.NEVER,
            classifierModel = "classifier/model",
            showToolDetails = true,
            vision = false,
            onboarded = true,
            systemPrompt = "be brief",
            fallbackModels = listOf("vendor/model-b"),
            keys = mapOf("openrouter" to "sk-stored", "opencode" to "sk-old"),
            recentModels = listOf("vendor/model-a", "vendor/model-b"),
            favoriteModels = listOf("vendor/model-b"),
            effortByModel = mapOf("vendor/model-a" to "high"),
        )

        val restored = Settings.fromJsonObject(
            Json.parseToJsonElement(settings.toJsonString()).jsonObject,
        )

        assertEquals("openrouter", restored.provider)
        assertEquals("https://example.test/v1", restored.baseUrl)
        assertEquals("sk-test", restored.apiKey)
        assertEquals("vendor/model-a", restored.model)
        assertEquals(0.7, restored.temperature ?: 0.0, 0.0)
        assertEquals(2048, restored.maxTokens)
        assertEquals(25, restored.maxSteps)
        assertFalse(restored.stream)
        assertFalse(restored.allowWrites)
        assertFalse(restored.confirmDestructive)
        assertEquals(PermissionMode.AUTO, restored.permissionMode)
        assertEquals(ReturnToChatMode.NEVER, restored.returnToChatMode)
        assertEquals("classifier/model", restored.classifierModel)
        assertTrue(restored.showToolDetails)
        assertFalse(restored.vision)
        assertTrue(restored.onboarded)
        assertEquals("be brief", restored.systemPrompt)
        assertEquals(listOf("vendor/model-b"), restored.fallbackModels)
        assertEquals(mapOf("openrouter" to "sk-stored", "opencode" to "sk-old"), restored.keys)
        assertEquals(listOf("vendor/model-a", "vendor/model-b"), restored.recentModels)
        assertEquals(listOf("vendor/model-b"), restored.favoriteModels)
        assertEquals(mapOf("vendor/model-a" to "high"), restored.effortByModel)
        assertEquals("high", restored.effortFor("vendor/model-a"))
        assertFalse(restored.autoApproveShell)

        // The golden fixture is exactly this JSON shape and parses identically.
        assertEquals(
            Fixtures.json("settings/settings_full.json"),
            Json.parseToJsonElement(settings.toJsonString()),
        )
        val fromFixture = Settings.fromJsonObject(Fixtures.obj("settings/settings_full.json"))
        assertEquals("openrouter", fromFixture.provider)
        assertEquals(2048, fromFixture.maxTokens)
        assertEquals(PermissionMode.AUTO, fromFixture.permissionMode)
        assertEquals(ReturnToChatMode.NEVER, fromFixture.returnToChatMode)
        assertEquals("classifier/model", fromFixture.classifierModel)
        assertEquals(mapOf("vendor/model-a" to "high"), fromFixture.effortByModel)
    }

    @Test
    fun unknownKeysAreIgnored() {
        val restored = Settings.fromJsonObject(
            Fixtures.obj("settings/settings_unknown_legacy.json"),
        )
        assertEquals("vendor/model-a", restored.model)
        // An unknown mode name falls back to manual, not a throw.
        assertEquals(PermissionMode.MANUAL, restored.permissionMode)
        assertEquals(mapOf("p" to "k"), restored.keys)
        assertEquals(mapOf("m" to "low"), restored.effortByModel)
        assertEquals(listOf("ok/model"), restored.fallbackModels)
        assertEquals(listOf("ok/model"), restored.recentModels)
    }

    @Test
    fun legacyAutoApproveShellBooleanMigratesToPermissionMode() {
        assertEquals(
            PermissionMode.UNRESTRICTED,
            Settings.fromJsonObject(buildJsonObject { put("autoApproveShell", true) }).permissionMode,
        )
        assertEquals(
            PermissionMode.MANUAL,
            Settings.fromJsonObject(buildJsonObject { put("autoApproveShell", false) }).permissionMode,
        )
        assertEquals(
            PermissionMode.MANUAL,
            Settings.fromJsonObject(JsonObject(emptyMap())).permissionMode,
        )
        // An explicit mode wins over the stale boolean.
        assertEquals(
            PermissionMode.AUTO,
            Settings.fromJsonObject(
                buildJsonObject {
                    put("permissionMode", "auto")
                    put("autoApproveShell", true)
                },
            ).permissionMode,
        )
    }

    @Test
    fun corruptSavedBlobFallsBackToDefaultsWithoutThrowing() = runBlocking {
        val storage = MemorySettingsStorage("{\"baseUrl\": \"https://x\", \"model\": ")
        val loaded = SettingsStore(storage, PlainCipher()).load()
        assertEquals(Settings.defaultBaseUrl, loaded.baseUrl)
        assertEquals(Settings.defaultModel, loaded.model)
        assertEquals(PermissionMode.MANUAL, loaded.permissionMode)
        assertTrue(loaded.effortByModel.isEmpty())
    }

    @Test
    fun settingsStoreRoundTripsThroughStorageAndEncrypts() = runBlocking {
        val storage = MemorySettingsStorage()
        val store = SettingsStore(storage, PrefixedBase64Cipher())
        store.save(
            Settings(
                baseUrl = "https://saved.test/v1",
                model = "saved/model",
                permissionMode = PermissionMode.UNRESTRICTED,
            ),
        )
        assertTrue(storage.value!!.startsWith(KeystoreAtRestCipher.PREFIX))
        assertFalse(storage.value!!.contains("https://saved.test/v1"))
        val loaded = store.load()
        assertEquals("https://saved.test/v1", loaded.baseUrl)
        assertEquals("saved/model", loaded.model)
        assertEquals(PermissionMode.UNRESTRICTED, loaded.permissionMode)
    }

    @Test
    fun unreadableEncryptedBlobFallsBackToDefaults() = runBlocking {
        val storage = MemorySettingsStorage(KeystoreAtRestCipher.PREFIX + "!!!not-base64")
        val loaded = SettingsStore(storage, PrefixedBase64Cipher()).load()
        assertEquals(Settings.defaultBaseUrl, loaded.baseUrl)
        assertEquals(PermissionMode.MANUAL, loaded.permissionMode)
    }

    // ---- runtime config ----------------------------------------------------

    @Test
    fun applyNeverTakesSecurityFieldsFromFile() {
        val base = Settings(
            allowWrites = false,
            confirmDestructive = true,
            permissionMode = PermissionMode.MANUAL,
            classifierModel = "gate/model",
            showToolDetails = true,
        )
        val applied = RuntimeConfig.apply(base, Fixtures.obj("storage/agent-config.json"))
        assertEquals(false, applied.allowWrites)
        assertEquals(true, applied.confirmDestructive)
        assertEquals(PermissionMode.MANUAL, applied.permissionMode)
        assertEquals("gate/model", applied.classifierModel)
        assertEquals(true, applied.showToolDetails)
        assertEquals(base.onboarded, applied.onboarded)
        assertEquals(base.provider, applied.provider)
        assertEquals(base.apiKey, applied.apiKey)
        assertEquals(base.keys, applied.keys)
        assertEquals(base.fallbackModels, applied.fallbackModels)
        assertEquals(base.recentModels, applied.recentModels)
        assertEquals(base.favoriteModels, applied.favoriteModels)
        assertEquals(base.effortByModel, applied.effortByModel)
        // Allowed knobs from the same fixture are applied.
        assertEquals("file/model", applied.model)
        assertEquals("https://file.test/v1", applied.baseUrl)
        assertEquals(30, applied.maxSteps)
        assertEquals(0.5, applied.temperature ?: 0.0, 0.0)
        assertEquals(false, applied.stream)
        assertEquals(true, applied.vision)
        assertEquals("from file", applied.systemPrompt)
    }

    @Test
    fun readToleratesMissingEmptyAndGarbageFile() {
        val store = RuntimeConfigStore(tmp.newFolder())
        assertTrue(store.read().isEmpty())

        val file = store.file()
        file.parentFile?.mkdirs()
        file.writeText("   ")
        assertTrue(store.read().isEmpty())

        file.writeText("{not json at all")
        assertTrue(store.read().isEmpty())

        // A json scalar is not an override map either.
        file.writeText("\"just a string\"")
        assertTrue(store.read().isEmpty())
    }

    @Test
    fun writeMergesPatchAndKeepsExistingKeys() {
        val store = RuntimeConfigStore(tmp.newFolder())
        store.write(mapOf("model" to JsonPrimitive("patched/model"), "maxSteps" to JsonPrimitive(7)))
        store.write(mapOf("maxSteps" to JsonPrimitive(12), "systemPrompt" to JsonPrimitive("hi")))
        val read = store.read()
        assertEquals(
            buildJsonObject {
                put("model", "patched/model")
                put("maxSteps", 12)
                put("systemPrompt", "hi")
            },
            read,
        )
        // The file on disk is readable indented json, not a binary blob.
        val raw = store.file().readText()
        assertEquals(read, Json.parseToJsonElement(raw))
        assertTrue(raw.contains("\n"))
    }

    @Test
    fun clearRemovesFileAndIsSafeWhenAbsent() {
        val store = RuntimeConfigStore(tmp.newFolder())
        store.write(mapOf("model" to JsonPrimitive("x")))
        assertTrue(store.file().exists())
        store.clear()
        assertFalse(store.file().exists())
        store.clear()
        assertTrue(store.read().isEmpty())
    }

    @Test
    fun applyStillAppliesAllowedKnobsFromFile() {
        val applied = RuntimeConfig.apply(
            Settings(),
            mapOf(
                "model" to JsonPrimitive("file/model"),
                "baseUrl" to JsonPrimitive("https://file.test/v1"),
                "maxSteps" to JsonPrimitive("30"),
                "temperature" to JsonPrimitive("0.5"),
                "stream" to JsonPrimitive("no"),
                "vision" to JsonPrimitive("yes"),
                "systemPrompt" to JsonPrimitive("from file"),
            ),
        )
        assertEquals("file/model", applied.model)
        assertEquals("https://file.test/v1", applied.baseUrl)
        assertEquals(30, applied.maxSteps)
        assertEquals(0.5, applied.temperature ?: 0.0, 0.0)
        assertFalse(applied.stream)
        assertTrue(applied.vision)
        assertEquals("from file", applied.systemPrompt)
    }

    // safety_test.dart:249-280 security invariants

    @Test
    fun ignoresEveryPermissionKeyInAgentConfigJson() {
        val base = Settings(
            permissionMode = PermissionMode.MANUAL,
            confirmDestructive = true,
            allowWrites = false,
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
        )
        val applied = RuntimeConfig.apply(
            base,
            mapOf(
                "permissionMode" to JsonPrimitive("unrestricted"),
                "autoApproveShell" to JsonPrimitive(true),
                "allowWrites" to JsonPrimitive(true),
                "confirmDestructive" to JsonPrimitive(false),
                "classifierModel" to JsonPrimitive("attacker-model"),
            ),
        )
        assertEquals(PermissionMode.MANUAL, applied.permissionMode)
        assertFalse(applied.autoApproveShell)
        assertFalse(applied.allowWrites)
        assertTrue(applied.confirmDestructive)
        assertEquals(base.classifierModel, applied.classifierModel)
    }

    @Test
    fun stillAppliesBenignKeysSoFileIsHonoured() {
        val base = Settings(
            permissionMode = PermissionMode.MANUAL,
            confirmDestructive = true,
            allowWrites = true,
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
        )
        val applied = RuntimeConfig.apply(
            base,
            mapOf("model" to JsonPrimitive("other-model"), "maxSteps" to JsonPrimitive(12)),
        )
        assertEquals("other-model", applied.model)
        assertEquals(12, applied.maxSteps)
    }

    // ---- thread store ------------------------------------------------------

    @Test
    fun threadSaveLoadListDeleteRoundTrip() {
        val store = ThreadStore.open(tmp.root)
        assertTrue(store.dir.absolutePath.endsWith("threads"))
        val thread = ChatThread(id = "t1", title = "First")
        thread.messages.addAll(
            listOf(
                ChatMessage(
                    id = "m1",
                    role = Role.ASSISTANT,
                    text = "doing it",
                    reasoning = "because",
                    toolCalls = listOf(ToolCall(id = "c1", name = "tap", arguments = "{\"x\":1}")),
                    usage = Usage(prompt = 10, completion = 5),
                ),
                ChatMessage(
                    id = "m2",
                    role = Role.TOOL,
                    toolCallId = "c1",
                    toolName = "tap",
                    toolArgs = "{\"x\":1}",
                    text = "tapped",
                    isError = true,
                ),
                ChatMessage(
                    id = "m3",
                    role = Role.USER,
                    text = "edited text",
                    edited = true,
                    images = listOf(
                        Attachment(base64 = "QUJD", mime = "image/png", label = "shot"),
                    ),
                ),
            ),
        )
        store.save(thread)

        val loaded = store.load("t1")
        assertNotNull(loaded)
        assertEquals("First", loaded!!.title)
        assertEquals(3, loaded.messages.size)
        assertEquals("because", loaded.messages[0].reasoning)
        assertEquals("c1", loaded.messages[0].toolCalls.single().id)
        assertEquals("{\"x\":1}", loaded.messages[0].toolCalls.single().arguments)
        assertEquals(15, loaded.messages[0].usage?.total)
        assertEquals("c1", loaded.messages[1].toolCallId)
        assertEquals("tap", loaded.messages[1].toolName)
        assertEquals("{\"x\":1}", loaded.messages[1].toolArgs)
        assertTrue(loaded.messages[1].isError)
        assertTrue(loaded.messages[2].edited)
        val image = loaded.messages[2].images.single()
        assertEquals("QUJD", image.base64)
        assertEquals("image/png", image.mime)
        assertEquals("shot", image.label)

        val metas = store.list()
        assertEquals(1, metas.size)
        assertEquals("t1", metas.single().id)
        assertEquals("First", metas.single().title)
        assertEquals(3, metas.single().count)
        assertEquals(
            thread.updatedAt.toEpochMilli(),
            metas.single().updatedAt.toEpochMilli(),
        )

        store.delete("t1")
        assertNull(store.load("t1"))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun threadListSortsNewestFirst() {
        val store = ThreadStore.open(tmp.root)
        store.save(ChatThread(id = "a"))
        Thread.sleep(20)
        store.save(ChatThread(id = "b"))
        Thread.sleep(20)
        store.save(ChatThread(id = "c"))
        val ids = store.list().map { it.id }
        assertEquals(listOf("c", "b", "a"), ids)
    }

    @Test
    fun pruneKeepsNewestThreads() {
        val store = ThreadStore.open(tmp.root)
        store.save(ChatThread(id = "old1"))
        Thread.sleep(20)
        store.save(ChatThread(id = "mid"))
        Thread.sleep(20)
        store.save(ChatThread(id = "new"))
        store.prune(keep = 2)
        val ids = store.list().map { it.id }
        assertEquals(listOf("new", "mid"), ids)
        assertNull(store.load("old1"))
        // keep >= count is a no-op, which is what protects an active thread.
        store.prune(keep = 40)
        assertEquals(2, store.list().size)
    }

    @Test
    fun halfWrittenJsonThreadIsSkippedNotFatal() {
        val store = ThreadStore.open(tmp.root)
        store.save(ChatThread(id = "good"))
        val badFile = File(store.dir, "broken.json")
        badFile.writeText("{\"id\": \"broken\", \"title\": \"trun")
        val metas = store.list()
        assertEquals(listOf("good"), metas.map { it.id })
        assertNull(store.load("broken"))
        store.prune(keep = 40)
        assertTrue(badFile.exists())
    }

    @Test
    fun brokenSidecarFallsBackToThreadJson() {
        val store = ThreadStore.open(tmp.root)
        val good = ChatThread(id = "legacy", title = "From json")
        store.save(good)
        File(store.dir, "legacy.meta").writeText("{corrupted sidecar")
        val metas = store.list()
        assertEquals(1, metas.size)
        assertEquals("legacy", metas.single().id)
        assertEquals("From json", metas.single().title)
        assertEquals(0, metas.single().count)
    }

    @Test
    fun saveKeepsOnlyNewestImagesOnDisk() {
        val store = ThreadStore.open(tmp.root)
        val thread = ChatThread(id = "imgs")
        for (i in 0 until 8) {
            thread.messages.add(
                ChatMessage(
                    id = "m$i",
                    role = Role.USER,
                    text = "pic $i",
                    images = listOf(Attachment(base64 = "img$i")),
                ),
            )
        }
        store.save(thread)
        val loaded = store.load("imgs")!!
        for (i in 0 until 2) {
            assertTrue(loaded.messages[i].images.isEmpty())
            assertEquals("pic $i\n[image not stored]", loaded.messages[i].text)
        }
        for (i in 2 until 8) {
            assertEquals("img$i", loaded.messages[i].images.single().base64)
        }
    }

    @Test
    fun loadReturnsNullForUnknownThread() {
        val store = ThreadStore.open(tmp.root)
        assertNull(store.load("never_saved"))
    }

    @Test
    fun saveIsAtomicAndLeavesNoTempFiles() {
        val store = ThreadStore.open(tmp.root)
        store.save(ChatThread(id = "atomic", title = "One"))
        store.save(ChatThread(id = "atomic", title = "Two").also { it.messages.add(ChatMessage(id = "m", role = Role.USER, text = "hi")) })
        val leftovers = store.dir.listFiles()!!.filter { it.name.endsWith(".tmp") }
        assertTrue(leftovers.isEmpty())
        val loaded = store.load("atomic")!!
        assertEquals("Two", loaded.title)
        assertEquals(1, loaded.messages.size)
        val raw = File(store.dir, "atomic.json").readText()
        assertEquals("Two", Json.parseToJsonElement(raw).jsonObject["title"]?.jsonPrimitive?.content)
        assertEquals("Two", store.list().single().title)
    }

    // ---- memory store ------------------------------------------------------

    @Test
    fun memoryAppendAddsOneDatedLine() {
        val store = MemoryStore(tmp.newFolder())
        val line = store.append("likes dark theme")
        assertTrue(
            Regex("^- \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} \u2014 likes dark theme$")
                .matches(line),
        )
        val text = store.read()
        assertEquals(line, text)
        assertEquals(1, text.split('\n').size)

        store.append("second note")
        val after = store.read()
        assertEquals(2, after.split('\n').size)
        assertTrue(after.contains("likes dark theme"))
        assertTrue(after.contains("second note"))
    }

    @Test
    fun memoryRemoveBySubstringCaseInsensitive() {
        val store = MemoryStore(tmp.newFolder())
        store.append("prefers COFFEE in the morning")
        store.append("hates rain")
        assertEquals(1, store.remove("coffee"))
        val text = store.read()
        assertFalse(text.contains("COFFEE"))
        assertTrue(text.contains("hates rain"))
        assertEquals(0, store.remove("not present anywhere"))
        assertEquals(text, store.read())
    }

    @Test
    fun memoryReadAndWriteCapAt12kCharacters() {
        val store = MemoryStore(tmp.newFolder())
        val blob = "x".repeat(MemoryStore.MAX_CHARS + 500)
        store.write(blob)
        assertEquals(MemoryStore.MAX_CHARS, store.read().length)
    }

    @Test
    fun memoryAppendDropsOldestLinesNeverNewOne() {
        val store = MemoryStore(tmp.newFolder())
        val seed = (0 until 40).joinToString("\n") { i -> "old line $i " + "y".repeat(300) }
        store.write(seed)
        assertTrue(seed.length > MemoryStore.MAX_CHARS)

        val line = store.append("the newest note")
        val text = store.read()
        assertTrue(text.length <= MemoryStore.MAX_CHARS)
        assertTrue(text.endsWith(line))
        assertTrue(text.contains("the newest note"))
        assertTrue(!text.contains("old line 0 "))
    }

    @Test
    fun memoryFixtureShapesAndFormattingHelpersRoundTrip() {
        val store = MemoryStore(tmp.newFolder())
        val fixture = Fixtures.text("storage/memory.md")
        store.file().writeText(fixture)
        assertEquals(fixture, store.read())
        val lines = MemoryNotes.splitLines(store.read())
        assertEquals(2, lines.size)
        assertTrue(Regex("^- \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} \u2014 .+$").matches(lines[0]))
        assertEquals(1, store.remove("coffee"))
        assertEquals(lines[0], store.read())
        assertEquals(
            "- 2026-12-03 09:05 \u2014 note",
            MemoryNotes.formatLine("  note  ", LocalDateTime.of(2026, 12, 3, 9, 5)),
        )
    }

    // ---- chat thread serialization ----------------------------------------

    @Test
    fun toolCallsImagesEditedReasoningAndUsageAllSurvive() {
        val raw = Fixtures.text("threads/thread_v1.json")
        val restored = ChatThread.fromJsonString(raw)

        assertEquals("t_full", restored.id)
        assertEquals("Everything", restored.title)
        assertEquals(1700000000000, restored.updatedAt.toEpochMilli())
        assertEquals(3, restored.messages.size)

        val assistant = restored.messages[0]
        assertEquals(Role.ASSISTANT, assistant.role)
        assertEquals("answering", assistant.text)
        assertEquals("thinking out loud", assistant.reasoning)
        assertEquals(2, assistant.toolCalls.size)
        assertEquals("call_1", assistant.toolCalls[0].id)
        assertEquals("shell", assistant.toolCalls[0].name)
        assertEquals("{\"cmd\":\"ls\"}", assistant.toolCalls[0].arguments)
        assertEquals(123, assistant.usage?.prompt)
        assertEquals(45, assistant.usage?.completion)
        assertEquals(1700000001000, assistant.createdAt.toEpochMilli())

        val user = restored.messages[1]
        assertTrue(user.edited)
        assertEquals("aGk=", user.images.single().base64)
        assertEquals("image/png", user.images.single().mime)
        assertEquals("x.png", user.images.single().label)

        val tool = restored.messages[2]
        assertEquals(Role.TOOL, tool.role)
        assertEquals("call_1", tool.toolCallId)
        assertEquals("shell", tool.toolName)
        assertEquals("{\"cmd\":\"ls\"}", tool.toolArgs)
        assertFalse(tool.isError)

        // Round trip the serialized form again.
        val again = ChatThread.fromJsonObject(
            Json.parseToJsonElement(restored.toJsonString()).jsonObject,
        )
        assertEquals(3, again.messages.size)
        assertEquals("thinking out loud", again.messages[0].reasoning)
        assertEquals(2, again.messages[0].toolCalls.size)
    }

    @Test
    fun missingFieldsDefaultSanely() {
        val thread = ChatThread.fromJsonObject(Fixtures.obj("threads/thread_minimal.json"))
        assertEquals("t_min", thread.id)
        assertEquals("New chat", thread.title)
        assertTrue(thread.messages.isEmpty())
        assertEquals(0, thread.updatedAt.toEpochMilli())

        val message = ChatThread.fromJsonString(
            """{"id": "t_min", "messages": [{}]}""",
        ).messages.single()
        assertEquals(Role.USER, message.role)
        assertEquals("", message.text)
        assertEquals("", message.reasoning)
        assertTrue(message.images.isEmpty())
        assertTrue(message.toolCalls.isEmpty())
        assertNull(message.toolCallId)
        assertFalse(message.isError)
        assertFalse(message.edited)
        assertNull(message.usage)
        assertTrue(message.id.isNotEmpty())
        val ageMinutes = java.time.Duration.between(message.createdAt, Instant.now())
            .toMinutes()
        assertTrue(Math.abs(ageMinutes) < 5)
    }

    @Test
    fun streamingFlagIsNotPersistedAndDefaultsToFalse() {
        val message = ChatMessage(id = "m", role = Role.ASSISTANT, streaming = true)
        val raw = tolerantJson.encodeToString(
            com.mobileagent.model.ChatMessageSerializer,
            message,
        )
        val restored = ChatMessage.fromJsonString(raw)
        assertFalse(restored.streaming)
    }

    @Test
    fun threadFixturesForMetaAndToolJobId() {
        val meta = ThreadMeta.fromJsonObject(Fixtures.obj("threads/thread_meta.json"))
        assertEquals("t_full", meta.id)
        assertEquals("Everything", meta.title)
        assertEquals(1700000000000, meta.updatedAt.toEpochMilli())
        assertEquals(3, meta.count)

        val jobMessage = ChatMessage.fromJsonObject(Fixtures.obj("threads/message_job_v1.json"))
        assertEquals(1042, jobMessage.toolJobId)
        val legacy = ChatMessage.fromJsonObject(
            Json.parseToJsonElement("""{"id":"r1","role":"tool","text":"exit: 0"}""").jsonObject,
        )
        assertNull(legacy.toolJobId)
        val copyKept = jobMessage.copyWith(text = "done")
        assertEquals(1042, copyKept.toolJobId)
        assertEquals(9, jobMessage.copyWith(toolJobId = 9).toolJobId)
    }

    // ---- macro/routine stores + tolerant JSON -----------------------------

    @Test
    fun macroStoreFixtureAndLimits() {
        val dir = tmp.newFolder()
        File(dir, "macros.json").writeText(Fixtures.text("storage/macros.json"))
        val store = MacroStore(dir)
        val fixture = store.list()
        assertEquals(1, fixture.size)
        assertEquals("1700000000000000", fixture.single().id)
        assertEquals("morning", fixture.single().name)
        assertEquals(1700000000000, fixture.single().createdAt.toEpochMilli())
        assertEquals(2, fixture.single().steps.size)
        assertEquals("ui_do", fixture.single().steps[1].tool)
        assertEquals(
            "n3",
            fixture.single().steps[1].args["tap"]?.jsonPrimitive?.content,
        )

        val dir2 = tmp.newFolder()
        val store2 = MacroStore(dir2)
        val steps = (0 until 50).map { MacroStep(tool = "t$it", args = JsonObject(emptyMap())) }
        val saved = store2.save("Big", steps)
        assertEquals(MacroStore.MAX_STEPS, saved.steps.size)
        assertEquals("Big", store2.find("big")?.name)
        for (i in 0 until 21) {
            store2.save("m$i", listOf(MacroStep(tool = "x")))
        }
        val names = store2.list().map { it.name }
        assertEquals(MacroStore.MAX_MACROS, names.size)
        assertFalse(names.contains("m0"))
        assertTrue(names.contains("m20"))
        assertTrue(store2.delete("m20"))
        assertFalse(store2.delete("nope"))
    }

    @Test
    fun routineStoreFixtureRoundTripAndSchedule() {
        val dir = tmp.newFolder()
        File(dir, "routines.json").writeText(Fixtures.text("storage/routines.json"))
        val store = RoutineStore(dir)
        val fixture = store.list()
        assertEquals(1, fixture.size)
        val routine = fixture.single()
        assertEquals("r1", routine.id)
        assertEquals("morning brief", routine.name)
        assertEquals(7, routine.hour)
        assertEquals(30, routine.minute)
        assertEquals("summarize notifications", routine.prompt)
        assertTrue(routine.daily)
        assertEquals("07:30 daily", routine.label)
        assertEquals(
            LocalDateTime.of(2026, 12, 3, 7, 30),
            routine.nextRun(LocalDateTime.of(2026, 12, 3, 6, 0)),
        )
        assertEquals(
            LocalDateTime.of(2026, 12, 4, 7, 30),
            routine.nextRun(LocalDateTime.of(2026, 12, 3, 8, 0)),
        )

        store.save(Routine(id = "r2", name = "evening", hour = 21, minute = 5, prompt = "wrap", daily = false))
        assertEquals("21:05", store.find("EVENING")?.label)
        assertTrue(store.delete("evening"))
        assertFalse(store.delete("evening"))
    }

    @Test
    fun tolerantJsonAcceptsUnknownKeysNumbersAsStringsAndCorruptFallback() {
        // Unknown keys in a thread are ignored.
        val thread = ChatThread.fromJsonString(
            """
            {
              "id": "t",
              "title": "T",
              "updatedAt": 1700000000000,
              "unknownTop": 42,
              "messages": [
                {"id": "m", "role": "user", "text": "hi", "extra": {"a": 1}}
              ]
            }
            """.trimIndent(),
        )
        assertEquals("t", thread.id)
        assertEquals(1, thread.messages.size)
        assertEquals("hi", thread.messages.single().text)

        // Numbers-as-strings in settings, routines, macros and messages.
        val settings = Settings.fromJsonObject(
            Json.parseToJsonElement(
                """{"maxSteps":"25","temperature":"0.7","maxTokens":"2048","stream":"false","vision":"yes"}""",
            ).jsonObject,
        )
        assertEquals(25, settings.maxSteps)
        assertEquals(0.7, settings.temperature ?: 0.0, 0.0)
        assertEquals(2048, settings.maxTokens)
        assertFalse(settings.stream)
        assertTrue(settings.vision)

        val routine = Routine.fromJsonObject(
            Json.parseToJsonElement(
                """{"id":"r","hour":"7","minute":"30","daily":"false"}""",
            ).jsonObject,
        )
        assertEquals(7, routine.hour)
        assertEquals(30, routine.minute)
        assertFalse(routine.daily)

        val macro = Macro.fromJsonObject(
            Json.parseToJsonElement(
                """{"id":"m","name":"n","createdAt":"1700000000000","steps":[{"tool":"t","args":{}}]}""",
            ).jsonObject,
        )
        assertEquals(1700000000000, macro.createdAt.toEpochMilli())
        assertEquals(1, macro.steps.size)

        val message = ChatMessage.fromJsonObject(
            Json.parseToJsonElement(
                """{"id":"m","role":"assistant","text":"x","createdAt":"1700000001000","toolJobId":"1042","usage":{"prompt_tokens":"12","completion_tokens":"3"}}""",
            ).jsonObject,
        )
        assertEquals(1700000001000, message.createdAt.toEpochMilli())
        assertEquals(1042, message.toolJobId)
        assertEquals(12, message.usage?.prompt)
        assertEquals(3, message.usage?.completion)

        val meta = ThreadMeta.fromJsonObject(
            Json.parseToJsonElement("""{"id":"t","updatedAt":"1700000000000","count":"3"}""")
                .jsonObject,
        )
        assertEquals(1700000000000, meta.updatedAt.toEpochMilli())
        assertEquals(3, meta.count)

        // Corrupt blobs fall back to empty lists / defaults.
        val corruptDir = tmp.newFolder()
        File(corruptDir, "macros.json").writeText("{oops")
        File(corruptDir, "routines.json").writeText("{oops")
        assertTrue(MacroStore(corruptDir).list().isEmpty())
        assertTrue(RoutineStore(corruptDir).list().isEmpty())
        val corruptStore = RuntimeConfigStore(corruptDir)
        File(corruptDir, "agent-config.json").writeText("{oops")
        assertTrue(corruptStore.read().isEmpty())
    }
}
