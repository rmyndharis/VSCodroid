package com.vscodroid.webview

import com.vscodroid.BuildConfig
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * That the one frame document the client lets through is the one the packaged workbench loads.
 *
 * `VSCodroidWebViewClient.isStaticPath` is the only exception to the refusal of a frame's document on
 * the editor's origin, and it is right only while the workbench starts its extension host in a
 * same-origin iframe from the server's static route, `/<quality>-<commit>/static/out/vs/workbench/...`.
 * That layout is upstream's, so a VS Code bump can change it, and the client would then refuse the frame:
 * no extension would start, and only a device would say so. Each case reads the piece of the packaged
 * tree one step of that address is built from, so the bump that moves any of them fails here and not
 * on a phone.
 *
 * The tree is fetched, not tracked, so every case skips where it is absent, as
 * `ServerListeningLineWireTest` does; the unit jobs of CI supply it and reject a skip.
 */
class ExtensionHostFrameWireTest {

    private val root = File("src/main/assets/vscode-reh")
    private val server = File(root, "out/server-main.js")
    private val workbench = File(root, "out/vs/code/browser/workbench/workbench.js")
    private val page = File(root, "out/vs/code/browser/workbench/workbench.html")
    private val product = File(root, "product.json")

    private fun needTree() = assumeTrue(listOf(server, workbench, page, product).all { it.isFile }) {
        "the server tree has not been fetched here, so the extension host's address cannot be " +
            "checked against it; run scripts/fetch-vscode-oss.sh and rerun this case"
    }

    @Test
    fun `the server roots the workbench's files at the quality and commit of the product, then static`() {
        needTree()
        val text = server.readText()

        assertTrue(text.contains("quality??\"oss\"") && text.contains("commit??\"dev\"")) {
            "the server no longer names the product path <quality>-<commit>, which isStaticPath takes as " +
                "the first segment of the static route"
        }
        val base = Regex("""WORKBENCH_WEB_BASE_URL:([\w$]+)""").find(text)?.groupValues?.get(1)
        assertNotNull(base) { "the page's base URL is no longer filled in by the server" }
        val join = Regex("""[,;{ ]""" + Regex.escape(base!!) + """=[\w$]+\.join\([\w$]+,this\._productPath,([\w$]+)\)""")
            .find(text)
        assertNotNull(join) {
            "the base URL is no longer the product path joined with a route, so the workbench's files are " +
                "no longer under /<quality>-<commit>/<route>/"
        }
        assertTrue(Regex("""[,;{ ]""" + Regex.escape(join!!.groupValues[1]) + "=\"/static\"").containsMatchIn(text)) {
            "the route the base URL ends in is no longer /static, which is the second segment isStaticPath asks for"
        }
    }

    @Test
    fun `the page roots its files under that base, in out`() {
        needTree()
        assertTrue(page.readText().contains("globalThis._VSCODE_FILE_ROOT = baseUrl + '/out/'")) {
            "workbench.html no longer roots the workbench's files at <base>/out/, so the extension host " +
                "iframe is no longer at <base>/out/vs/workbench/services/extensions/worker/"
        }
    }

    @Test
    fun `the extension host runs in a same-origin iframe made from that root`() {
        needTree()
        val text = workbench.readText()

        assertTrue(text.contains("The web worker extension host is started in a same-origin iframe!")) {
            "the workbench no longer falls back to a same-origin extension host iframe"
        }
        assertTrue(
            Regex("""esmModuleLocation:[\w$]+\.asBrowserUri\([\w$]+\),esmModuleLocationBundler:new URL\("\.\./worker/webWorkerExtensionHostIframe\.html"""")
                .containsMatchIn(text),
        ) { "the extension host iframe's address is no longer made by asBrowserUri from the file root" }
        assertTrue(text.contains("\"vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html\"")) {
            "the extension host iframe is no longer webWorkerExtensionHostIframe.html under vs/workbench/..."
        }
        assertFalse(JSONObject(product.readText()).has("webEndpointUrlTemplate")) {
            "the product now carries a webEndpointUrlTemplate, so the extension host iframe is no longer " +
                "same-origin and the exception in isStaticPath may no longer be needed"
        }
    }

    @Test
    fun `the address the packaged product gives the extension host iframe is one the client lets through`() {
        needTree()
        val identity = JSONObject(product.readText())
        val path = "/${identity.optString("quality", "oss")}-${identity.optString("commit", "dev")}" +
            "/static/out/vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html"

        assertTrue(VSCodroidWebViewClient.isStaticPath(path)) {
            "isStaticPath refuses $path, which is where the packaged workbench loads its extension host iframe"
        }
        assertTrue(path.startsWith("/${BuildConfig.SERVER_PATH_PREFIX}/static/")) {
            "the build names ${BuildConfig.SERVER_PATH_PREFIX} as the server's own path, and the server serves $path"
        }
        assertTrue("quality: '${identity.getString("quality")}'," in File("src/main/assets/server.js").readText()) {
            "server.js gives the product another quality than the packaged one, so its path is not what the build named"
        }
    }
}
