// Kotlin - storage/FlutterPrefsMigrationTest.kt - upgrading over the Dart app
// imports legacy Flutter shared_preferences blobs once.
package com.mobileagent.storage

import com.mobileagent.mcp.McpStorage
import com.mobileagent.mcp.McpStore
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlutterPrefsMigrationTest {

    private class MemSettings(var value: String? = null) : SettingsStorage {
        override suspend fun read(): String? = value

        override suspend fun write(value: String) {
            this.value = value
        }
    }

    private class MemMcp(var value: String? = null) : McpStorage {
        override suspend fun read(): String? = value

        override suspend fun write(value: String) {
            this.value = value
        }
    }

    private class PrefixCipher : AtRestCipher {
        override fun encrypt(plain: String): String = "enc1:$plain"

        override fun decrypt(stored: String): String? = stored.removePrefix("enc1:")
    }

    @Test
    fun settingsImportLegacyFlutterBlobOnce() = runBlocking {
        val storage = MemSettings()
        val legacySettings = Settings(
            onboarded = true,
            provider = "openrouter",
            apiKey = "sk-legacy",
            model = "vendor/model-a",
            permissionMode = PermissionMode.MANUAL,
        ).toJsonString()
        var legacyReads = 0
        val store = SettingsStore(storage, PrefixCipher()) {
            legacyReads++
            "enc1:$legacySettings"
        }

        val loaded = store.load()
        assertTrue(loaded.onboarded)
        assertEquals("openrouter", loaded.provider)
        assertEquals("sk-legacy", loaded.apiKey)
        assertEquals("vendor/model-a", loaded.model)
        assertEquals(PermissionMode.MANUAL, loaded.permissionMode)
        assertTrue(storage.value!!.startsWith("enc1:"))

        val second = store.load()
        assertEquals(1, legacyReads)
        assertEquals("sk-legacy", second.apiKey)
    }

    @Test
    fun mcpImportLegacyFlutterBlobOnce() = runBlocking {
        val storage = MemMcp()
        val legacyJson =
            """[{"id":"s1","name":"One","endpoint":"https://mcp.example","token":"tok"}]"""
        var legacyReads = 0
        val store = McpStore(storage, PrefixCipher()) {
            legacyReads++
            "enc1:$legacyJson"
        }

        val servers = store.load()
        assertEquals(1, servers.size)
        assertEquals("s1", servers.single().id)
        assertEquals("tok", servers.single().token)
        assertTrue(storage.value!!.startsWith("enc1:"))

        assertEquals(servers, store.load())
        assertEquals(1, legacyReads)
    }
}
