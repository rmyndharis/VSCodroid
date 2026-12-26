package com.vscodroid.webview

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Explicit page replacements are marked, while automatic recovery preserves vetoes.
 *
 * `onJsBeforeUnload` answers the confirm only while [MainActivity.navigationIsOurs]
 * is true, and it is true only for a window after `markAppNavigation()`. The
 * behaviour of that split is covered by BeforeUnloadTest, which builds the client
 * directly; what nothing there can see is the wiring, because the mark lives in
 * the Activity and the reader lives in the chrome client.
 *
 * A dropped mark fails in the quiet direction, which is why it needs a test: the
 * navigation still happens, and the only symptom is a browser's "Changes you made
 * may not be saved" appearing over a folder the user just chose, on the fraction
 * of attempts where a backup is still pending. That is the noise this override was
 * written to remove, returning by the door nobody watches.
 *
 * Source-level, and derived rather than listed, because the list is what failed.
 * It named the navigations that existed when it was written and could not notice
 * one added later, which has now happened twice: `showErrorPage` was missing from
 * the first version, and `retryServerStart` replaced a live workbench unmarked
 * while this file was green. The scan below finds every page-replacing member of
 * the Activity instead. What is still out of reach is a member declared in a
 * shape the scan does not match, and the floor inside the case is what exposes a
 * scan that has stopped matching.
 *
 * The same scan carries a second rule that is not about marking, and the file is
 * not renamed for it deliberately: the scan is the shared asset, and the way this
 * has failed twice is a per-rule copy of it that stopped matching on its own. The
 * second rule is [workbenchLoaded], which every page of this app's own has to
 * clear before it loads over the workbench, and which `retryServerStart` also
 * missed, so both rules have now been broken by the same site for the same
 * reason: a page-replacing member added without the two lines its neighbours
 * carry.
 */
class AppNavigationMarkingTest {

    private companion object {
        /**
         * A WebView load. The receiver dot is what separates one from this file's
         * own method of a similar name, so `.loadVSCode(` is not one of these.
         */
        val NAVIGATION = Regex("""\.load(Url|Data)|(webView\?|wv)\.reload\(\)""")

        /**
         * A page this app renders itself, in both the forms MainActivity uses:
         * `loadData` for the loading page and `loadDataWithBaseURL` for the error
         * page. The workbench is never one of these; it is loaded by URL.
         */
        val OWN_PAGE = Regex("""\.loadData""")
    }

    private fun mainActivity(): String =
        SourceScan.withoutComments(SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES))

    private fun mainActivityFiles(): List<String> =
        SourceScan.MAIN_ACTIVITY_FILES.map { SourceScan.withoutComments(SourceScan.read(it)) }

    /**
     * Read out of each function's own body rather than off the whole file: a
     * count of `markAppNavigation()` across the file is satisfied by three calls
     * sitting together in one of them, which is the shape a careless merge
     * produces and the shape that leaves two navigations unmarked.
     *
     * The order is asserted as well as the presence, and it is not pedantry: the
     * veto is asked during the load, so a mark written afterwards changes nothing.
     *
     * `setupWebView` is skipped by [sitesLoading], which gives the reason both
     * rules share it: nothing is in front of the page it loads.
     */
    @Test
    fun `explicit page replacements mark themselves first`() {
        val sites = sitesLoading(mainActivityFiles(), NAVIGATION)
            .filterNot { (declaration, _) ->
                declaration.endsWith("fun handleResumeFromBackground(") ||
                    declaration.endsWith("fun MainActivity.reloadIfOpenPageAsks(")
            }

        // The control for the case itself. A scan that matches nothing passes
        // every assertion below it, which is the one way a derived list is weaker
        // than a written one. Three explicit replacement sites exist; a change that
        // legitimately removes one updates this number and says which. It was five
        // until loadVSCode stopped loading the closed-folder URL itself and went
        // through navigateToFolder, which rebuilds it with the live token.
        assertTrue(sites.size >= 3) {
            "found ${sites.size} page-replacing functions in MainActivity, so this scan has " +
                "stopped matching them and would pass by looking at nothing"
        }

        sites.forEach { (declaration, body) ->
            val marked = body.indexOf("markAppNavigation()")
            val navigates = NAVIGATION.find(body)!!.range.first
            assertTrue(marked >= 0) {
                "`$declaration` navigates the WebView without calling markAppNavigation first, " +
                    "so onJsBeforeUnload treats a navigation this app decided on as one the " +
                    "page started and leaves the browser's leave-page modal over it"
            }
            assertTrue(marked < navigates) {
                "`$declaration` marks the navigation after starting it, which is too late: " +
                    "the veto is asked during the load"
            }
        }
    }

    @Test
    fun `automatic background recovery leaves an unsaved-work veto unmarked`() {
        val body = SourceScan.body(mainActivity(), "private fun handleResumeFromBackground(")
        assertTrue(body.contains("webView?.reload()"))
        assertFalse(body.contains("markAppNavigation()"))
    }

    /**
     * The reload for a folder that arrived in the projects directory is automatic too, and never answers a
     * veto with a yes. It marks itself as a reload that waits, before it starts, so that a veto keeps the
     * page with no dialog (BeforeUnloadTest holds the client's side of that).
     */
    @Test
    fun `the reload for a folder that arrived waits out a veto instead of answering it`() {
        val body = SourceScan.body(mainActivity(), "private suspend fun MainActivity.reloadIfOpenPageAsks(")
        val waits = body.indexOf("projectsReload.mark(")
        val reload = body.indexOf("webView?.reload()")
        assertFalse(body.contains("markAppNavigation()")) {
            "the reload for a folder that arrived answers the editor's veto with a yes, which throws away work it cannot yet recover"
        }
        assertTrue(waits in 0 until reload) { "the reload is not marked as one that waits before it starts: $body" }
    }

    /**
     * Every member of the Activity whose body loads through [what], paired with
     * that body.
     *
     * `setupWebView` is skipped by name in both rules, and for one reason: it is
     * the only site with no workbench in front of it. It loads the placeholder
     * into a WebView holding no document at all, either the one `onCreate`
     * inflated or the replacement `recreateWebView` built after destroying the
     * crashed one, and `recreateWebView` has already cleared the flag by then.
     *
     * Any run of modifiers, not a spelled list of them. Written as
     * `(?:private |internal |override )?` this missed `private suspend fun`,
     * which MainActivity already declares: a suspend function that navigates
     * would have been invisible to the one check written to find it.
     */
    private fun hasBlockBody(slice: String): Boolean {
        var parenDepth = 0
        var seenParen = false
        for (ch in slice) {
            when (ch) {
                '(' -> {
                    parenDepth += 1
                    seenParen = true
                }
                ')' -> if (parenDepth > 0) parenDepth -= 1
                '{' -> if (seenParen && parenDepth == 0) return true
                '=' -> if (seenParen && parenDepth == 0) return false
            }
        }
        return false
    }

    private fun sitesLoading(sources: List<String>, what: Regex): List<Pair<String, String>> =
        sources.flatMap { source ->
            val matches = Regex("""(?m)^(?:    )?(?:\w+ )*fun (?:MainActivity\.)?\w+\(""")
                .findAll(source)
                .toList()
            matches.mapIndexedNotNull { idx, match ->
                val declaration = match.value.trim()
                if (declaration.endsWith("fun setupWebView(")) return@mapIndexedNotNull null
                val sliceEnd = matches.getOrNull(idx + 1)?.range?.first ?: source.length
                val slice = source.substring(match.range.first, sliceEnd)
                val body = if (hasBlockBody(slice)) SourceScan.body(slice, declaration) else slice
                if (what.containsMatchIn(body)) declaration to body else null
            }
        }

    /**
     * That a page of this app's own says so before it lands on top of the
     * workbench.
     *
     * `workbenchLoaded` gates one thing, `receiveCallbackIntent`: false is "no
     * workbench left to receive this", which raises the notice naming the
     * restart, and true sends the callback on to be written into the loaded
     * document's `localStorage`. Over one of these pages that write reaches a
     * `data:` document with no listener, inside a try/catch that only console
     * .errors, so the sign-in hangs and nothing anywhere says why.
     *
     * Derived off the same scan as the rule above rather than listed, because a
     * list is exactly what let `retryServerStart` be added without either line.
     * `loadData` in both its forms is what identifies these pages: the workbench
     * is loaded by URL, and everything this app renders itself is loaded from
     * bytes it built.
     */
    @Test
    fun `every page of this app's own clears the workbench flag before it loads`() {
        val sites = sitesLoading(mainActivityFiles(), OWN_PAGE)

        // The control, on the same grounds the other rule's floor stands on: a
        // scan matching nothing passes every assertion under it. Two is what
        // MainActivity holds today, showErrorPage and retryServerStart.
        assertTrue(sites.size >= 2) {
            "found ${sites.size} functions rendering a page of this app's own, so this scan " +
                "has stopped matching them and would pass by looking at nothing"
        }

        sites.forEach { (declaration, body) ->
            val cleared = body.indexOf("workbenchLoaded = false")
            val loads = OWN_PAGE.find(body)!!.range.first
            assertTrue(cleared >= 0) {
                "`$declaration` puts a page of this app's own over the workbench and leaves " +
                    "workbenchLoaded true, so an auth callback arriving afterwards is relayed " +
                    "into a document that cannot consume it and the sign-in hangs with nothing " +
                    "said"
            }
            assertTrue(cleared < loads) {
                "`$declaration` clears workbenchLoaded after starting the load, and a callback " +
                    "arriving in between is relayed into the page being replaced"
            }
        }
    }

    /** The reader is wired to the client, or the mark above answers nobody. */
    @Test
    fun `the chrome client is given the reader`() {
        val source = mainActivity()

        assertTrue(
            SourceScan.body(source, "private fun initBridge(")
                .contains("navigationIsOurs = ::navigationIsOurs"),
            "initBridge no longer constructs the chrome client with navigationIsOurs, so nothing " +
                "can tell an app navigation from a page one and the split collapses to " +
                "whichever answer the constructor now defaults to",
        )
        assertTrue(
            SourceScan.body(source, "private fun initBridge(").contains("reloadWaits = ::reloadWaits"),
            "initBridge constructs the chrome client without reloadWaits, so a veto of the reload for a folder " +
                "that arrived raises the platform's dialog on every try",
        )
        assertTrue(
            SourceScan.body(source, "private fun initBridge(").contains("onBeforeUnloadPrompt = ::onBeforeUnloadPrompt"),
            "initBridge constructs the chrome client without onBeforeUnloadPrompt, so a declined " +
                "replacement leaves workbenchLoaded cleared",
        )
    }

    @Test
    fun `server crash recovery over a live workbench preserves beforeunload vetoes`() {
        val source = mainActivity()
        val callbacks = SourceScan.body(source, "private fun setupServiceCallbacks(")
        val ready = callbacks.substring(callbacks.indexOf("onServerReady"), callbacks.indexOf("onServerError"))

        val prevPort = ready.indexOf("val previousPort = serverPort")
        val setPort = ready.indexOf("serverPort = port")
        assertTrue(prevPort in 0 until setPort) {
            "onServerReady must capture previousPort before overwriting serverPort so live workbenches " +
                "remain detectable across port changes"
        }
        assertTrue(
            ready.contains("!sameServer && isLiveWorkbench(previousPort)") &&
                ready.contains("recoverLiveWorkbench(port, previousPort)"),
        ) {
            "onServerReady must route crash recovery over a live workbench through recoverLiveWorkbench"
        }

        val recover = SourceScan.body(source, "internal fun recoverLiveWorkbench(")
        assertTrue(
            recover.contains("awaitEditBackups()") &&
                recover.contains("attemptRecoveryLoad(allowWait = true)") &&
                recover.contains("attemptRecoveryLoad(allowWait = false)") &&
                recover.contains("recoveryUnmarkedLoadPending = true") &&
                !recover.contains("markAppNavigation()"),
        ) {
            "recoverLiveWorkbench must wait for the last edit's backup with reloadWaits and fall back to an " +
                "unmarked, unwaited reload without calling markAppNavigation()"
        }

        val navigate = SourceScan.body(source, "internal fun navigateToFolder(")
        assertTrue(navigate.contains("if (!suppressNavigationMark)")) {
            "navigateToFolder must honor suppressNavigationMark so crash recovery leaves beforeunload unmarked"
        }

        val init = SourceScan.body(source, "private fun initBridge(")
        assertTrue(init.contains("_recoveryReloadWaits?.clear()")) {
            "onNavigationStarted must clear _recoveryReloadWaits when a navigation commits"
        }
    }

    @Test
    fun `live workbench replacements in showErrorPage and retryServerStart wait and restore on cancel`() {
        val source = mainActivity()
        for (declaration in listOf("private fun showErrorPage(", "internal fun retryServerStart(")) {
            val body = SourceScan.body(source, declaration)
            assertTrue(
                body.contains("replaceLiveWorkbench(") &&
                    body.contains("if (!liveWorkbench)") &&
                    body.contains("pendingLiveReplacementRestore ="),
            ) {
                "$declaration must route live workbench replacements through replaceLiveWorkbench, skip " +
                    "markAppNavigation() for live workbenches, and register state restoration if cancelled"
            }
        }
        val gaveUp = SourceScan.body(source, "private fun showServerGaveUpWithLog(")
        assertTrue(
            gaveUp.contains("val wasWorkbenchLoaded = workbenchLoaded") &&
                gaveUp.contains("pendingGaveUpWorkbenchLoaded = wasWorkbenchLoaded"),
        ) {
            "showServerGaveUpWithLog must preserve whether a live workbench was loaded before clearing workbenchLoaded"
        }
    }
}
