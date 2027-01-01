// Kotlin - ui/SettingsFieldOptionsTest.kt - Dart input contract for settings fields.
package com.mobileagent.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsFieldOptionsTest {

    @Test
    fun settingsFieldsDisableAutocorrectAndUsePasswordKeyboardForSecrets() {
        val plain = settingsFieldKeyboardOptions(KeyboardOptions.Default, obscure = false)
        assertEquals(false, plain.autoCorrectEnabled)
        assertEquals(KeyboardType.Unspecified, plain.keyboardType)

        val secret = settingsFieldKeyboardOptions(KeyboardOptions.Default, obscure = true)
        assertEquals(KeyboardType.Password, secret.keyboardType)
        assertEquals(false, secret.autoCorrectEnabled)

        // Explicit keyboard types (URL, number) are preserved.
        val uri = settingsFieldKeyboardOptions(
            KeyboardOptions(keyboardType = KeyboardType.Uri),
            obscure = false,
        )
        assertEquals(KeyboardType.Uri, uri.keyboardType)
        assertEquals(false, uri.autoCorrectEnabled)
    }
}
