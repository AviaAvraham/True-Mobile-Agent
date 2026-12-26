// Kotlin - storage/SettingsStore.kt - encrypted settings blob over DataStore
package com.mobileagent.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.mobileagent.model.Settings
import com.mobileagent.model.SettingsSerializer
import com.mobileagent.model.tolerantJson
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.jsonObject

/** Thin key/value seam under SettingsStore so JVM tests can use memory. */
interface SettingsStorage {
    suspend fun read(): String?

    suspend fun write(value: String)
}

class DataStoreSettingsStorage(
    private val dataStore: DataStore<Preferences>,
) : SettingsStorage {
    override suspend fun read(): String? = dataStore.data.first()[KEY]

    override suspend fun write(value: String) {
        dataStore.edit { prefs -> prefs[KEY] = value }
    }

    companion object {
        /** Fresh key for the Kotlin schema (no migration from Flutter prefs). */
        val KEY: Preferences.Key<String> = stringPreferencesKey("mobile_agent.settings.v1")
        const val FILE_NAME = "mobile_agent_kotlin_settings"

        fun create(context: Context): DataStore<Preferences> =
            PreferenceDataStoreFactory.create(
                produceFile = { context.preferencesDataStoreFile(FILE_NAME) },
            )
    }
}

class SettingsStore(
    private val storage: SettingsStorage,
    private val cipher: AtRestCipher,
) {
    suspend fun load(): Settings {
        val raw = storage.read()
        if (raw.isNullOrEmpty()) return Settings()
        val plain = try {
            cipher.decrypt(raw)
        } catch (_: Exception) {
            null
        }
        if (plain.isNullOrEmpty()) return Settings()
        return try {
            val obj = tolerantJson.parseToJsonElement(plain).jsonObject
            Settings.fromJsonObject(obj)
        } catch (_: Exception) {
            Settings()
        }
    }

    suspend fun save(settings: Settings) {
        val json = tolerantJson.encodeToString(SettingsSerializer, settings)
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
        ): SettingsStore = SettingsStore(
            DataStoreSettingsStorage(DataStoreSettingsStorage.create(context)),
            cipher,
        )
    }
}
