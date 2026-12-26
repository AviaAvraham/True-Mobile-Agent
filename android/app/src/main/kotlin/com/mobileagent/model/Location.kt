// Kotlin - model/Location.kt - coordinates as a composer snippet
package com.mobileagent.model

import java.util.Locale

/** The text the attach menu inserts for the device's current position. */
fun formatLocationSnippet(lat: Double, lon: Double): String {
    val la = String.format(Locale.US, "%.5f", lat)
    val lo = String.format(Locale.US, "%.5f", lon)
    return "Location: $la, $lo\nhttps://maps.google.com/?q=$la,$lo"
}
