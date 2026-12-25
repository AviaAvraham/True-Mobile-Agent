// Kotlin - tools/PathAndHtmlTest.kt - htmlToText fixture cases (tools_test +
// core_test) and the deferred core_test resolvePath / path-safety cases
package com.mobileagent.tools

import com.mobileagent.support.Fixtures
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PathAndHtmlTest {

    private val fixture = Fixtures.obj("tools/html_to_text_cases.json")

    // ---- htmlToText (tools_test.dart group 'htmlToText') --------------------

    @Test
    fun decodesNamedEntitiesIncludingNumericApostrophes() {
        val case = fixture["entities"]!!.jsonObject
        val text = htmlToText(case["html"]!!.jsonPrimitive.content)
        assertTrue(text.contains(case["contains"]!!.jsonPrimitive.content))
    }

    @Test
    fun blankReplacesNumericEntitiesAndNbspCollapsesToASpace() {
        // Current behaviour: named entities decode, numeric ones become spaces.
        for (item in fixture["numericAndNbsp"]!!.jsonArray) {
            val obj = item.jsonObject
            val html = obj["html"]!!.jsonPrimitive.content
            val expected = obj["equals"]!!.jsonPrimitive.content
            assertEquals(html, expected, htmlToText(html))
        }
    }

    @Test
    fun keepsHeadingsListItemsAndBrLineBreaks() {
        val case = fixture["headingsListsBreaks"]!!.jsonObject
        val text = htmlToText(case["html"]!!.jsonPrimitive.content)
        for (needle in case["contains"]!!.jsonArray) {
            assertTrue(needle.jsonPrimitive.content, text.contains(needle.jsonPrimitive.content))
        }
    }

    @Test
    fun stripsScriptWithAttributesStyleHeadSvgAndNoscript() {
        val case = fixture["stripsBlocks"]!!.jsonObject
        val text = htmlToText(case["html"]!!.jsonPrimitive.content)
        assertEquals(case["equals"]!!.jsonPrimitive.content, text)
    }

    @Test
    fun collapsesRunsOfWhitespaceAndTrims() {
        // Spaces before a newline survive; only leading indent after one is cut.
        val case = fixture["collapsesWhitespace"]!!.jsonObject
        val text = htmlToText(case["html"]!!.jsonPrimitive.content)
        assertEquals(case["equals"]!!.jsonPrimitive.content, text)
    }

    @Test
    fun coreDropsScriptsAndStylesKeepsStructure() {
        val case = fixture["coreDropsScriptsAndStyles"]!!.jsonObject
        val text = htmlToText(case["html"]!!.jsonPrimitive.content)
        for (needle in case["absent"]!!.jsonArray) {
            assertFalse(needle.jsonPrimitive.content, text.contains(needle.jsonPrimitive.content))
        }
        for (needle in case["contains"]!!.jsonArray) {
            assertTrue(needle.jsonPrimitive.content, text.contains(needle.jsonPrimitive.content))
        }
    }

    // ---- deferred core_test.dart paths cases --------------------------------

    private val root = "/storage/emulated/0"

    @Test
    fun expandsTildeAndSdcard() {
        assertEquals(root, resolvePath("~", root))
        assertEquals("$root/DCIM", resolvePath("~/DCIM", root))
        assertEquals("$root/Download", resolvePath("/sdcard/Download", root))
    }

    @Test
    fun keepsAbsolutePathsInsideTheRootRefusesOutsideOnes() {
        assertEquals("$root/DCIM/x.jpg", resolvePath("/storage/emulated/0/DCIM/x.jpg", root))
        assertEquals("$root/notes.txt", resolvePath("notes.txt", root))
        assertThrows(IllegalArgumentException::class.java) {
            resolvePath("/system/build.prop", root)
        }
    }

    // ---- deferred core_test.dart path safety cases --------------------------

    @Test
    fun refusesToClimbOutOfTheStorageRoot() {
        assertThrows(IllegalArgumentException::class.java) { resolvePath("/../..", root) }
        // ".." that stays inside the root resolves; climbing out throws.
        assertEquals(root, resolvePath("~/DCIM/..", root))
        assertThrows(IllegalArgumentException::class.java) { resolvePath("~/../../", root) }
    }

    @Test
    fun normalisesDotSegmentsInsideTheRoot() {
        assertEquals(
            "$root/Download/x.txt",
            resolvePath("~/DCIM/../Download/./x.txt", root),
        )
    }
}
