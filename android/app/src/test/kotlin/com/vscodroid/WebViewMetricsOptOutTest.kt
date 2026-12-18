package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WebViewMetricsOptOutTest {

    private val manifest = File("src/main/AndroidManifest.xml")

    @Test
    fun `the manifest opts the app out of WebView metrics`() {
        check(manifest.isFile) {
            "AndroidManifest.xml not found at ${manifest.absolutePath}; this test would " +
                "otherwise pass by looking at nothing"
        }
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val applications = document.getElementsByTagName("application")
        assertEquals(1, applications.length, "expected one <application> element in AndroidManifest.xml")
        val application = applications.item(0) as Element

        val metaNodes = application.getElementsByTagName("meta-data")
        val matches = (0 until metaNodes.length)
            .map { metaNodes.item(it) as Element }
            .filter { it.parentNode === application }
            .filter { it.getAttribute("android:name") == "android.webkit.WebView.MetricsOptOut" }

        assertEquals(
            1,
            matches.size,
            "expected exactly one <meta-data android:name=\"android.webkit.WebView.MetricsOptOut\"/> under <application>, found ${matches.size}",
        )
        assertEquals("true", matches.single().getAttribute("android:value"))
    }
}
