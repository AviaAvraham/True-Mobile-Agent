// Kotlin - ui/UiTestSupport.kt - shared Compose/Robolectric harness helpers
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import com.mobileagent.ui.theme.AppPalette
import com.mobileagent.ui.theme.AppTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Composable
fun TestHarness(
    background: Color = AppPalette.ink,
    content: @Composable () -> Unit,
) {
    AppTheme {
        Box(Modifier.fillMaxSize().background(background)) {
            ProvideAppNotice { content() }
        }
    }
}

fun userMessage(text: String = "hello phone", edited: Boolean = false): ChatMessage =
    ChatMessage(id = "u1", role = Role.USER, text = text, edited = edited)

fun assistantMessage(
    text: String = "Answer text.",
    reasoning: String = "",
    edited: Boolean = false,
    streaming: Boolean = false,
): ChatMessage = ChatMessage(
    id = "a1",
    role = Role.ASSISTANT,
    text = text,
    reasoning = reasoning,
    edited = edited,
    streaming = streaming,
)

fun toolRow(
    id: String,
    name: String = "read_file",
    args: String = "{}",
    text: String = "ok",
    error: Boolean = false,
): ChatMessage = ChatMessage(
    id = id,
    role = Role.TOOL,
    text = text,
    toolName = name,
    toolArgs = args,
    isError = error,
)

const val SHELL_ARGS = """{"command": "adb install -r dist/app.apk"}"""

class FakeClipboard : ClipboardManager {
    val written = mutableListOf<String>()
    override fun getText(): AnnotatedString? = written.lastOrNull()?.let { AnnotatedString(it) }
    override fun setText(annotatedString: AnnotatedString) {
        written.add(annotatedString.text)
    }
}

fun parseObject(raw: String): JsonObject = Json.parseToJsonElement(raw) as JsonObject
