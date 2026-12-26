// Kotlin - model/ComposerPureTest.kt - missing pure cases from composer_test.dart
//
// composer_test.dart has 5 pure `test(` cases. location snippet and
// modelDisplayName are already covered in CoreWireTest
// (locationSnippetCarriesCoordinatesAndMapsLink, commandTitleAndModelInfoHelpers);
// the remaining 3 (withEffort, effortLabel, orderedEfforts) are ported here 1:1.
package com.mobileagent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPureTest {

    @Test
    fun withEffortStoresPerModelAndDefaultClearsOnlyThatOverride() {
        var settings = Settings(effortByModel = mapOf("first" to "high"))

        settings = settings.withEffort("second", "low")
        assertEquals("high", settings.effortFor("first"))
        assertEquals("low", settings.effortFor("second"))

        // Clearing one model leaves the other one alone.
        settings = settings.withEffort("first", null)
        assertNull(settings.effortFor("first"))
        assertEquals("low", settings.effortFor("second"))

        // An empty string is the same as Default.
        settings = settings.withEffort("second", "")
        assertNull(settings.effortFor("second"))
        assertTrue(settings.effortByModel.isEmpty())
    }

    @Test
    fun effortLabelsAreCapitalisedAndDefaultForNoOverride() {
        assertEquals("Default", effortLabel(null))
        assertEquals("Default", effortLabel(""))
        assertEquals("High", effortLabel("high"))
        assertEquals("Max", effortLabel("max"))
    }

    @Test
    fun effortLevelsAreOfferedStrongestFirstAndUnknownLabelsKept() {
        assertEquals(listOf("max", "high", "low"), orderedEfforts(listOf("low", "high", "max")))
        assertEquals(
            listOf("high", "medium", "low"),
            orderedEfforts(listOf("low", "medium", "high")),
        )
        assertEquals(listOf("low", "turbo"), orderedEfforts(listOf("turbo", "low")))
        assertTrue(orderedEfforts(emptyList()).isEmpty())
    }
}
