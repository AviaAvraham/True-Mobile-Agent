// Kotlin - mcp/McpStore.kt - encrypted MCP server configs over DataStore
//
// Fresh Kotlin schema (no Flutter shared_preferences importer): DataStore
// file `mobile_agent_kotlin_mcp`, key `mobile_agent.mcp.v1`, value = encrypted
// JSON array of McpServerConfig (`enc1:<base64>` via AtRestCipher, same
// Keystore alias as settings). Legacy plaintext blobs still load because
// KeystoreAtRestCipher.decrypt passes unprefixed strings through.
package com.mobileagent.mcp

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.mobileagent.model.tolerantJson
import com.mobileagent.storage.AtRestCipher
import com.mobileagent.storage.KeystoreAtRestCipher
import com.mobileagent.tools.McpServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray

/** Thin key/value seam under [McpStore] so JVM tests can use memory. */
interface McpStorage {
    suspend fun read(): String?

    suspend fun write(value: String)
}

class DataStoreMcpStorage(
    private val dataStore: DataStore<Preferences>,
) : McpStorage {
    override suspend fun read(): String? = dataStore.data.first()[KEY]

    override suspend fun write(value: String) {
        dataStore.edit { prefs -> prefs[KEY] = value }
    }

    companion object {
        /** Fresh key for the Kotlin schema (no migration from Flutter prefs). */
        val KEY: Preferences.Key<String> = stringPreferencesKey("mobile_agent.mcp.v1")
        const val FILE_NAME = "mobile_agent_kotlin_mcp"

        fun create(context: Context): DataStore<Preferences> =
            PreferenceDataStoreFactory.create(
                produceFile = { context.preferencesDataStoreFile(FILE_NAME) },
            )
    }
}

class McpStore(
    private val storage: McpStorage,
    private val cipher: AtRestCipher,
    /** One-shot reader for the old Flutter SharedPreferences MCP blob. */
    private val legacyFlutterRaw: (() -> String?)? = null,
) {
    suspend fun load(): List<McpServerConfig> {
        val raw = try {
            storage.read()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        if (raw.isNullOrEmpty()) {
            val imported = importLegacyFlutter()
            if (imported != null) return imported
            return emptyList()
        }
        return decodeServers(cipher, raw).orEmpty()
    }

    private suspend fun importLegacyFlutter(): List<McpServerConfig>? {
        val legacy = try {
            legacyFlutterRaw?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (legacy.isNullOrEmpty()) return null
        val imported = decodeServers(cipher, legacy) ?: return null
        save(imported)
        return imported
    }

    suspend fun save(servers: List<McpServerConfig>) {
        val json = JsonArray(servers.map { it.toJson() }).toString()
        val stored = try {
            cipher.encrypt(json)
        } catch (_: Exception) {
            json
        }
        storage.write(stored)
    }

    companion object {
        fun create(
            context: Context,
            cipher: AtRestCipher = KeystoreAtRestCipher(),
        ): McpStore = McpStore(
            DataStoreMcpStorage(DataStoreMcpStorage.create(context)),
            cipher,
            legacyFlutterRaw = {
                com.mobileagent.storage.readFlutterPref(context, "mobile_agent.mcp.v1")
            },
        )
    }
}

private fun decodeServers(cipher: AtRestCipher, raw: String): List<McpServerConfig>? {
    val plain = try {
        cipher.decrypt(raw)
    } catch (_: Exception) {
        null
    }
    if (plain.isNullOrEmpty()) return null
    return try {
        val decoded = tolerantJson.parseToJsonElement(plain)
        val list = decoded as? JsonArray ?: return null
        list.mapNotNull { McpServerConfig.fromJson(it) }
    } catch (_: Exception) {
        null
    }
}
