package com.vscodroid.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.vscodroid.MainActivity
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.Logger
import com.vscodroid.withLiveToken
import io.mockk.ConstantMatcher
import io.mockk.EqMatcher
import io.mockk.FunctionMatcher
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStream
import java.nio.file.Files

/**
 * What the editor's own client does with the request that opens a folder: an untrusted one gets a
 * bare page and one question, a trusted one goes through, and what an answer does.
 *
 * The real client, the real gate and the real record, over a temporary tree, with the screen replaced
 * by a [Host] that writes down what it was asked to do. The WebView is a mock, and the response a
 * constructor mock the way `CrossPortLoopbackIsolationTest` has it, because no response can be built
 * under the stub platform: what is read back is which document was served, and its headers.
 */
class WorkspaceGateTest {

    @TempDir
    lateinit var temp: File

    private lateinit var base: File
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var untitled: File
    private lateinit var prefs: InMemoryPreferences
    private lateinit var trust: WorkspaceTrust
    private lateinit var host: RecordingHost
    private lateinit var gate: WorkspaceGate
    private val view = mockk<WebView>(relaxed = true)
    private val pages = mutableListOf<String?>()

    private class RecordingHost : WorkspaceGate.Host {
        var raised = 0
        val loaded = mutableListOf<String>()
        var emptied = 0
        override fun raise() { raised++ }
        override fun load(url: String) { loaded += url }
        override fun openEmptyWindow() { emptied++ }
    }

    /** What the constructor mock saw of the one document it was asked to build as the bare page. */
    private var bareHeaders: Map<String, String>? = null
    private var bareBody: String? = null

    @BeforeEach
    fun setUp() {
        mockEditorGateway().bind(PORT)
        mockkObjectLogger()
        base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        untitled = File(base, "files/untitled-workspaces").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })
        host = RecordingHost()
        gate = WorkspaceGate(trust, { File(it).name }, host)
        pages.clear()
        bareHeaders = null
        bareBody = null
        stubResponses()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun mockkObjectLogger() {
        io.mockk.mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
    }

    private fun anything() = ConstantMatcher<Any>(true)

    /** The bare page is the one 200 `text/html` document with `default-src 'none'` this client builds. */
    private fun stubResponses() {
        mockkConstructor(WebResourceResponse::class)
        every { anyConstructed<WebResourceResponse>().reasonPhrase } returns "OTHER"
        val bodyMatcher = FunctionMatcher<InputStream>(
            { stream ->
                stream.mark(1 shl 16)
                bareBody = String(stream.readBytes(), Charsets.UTF_8)
                stream.reset()
                true
            },
            InputStream::class,
        )
        val headerMatcher = FunctionMatcher<Map<String, String>>(
            { headers -> bareHeaders = headers; true },
            Map::class as kotlin.reflect.KClass<Map<String, String>>,
        )
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("text/html"), anything(), EqMatcher(200), EqMatcher("OK"), headerMatcher, bodyMatcher,
            ).reasonPhrase
        } returns "BARE_PAGE"
    }

    private fun client(withGate: Boolean = true) = VSCodroidWebViewClient(
        allowedPort = { PORT },
        resourceRules = noResourceRules(),
        openFolder = { null },
        connectionToken = { null },
        onCrash = {},
        onPageLoaded = { pages += it },
        onRetryServer = {},
        workspaceGate = if (withGate) gate else null,
    )

    private fun request(
        query: String?,
        path: String? = "/",
        mainFrame: Boolean = true,
        method: String? = "GET",
        host: String = "127.0.0.1",
        port: Int = PORT,
    ): Pair<WebResourceRequest, String> {
        val address = "http://$host:$port${path ?: ""}${query?.let { "?$it" } ?: ""}"
        val uri = mockk<Uri>(relaxed = true)
        every { uri.scheme } returns "http"
        every { uri.host } returns host
        every { uri.port } returns port
        every { uri.path } returns path
        every { uri.encodedQuery } returns query
        every { uri.toString() } returns address
        val request = mockk<WebResourceRequest>(relaxed = true)
        every { request.url } returns uri
        every { request.method } returns method
        every { request.isForMainFrame } returns mainFrame
        every { request.requestHeaders } returns emptyMap()
        return request to address
    }

    private fun folderQuery(folder: File, extra: String = "") = "folder=${folder.path}$extra"

    private fun dir(parent: File, name: String) = File(parent, name).also { check(it.mkdirs()) }

    private fun link(at: File, to: File) {
        org.junit.jupiter.api.Assumptions.assumeTrue(runCatching { Files.createSymbolicLink(at.toPath(), to.toPath()) }.isSuccess) {
            "this filesystem makes no symbolic links"
        }
    }

    /** Whether the gate answered the request for [folder] with the bare page, which is to say it asks. */
    private fun asks(folder: File, c: VSCodroidWebViewClient = client()) =
        serve(folderQuery(folder, "&tkn=T"), c)?.reasonPhrase == "BARE_PAGE"

    private fun serve(query: String?, c: VSCodroidWebViewClient = client(), vararg more: Any) =
        c.shouldInterceptRequest(view, request(query).first)

    private fun assertBarePage(response: WebResourceResponse?, label: String) {
        assertNotNull(response, "$label: nothing was answered, so the workbench would have been served")
        assertEquals("BARE_PAGE", response!!.reasonPhrase, "$label: the answer is not the bare page")
    }

    // ---- which requests are held -----------------------------------------------------------------

    @Test
    fun `a folder that is not trusted gets the bare page and one question`() {
        val site = dir(projects, "site")
        val (request, address) = request(folderQuery(site, "&tkn=SECRET"))

        assertBarePage(client().shouldInterceptRequest(view, request), "untrusted folder")

        assertEquals(1, host.raised)
        val question = gate.question()!!
        assertEquals("site", question.name)
        assertEquals(site.path, question.path)
        assertEquals(address, question.url, "the load after a yes is the address that was asked for")
        assertTrue(gate.isHeldDocument(address))
    }

    @Test
    fun `the bare page carries no script, no name and no token, and is not kept`() {
        val site = dir(projects, "secret-client-name")
        serve(folderQuery(site, "&tkn=SECRET"))

        val body = bareBody!!
        assertFalse(body.contains("<script", ignoreCase = true), "a page of the workbench's origin with a script in it")
        assertFalse(body.contains("secret-client-name"), "the folder's name is the dialog's, never a page's")
        assertFalse(body.contains("SECRET"), "the connection token was written into the bare page")
        val headers = bareHeaders!!
        assertEquals("no-store", headers["Cache-Control"])
        assertTrue(headers["Content-Security-Policy"]!!.startsWith("default-src 'none'"))
        assertEquals("nosniff", headers["X-Content-Type-Options"])
    }

    @Test
    fun `a trusted folder goes through to the server`() {
        val site = dir(projects, "site")
        trust.trust(site.path)
        assertNull(serve(folderQuery(site, "&tkn=T")))
        assertEquals(0, host.raised)
        assertNull(gate.question())
    }

    @Test
    fun `the empty window, a bare address and an empty projects directory are never asked about`() {
        assertNull(serve("ew=true&tkn=T"))
        assertNull(serve(null))
        assertNull(serve("payload=%5B%5D"))
        assertNull(serve(folderQuery(projects)))
        assertEquals(0, host.raised)
    }

    // ---- what opens with the projects directory ---------------------------------------------------

    @Test
    fun `opening the projects directory asks about the folders in it that nobody trusted, and a yes trusts each`() {
        val evil = dir(projects, "evil")
        val second = dir(projects, "second")
        dir(projects, "trusted").also { trust.trust(it.path) }
        dir(projects, ".vscode")
        File(projects, "notes.txt").writeText("x")
        val elsewhere = dir(base, "elsewhere")
        link(File(projects, "outlink"), elsewhere)

        assertBarePage(serve(folderQuery(projects, "&tkn=T")), "the projects directory holding folders nobody trusted")
        val question = gate.question()!!
        assertFalse(question.workspace)
        assertEquals(trust.keyOf(projects.path), question.key)
        assertEquals(listOf("evil", "outlink", "second"), question.members, "the question names each folder it would trust")
        assertEquals(listOf(evil, elsewhere, second).map { trust.keyOf(it.path) }, question.untrusted)
        assertFalse(gate.answeredMeanwhile(question))

        gate.answer(question, true)

        assertTrue(listOf(evil, elsewhere, second).all { trust.isTrusted(it.path) }, "a yes did not trust what it named")
        assertEquals(1, host.loaded.size)
        assertNull(serve(folderQuery(projects, "&tkn=T")), "the projects directory was asked about again after a yes")
    }

    @Test
    fun `no to the projects directory opens the empty window and trusts nothing in it`() {
        val evil = dir(projects, "evil")
        serve(folderQuery(projects))
        gate.answer(gate.question()!!, false)

        assertEquals(1, host.emptied)
        assertFalse(trust.isTrusted(evil.path))
        assertEquals(emptyList<String>(), prefs.writes, "a refusal wrote to the record")
        assertBarePage(serve(folderQuery(projects)), "the projects directory, opened again")
    }

    @Test
    fun `a workspace that opens the projects directory asks about the folders in it`() {
        val evil = dir(projects, "evil")
        val file = untitledWorkspace("Untitled-1", projects)

        assertBarePage(serve("workspace=${file.path}&tkn=T"), "a workspace opening the projects directory")
        val question = gate.question()!!
        assertTrue(question.workspace)
        assertEquals(listOf("evil"), question.members)
        assertEquals(listOf(trust.keyOf(evil.path)), question.untrusted)
    }

    @Test
    fun `a folder holding the link to the projects directory asks about the folders in it, named under the link`() {
        val home = dir(base, "files/home").also { trust.trust(it.path) }
        link(File(home, "projects"), projects)
        dir(projects, "evil")

        assertBarePage(serve(folderQuery(home)), "the home directory, which reaches the projects directory's folders")
        assertEquals(listOf("projects/evil"), gate.question()!!.members)
    }

    @Test
    fun `the gate asks about a folder exactly when the bridge answers that it may not join in place`() {
        val home = dir(base, "files/home")
        link(File(home, "projects"), projects)
        val site = dir(projects, "site")
        val trusted = dir(projects, "trusted").also { trust.trust(it.path) }
        val cases = listOf(projects, home, site, trusted, File(trusted, "inside").also { it.mkdirs() })
        fun agree(stage: String) = cases.forEach { folder ->
            assertEquals(!trust.opensWithoutQuestion(folder.path), asks(folder), "$stage: ${folder.path}")
        }

        agree("nothing trusted in the projects directory but one folder")
        trust.trust(site.path)
        trust.trust(home.path)
        agree("every folder trusted")
    }

    @Test
    fun `a page that is open would be asked about once a folder nobody trusted arrives in what it opens`() {
        val home = dir(base, "files/home").also { trust.trust(it.path) }
        link(File(home, "projects"), projects)
        val trusted = dir(projects, "trusted").also { trust.trust(it.path) }
        val workspace = untitledWorkspace("Untitled-2", projects)
        val queries = listOf(folderQuery(projects), folderQuery(home), "workspace=${workspace.path}", folderQuery(trusted))
        fun asked() = queries.map { gate.asksAbout("http://127.0.0.1:$PORT/?$it", WorkspaceGate.targetOf(it)!!) }

        assertEquals(listOf(false, false, false, false), asked(), "nothing has arrived yet")
        File(projects, "notes.txt").writeText("x")
        dir(projects, ".vscode")
        assertEquals(listOf(false, false, false, false), asked(), "a file, or the directory's own settings, is not a folder that opens with it")

        val clone = dir(projects, "clone")
        assertEquals(
            listOf(true, true, true, false), asked(),
            "a clone opens with the projects directory, the home directory and a workspace listing it, never with a trusted folder beside it",
        )
        trust.trust(clone.path)
        link(File(projects, "outlink"), dir(base, "elsewhere"))
        assertEquals(listOf(true, true, true, false), asked(), "a link put there counts as the folder it leads to")

        assertNull(gate.question(), "asking whether a page would be asked about held a question")
        assertEquals(0, host.raised)
    }

    @Test
    fun `a question names at most its share of folders, a yes trusts those, and the load asks about the rest`() {
        val all = (1..MAX_QUESTION_FOLDERS + 5).map { dir(projects, "repo-%02d".format(it)) }

        serve(folderQuery(projects, "&tkn=T"))
        val first = gate.question()!!
        assertEquals(all.take(MAX_QUESTION_FOLDERS).map { it.name }, first.members)
        assertEquals(first.members.size, first.untrusted.size, "a yes would trust a folder its dialog never named")

        gate.answer(first, true)

        assertTrue(all.take(MAX_QUESTION_FOLDERS).all { trust.isTrusted(it.path) })
        assertTrue(all.drop(MAX_QUESTION_FOLDERS).none { trust.isTrusted(it.path) }, "a yes trusted a folder its dialog never named")
        assertBarePage(serve(folderQuery(projects, "&tkn=T")), "the load after the yes, with folders still unnamed")
        assertEquals(all.drop(MAX_QUESTION_FOLDERS).map { it.name }, gate.question()!!.members)
    }

    @Test
    fun `the folder list is cut name by name and never as a whole`() {
        val names = (1..12).map { "repository-number-$it" }
        val listed = questionFolderList(names)
        assertTrue(listed.length > MAX_QUESTION_NAME)
        assertEquals(names.joinToString(", "), listed, "a yes trusts every folder in the list, so every one is shown")
        assertEquals("x".repeat(MAX_QUESTION_NAME) + "…, b", questionFolderList(listOf("x".repeat(MAX_QUESTION_NAME + 9), "b")))
    }

    @Test
    fun `the last of folder and ew is the one the workbench reads`() {
        val site = dir(projects, "site")
        assertBarePage(serve("ew=true&" + folderQuery(site)), "a folder after the empty window")
        assertNull(serve(folderQuery(site) + "&ew=true"), "the empty window after a folder is the empty window")
    }

    @Test
    fun `a workspace file is judged by its own path`() {
        val site = dir(projects, "site")
        val file = File(site, "all.code-workspace").also { it.writeText("{}") }
        assertBarePage(serve("workspace=${file.path}"), "a workspace file in a folder not trusted")
        trust.trust(site.path)
        assertNull(serve("workspace=${file.path}"), "and under the folder that is trusted")
    }

    @Test
    fun `a workspace asks about the folders it opens that nobody trusted, and a yes trusts each of them`() {
        val site = dir(projects, "site")
        val outside = dir(projects, "ws-a")
        dir(site, "inside")
        trust.trust(site.path)
        val file = File(site, "all.code-workspace")
        file.writeText("""{ "folders": [ { "path": "../ws-a" }, { "path": "inside" }, ], // comment
            }""")

        assertBarePage(serve("workspace=${file.path}&tkn=T"), "a trusted workspace file that opens a folder nobody trusted")
        val question = gate.question()!!
        assertTrue(question.workspace && question.readable)
        assertEquals(listOf("ws-a"), question.members, "the question names the member nobody trusted, and only it")
        assertEquals(listOf(trust.keyOf(outside.path)), question.untrusted)
        assertFalse(gate.answeredMeanwhile(question))

        gate.answer(question, true)

        assertTrue(trust.isTrusted(outside.path), "a yes did not trust the member it named")
        assertEquals(1, host.loaded.size)
        assertNull(serve("workspace=${file.path}&tkn=T"), "the workspace was asked about again after a yes")
    }

    @Test
    fun `a yes trusts what its dialog named, and a folder the file gained meanwhile is asked about at the load`() {
        val site = dir(projects, "site")
        val a = dir(projects, "ws-a")
        val b = dir(projects, "ws-b")
        trust.trust(site.path)
        val file = File(site, "all.code-workspace").also { it.writeText("""{"folders": [{"path": "../ws-a"}]}""") }

        assertBarePage(serve("workspace=${file.path}&tkn=T"), "a workspace that opens a folder nobody trusted")
        val shown = gate.question()!!
        // The file gains a folder while the dialog is up, and the same address is asked for again.
        file.writeText("""{"folders": [{"path": "../ws-a"}, {"path": "../ws-b"}]}""")
        assertBarePage(serve("workspace=${file.path}&tkn=T2"), "the same workspace, asked for again")
        assertEquals(listOf("ws-a", "ws-b"), gate.question()!!.members)

        gate.answer(shown, true)

        assertTrue(trust.isTrusted(a.path), "the folder the dialog named was not trusted")
        assertFalse(trust.isTrusted(b.path), "a yes trusted a folder its dialog never named")
        assertTrue(host.loaded.single().endsWith("tkn=T2"), "the newest address was not the one loaded: ${host.loaded}")
        assertBarePage(serve("workspace=${file.path}&tkn=T2"), "the load of the workspace with a folder nobody named")
        assertEquals(listOf("ws-b"), gate.question()!!.members)
    }

    @Test
    fun `a workspace whose file and folders are all trusted goes through`() {
        val site = dir(projects, "site")
        dir(site, "a")
        dir(site, "b")
        trust.trust(site.path)
        val file = File(site, "two.code-workspace").also { it.writeText("""{"folders": [{"path": "a"}, {"path": "b"}]}""") }
        assertNull(serve("workspace=${file.path}"))
        assertEquals(0, host.raised)
    }

    @Test
    fun `a workspace file that cannot be read is held, and a yes to it opens nothing`() {
        val site = dir(projects, "site")
        trust.trust(site.path)
        val file = File(site, "broken.code-workspace").also { it.writeText("{ \"folders\": [ ") }

        assertBarePage(serve("workspace=${file.path}&tkn=T"), "a workspace whose folders cannot be read")
        val question = gate.question()!!
        assertFalse(question.readable)
        assertFalse(gate.answeredMeanwhile(question), "a file that cannot be read was taken as answered")

        gate.answer(question, true)

        assertEquals(0, host.loaded.size, "a workspace nobody could check was loaded")
        assertEquals(1, host.emptied)
    }

    /** A workspace file where the workbench keeps its untitled ones, listing [folders] the way it writes them. */
    private fun untitledWorkspace(name: String, vararg folders: File) =
        File(untitled, "$name.code-workspace").also { file ->
            file.writeText(folders.joinToString(",", "{\"folders\": [", "]}") { "{\"path\": \"${it.path}\"}" })
        }

    @Test
    fun `an untitled workspace whose folders are trusted goes through`() {
        val a = dir(projects, "ws-a")
        val b = dir(projects, "ws-b")
        trust.trust(a.path)
        trust.trust(b.path)
        assertNull(serve("workspace=${untitledWorkspace("Untitled-1", a, b).path}&tkn=T"), "the workbench's own file was asked about")
        assertEquals(0, host.raised)
    }

    @Test
    fun `an untitled workspace asks only about the folders it opens, and a yes trusts only them`() {
        val a = dir(projects, "ws-a")
        val b = dir(projects, "ws-b")
        trust.trust(a.path)
        val file = untitledWorkspace("Untitled-1", a, b)

        assertBarePage(serve("workspace=${file.path}&tkn=T"), "an untitled workspace that opens a folder nobody trusted")
        val question = gate.question()!!
        assertTrue(question.workspace && question.readable)
        assertEquals(listOf("ws-b"), question.members)
        assertEquals(listOf(trust.keyOf(b.path)), question.untrusted, "a yes would record the workbench's own file")

        gate.answer(question, true)

        assertEquals(listOf(trust.keyOf(a.path), trust.keyOf(b.path)).sorted(), trust.trustedKeys())
        assertEquals(1, host.loaded.size)
    }

    @Test
    fun `an untitled workspace that opens no folder goes through`() {
        // What removing the one folder of a window leaves: the workbench enters a workspace with none.
        assertNull(serve("workspace=${untitledWorkspace("Untitled-1").path}&tkn=T"))
        assertEquals(0, host.raised)
    }

    @Test
    fun `only a file directly in the untitled workspaces directory is the workbench's own`() {
        val a = dir(projects, "ws-a")
        trust.trust(a.path)
        val nested = File(dir(untitled, "nested"), "Untitled-2.code-workspace").also {
            it.writeText("{\"folders\": [{\"path\": \"${a.path}\"}]}")
        }
        assertBarePage(serve("workspace=${nested.path}&tkn=T"), "a workspace file below the directory")
        assertBarePage(serve("workspace=${dir(untitled, "Untitled-3.code-workspace").path}&tkn=T"), "a directory with the suffix")
        assertBarePage(serve("workspace=${File(untitled, "Untitled-4.code-workspace").path}&tkn=T"), "a file that is not there")
    }

    @Test
    fun `a question is answered meanwhile by the keys it carries`() {
        val site = dir(projects, "site")
        serve(folderQuery(site, "&tkn=T"))
        val question = gate.question()!!
        assertFalse(gate.answeredMeanwhile(question))
        trust.trust(site.path)
        assertTrue(gate.answeredMeanwhile(question))
    }

    @Test
    fun `the name of a parameter is read the way the workbench reads it`() {
        val site = dir(projects, "site")
        assertBarePage(serve("fol%64er=${site.path}"), "a name spelled in an escape")
        assertBarePage(serve("folder=" + site.path.replace("/", "%2F")), "a value spelled in escapes")
    }

    @Test
    fun `a folder that is not a path is asked about and remembered as written`() {
        assertBarePage(serve("folder=vscode-remote%3A%2F%2F127.0.0.1%3A41234%2Fdata%2Fx"), "a remote address")
        assertBarePage(serve("folder=relative"), "a relative name")
        assertBarePage(serve("folder="), "no value")
    }

    @Test
    fun `only the main frame request for the workbench path with GET is held`() {
        val site = dir(projects, "site")
        val c = client()
        val query = folderQuery(site)
        assertNull(c.shouldInterceptRequest(view, request(query, mainFrame = false).first), "a subframe")
        assertNull(c.shouldInterceptRequest(view, request(query, method = "POST").first), "a POST")
        assertNull(c.shouldInterceptRequest(view, request(query, method = null).first), "no method")
        assertNull(
            c.shouldInterceptRequest(view, request(query, path = "/vscode-remote-resource").first),
            "a route of the server that is not the workbench: not a load of the editor, and the page does not take one",
        )
        assertEquals(0, host.raised)
        assertBarePage(
            c.shouldInterceptRequest(view, request(query, method = "get").first),
            "the method is read without case",
        )
    }

    @Test
    fun `another host or port is not the editor and is left to the other rules`() {
        val site = dir(projects, "site")
        val c = client()
        assertNull(c.shouldInterceptRequest(view, request(folderQuery(site), host = "localhost").first))
        // Another port of this phone's loopback is refused by the rule for that, with a page of its own.
        val refused = c.shouldInterceptRequest(view, request(folderQuery(site), port = PORT + 1).first)
        assertFalse(refused != null && refused.reasonPhrase == "BARE_PAGE", "the gate answered for another listener")
        assertEquals(0, host.raised)
        assertNull(gate.question())
    }

    @Test
    fun `a request for a folder with no gate to ask throws rather than serving it`() {
        val site = dir(projects, "site")
        assertThrows(IllegalStateException::class.java) {
            serve(folderQuery(site), client(withGate = false))
        }
        assertNull(serve("ew=true", client(withGate = false)), "what names no folder needs no gate")
    }

    // ---- the one question -------------------------------------------------------------------------

    @Test
    fun `a request seen again keeps one question and carries the newest address`() {
        val site = dir(projects, "site")
        val c = client()
        c.shouldInterceptRequest(view, request(folderQuery(site, "&tkn=OLD")).first)
        val (second, newest) = request(folderQuery(site, "&tkn=NEW"))
        c.shouldInterceptRequest(view, second)

        val question = gate.question()!!
        assertEquals(newest, question.url, "a restart of the server replaced the token while the question was up")
        assertTrue(gate.isHeldDocument(newest))
        // Both asked the screen, which shows one dialog for the key: see questionAction.
        assertEquals(question.key, trust.keyOf(site.path))
    }

    @Test
    fun `a request for another folder replaces the question and the stale answer is ignored`() {
        val x = dir(projects, "x")
        val y = dir(projects, "y")
        serve(folderQuery(x))
        val askedX = gate.question()!!
        serve(folderQuery(y))
        val askedY = gate.question()!!

        gate.answer(askedX, true)
        assertEquals(emptyList<String>(), host.loaded, "the dialog of the first folder answered for the second")
        assertFalse(trust.isTrusted(x.path))
        assertEquals(askedY.key, gate.question()!!.key)

        gate.answer(askedY, false)
        assertEquals(1, host.emptied)
    }

    // ---- the answers ------------------------------------------------------------------------------

    @Test
    fun `yes records the trust and loads the held address once`() {
        val site = dir(projects, "site")
        val c = client()
        val (request, address) = request(folderQuery(site, "&tkn=SECRET"))
        c.shouldInterceptRequest(view, request)
        val asked = gate.question()!!

        gate.answer(asked, true)

        assertEquals(listOf(address), host.loaded)
        assertTrue(trust.isTrusted(site.path))
        assertNull(gate.question())
        assertFalse(gate.isHeldDocument(address), "the load that follows is the workbench")

        gate.answer(asked, true)
        assertEquals(1, host.loaded.size, "a second tap on a dialog that is gone loaded the folder again")
        assertNull(c.shouldInterceptRequest(view, request(folderQuery(site)).first), "and now it goes through")
    }

    @Test
    fun `no opens the empty window and records nothing`() {
        val site = dir(projects, "site")
        serve(folderQuery(site))
        val asked = gate.question()!!

        gate.answer(asked, false)

        assertEquals(1, host.emptied)
        assertEquals(emptyList<String>(), host.loaded)
        assertFalse(trust.isTrusted(site.path), "a refusal is not remembered: the folder is asked about again")
        assertNull(gate.question())
        assertEquals(emptyList<String>(), prefs.writes, "nothing was written to the record by a refusal")

        gate.answer(asked, false)
        assertEquals(1, host.emptied)
        assertBarePage(serve(folderQuery(site)), "the same folder, asked for again")
    }

    @Test
    fun `an answer for a folder nothing is waiting on does nothing`() {
        gate.answer(question("not-a-key"), true)
        gate.answer(question("not-a-key"), false)
        assertEquals(0, host.loaded.size + host.emptied)
    }

    @Test
    fun `a request that goes through ends the bare page`() {
        val site = dir(projects, "site")
        val c = client()
        val (held, address) = request(folderQuery(site))
        c.shouldInterceptRequest(view, held)
        assertTrue(gate.isHeldDocument(address))

        c.shouldInterceptRequest(view, request("ew=true").first)
        assertFalse(gate.isHeldDocument(address))
    }

    // ---- the bare page is not the workbench -----------------------------------------------------------

    @Test
    fun `the load of the bare page is told as no page at all`() {
        val site = dir(projects, "site")
        val c = client()
        val (request, address) = request(folderQuery(site, "&tkn=SECRET"))
        c.shouldInterceptRequest(view, request)

        c.onPageFinished(view, address)
        assertEquals(listOf<String?>(null), pages, "the bare page was recorded as the open workspace")

        gate.answer(gate.question()!!, true)
        c.onPageFinished(view, address)
        assertEquals(address, pages.last(), "once answered, the same address is the workbench")
    }

    @Test
    fun `the bare page has no sign-in page and gets no bridge`() {
        val site = dir(projects, "site")
        val trusted = dir(projects, "trusted").also { trust.trust(it.path) }
        val c = client()

        val (_, held) = request(folderQuery(site))
        c.shouldInterceptRequest(view, request(folderQuery(site)).first)
        every { view.url } returns held
        c.onPageStarted(view, held, null)
        assertNull(c.authPage(view), "the bridge token and a sign-in callback are for the workbench alone")

        val (_, open) = request(folderQuery(trusted))
        every { view.url } returns open
        c.onPageStarted(view, open, null)
        assertNotNull(c.authPage(view), "the control: the workbench of a trusted folder has one")
    }

    // ---- an update asks about nothing that was in use -------------------------------------------------

    @Test
    fun `a profile from the earlier release is asked about nothing it had in use`() {
        val a = dir(projects, "a")
        dir(a, "packages/web")
        val b = dir(projects, "b")
        val copy = dir(copies, "0123456789ab")
        dir(copies, "by-name/0123456789ab")
        val remembered = dir(base, "sdcard/Download/site")
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, remembered.path).apply()
        trust.seedOnce()
        val c = client()

        val before = listOf(
            projects, a, File(a, "packages/web"), b, copy, File(copy, "src"),
            File(copies, "by-name/0123456789ab/Work/src"), remembered,
        )
        for (path in before) {
            assertNull(serve(folderQuery(path), c), "${path.path} was in use and was asked about")
        }
        assertEquals(0, host.raised, "an update must not put a question in front of work in progress")

        assertBarePage(serve(folderQuery(dir(projects, "cloned-after")), c), "a folder made after the update")
        assertEquals(1, host.raised)
    }

    // ---- a question ends with the page it belongs to -------------------------------------------------

    @Test
    fun `a question the screen drops is gone, and a late answer to it does nothing`() {
        val site = dir(projects, "site")
        val (request, address) = request(folderQuery(site))
        client().shouldInterceptRequest(view, request)
        val asked = gate.question()!!

        gate.drop()

        assertNull(gate.question())
        assertFalse(gate.isHeldDocument(address))
        gate.answer(asked, true)
        gate.answer(asked, false)
        assertEquals(0, host.loaded.size + host.emptied, "a dialog that outlived its page loaded or closed a folder")
        assertFalse(trust.isTrusted(site.path))
    }

    @Test
    fun `a request that goes through retracts the question of the page it replaced`() {
        val site = dir(projects, "site")
        val trusted = dir(projects, "trusted").also { trust.trust(it.path) }
        val c = client()
        c.shouldInterceptRequest(view, request(folderQuery(site)).first)
        val raisedBefore = host.raised
        assertNotNull(gate.question())

        c.shouldInterceptRequest(view, request(folderQuery(trusted)).first)

        assertNull(gate.question(), "a dialog about a folder that is no longer on its way stayed up over another")
        assertEquals(raisedBefore + 1, host.raised, "the screen was not told to take the dialog down")
    }

    @Test
    fun `a request that goes through with no question waiting says nothing`() {
        client().shouldInterceptRequest(view, request(folderQuery(projects)).first)
        client().shouldInterceptRequest(view, request("ew=true").first)
        assertEquals(0, host.raised)
    }

    @Test
    fun `the bare page is known with or without the fragment the page address carries`() {
        val site = dir(projects, "site")
        val (request, address) = request(folderQuery(site))
        client().shouldInterceptRequest(view, request)

        assertTrue(gate.isHeldDocument(address))
        assertTrue(gate.isHeldDocument("$address#fragment"), "the page's address has a fragment the interceptor's lacks")
        assertFalse(gate.isHeldDocument(address.replace("site", "sitf")))
        assertFalse(gate.isHeldDocument(null))
    }

    @Test
    fun `a name that cannot be read does not stop the question`() {
        val site = dir(projects, "site")
        val failing = WorkspaceGate(trust, { throw IllegalStateException("no folder list yet") }, host)
        val c = VSCodroidWebViewClient(
            allowedPort = { PORT }, resourceRules = noResourceRules(), openFolder = { null },
            connectionToken = { null }, onCrash = {}, onPageLoaded = {}, onRetryServer = {},
            workspaceGate = failing,
        )

        assertBarePage(c.shouldInterceptRequest(view, request(folderQuery(site)).first), "an unreadable name")
        assertEquals(site.path, failing.question()!!.name, "the path stands for a name that cannot be read")
    }

    @Test
    fun `a yes for a folder that a trust given meanwhile covers loads it and records nothing more`() {
        val app = dir(projects, "app")
        val inside = dir(app, "inside")
        serve(folderQuery(inside))
        val question = gate.question()!!
        trust.trust(app.path)

        gate.answer(question, true)

        assertEquals(listOf(question.url), host.loaded)
        assertEquals(setOf(trust.keyOf(app.path)), prefs.getStringSet("workspace_trusted_paths", null))
    }

    // ---- the live token --------------------------------------------------------------------------------

    @Test
    fun `the held address is loaded again with the token of the server that is running`() {
        val held = "http://127.0.0.1:41234/?folder=%2Fa%2Fb&payload=%5B%5B%22openFile%22%2C%22x%22%5D%5D&tkn=OLD"
        assertEquals(
            "http://127.0.0.1:41234/?folder=%2Fa%2Fb&payload=%5B%5B%22openFile%22%2C%22x%22%5D%5D&tkn=NEW",
            withLiveToken(held, "NEW"),
            "everything the workbench put in the address arrives as it was, in the same order",
        )
        assertEquals(
            "http://127.0.0.1:41234/?folder=%2Fa%2Fb&tkn=NEW",
            withLiveToken("http://127.0.0.1:41234/?folder=%2Fa%2Fb", "NEW"),
            "an address with no token gets the live one, so a cookie a restart made stale is not relied on",
        )
        assertEquals(
            "http://127.0.0.1:41234/?folder=%2Fa%2Fb",
            withLiveToken(held.replace("&payload=%5B%5B%22openFile%22%2C%22x%22%5D%5D", ""), null),
            "no token while the server is not up, and the stale one is not kept",
        )
        assertEquals(
            "http://127.0.0.1:41234/?folder=%2Fa&tkn=NEW#frag",
            withLiveToken("http://127.0.0.1:41234/?tkn=OLD&folder=%2Fa#frag", "NEW"),
        )
        assertEquals(
            "http://127.0.0.1:41234/?folder=%2Fa&tkn=NEW",
            withLiveToken("http://127.0.0.1:41234/?t%6bn=HIDDEN&folder=%2Fa&tkn=OLD", "NEW"),
            "a name spelled in an escape is the same parameter to the server, and a second one means no redirect",
        )
    }

    // ---- what the screen does about the question -----------------------------------------------------

    private fun question(name: String) = WorkspaceQuestion("/k/$name", "/p/$name", name, "http://x/?folder=/p/$name")

    @Test
    fun `the screen shows a question once, however often it is raised`() {
        val q = question("site")
        assertEquals(QuestionAction.SHOW, questionAction(q, trusted = false, canShow = true, shownKey = null))
        assertEquals(
            QuestionAction.NOTHING,
            questionAction(q, trusted = false, canShow = true, shownKey = q.key),
            "a request seen twice raised a second dialog over the first",
        )
    }

    @Test
    fun `another folder's question takes the place of the one on screen`() {
        assertEquals(
            QuestionAction.SHOW,
            questionAction(question("y"), trusted = false, canShow = true, shownKey = question("x").key),
        )
    }

    @Test
    fun `a question waits while the screen is stopped or leaving`() {
        assertEquals(
            QuestionAction.NOTHING,
            questionAction(question("site"), trusted = false, canShow = false, shownKey = null),
        )
    }

    @Test
    fun `a question for a folder trusted meanwhile is answered yes, so the bare page goes on`() {
        assertEquals(
            QuestionAction.PROCEED,
            questionAction(question("site"), trusted = true, canShow = true, shownKey = null),
            "the page waiting for it would stay bare with no question on it",
        )
        assertEquals(
            QuestionAction.PROCEED,
            questionAction(question("site"), trusted = true, canShow = false, shownKey = null),
            "a stopped screen has nothing to ask, and the answer is already known",
        )
    }

    @Test
    fun `a dialog with no question behind it comes down, and no dialog and no question is nothing`() {
        assertEquals(QuestionAction.DROP, questionAction(null, trusted = false, canShow = true, shownKey = "x"))
        assertEquals(QuestionAction.DROP, questionAction(null, trusted = false, canShow = false, shownKey = "x"))
        assertEquals(QuestionAction.NOTHING, questionAction(null, trusted = false, canShow = true, shownKey = null))
    }

    @Test
    fun `a question waits behind another dialog and is shown when that one closes`() {
        val q = question("site")
        assertEquals(
            QuestionAction.NOTHING,
            questionAction(q, trusted = false, canShow = true, shownKey = null, otherDialogUp = true),
        )
        assertEquals(
            QuestionAction.SHOW,
            questionAction(q, trusted = false, canShow = true, shownKey = null, otherDialogUp = false),
        )
    }

    // ---- the name the question carries ---------------------------------------------------------------

    @Test
    fun `a name is shown as the folder has it, cleaned`() {
        assertEquals("site", questionName("site", "/fallback"))
        assertEquals("a b", questionName("a\nb", "/fallback"), "a control character is a space")
        assertEquals("/fallback", questionName("", "/fallback"))
        assertEquals("/fallback", questionName(" \t ", "/fallback"), "a name that is nothing once cleaned is the path")
    }

    @Test
    fun `a name cannot turn the text around`() {
        val rlo = "‮"
        val name = questionName("project${rlo}txt.fdp", "/f")
        assertFalse(name.contains(rlo), "a right-to-left override made the name read as another")
        assertEquals("projecttxt.fdp", name)
        for (mark in listOf("‪", "‫", "‬", "‭", "⁦", "⁧", "⁨", "⁩", "‎", "‏", "؜")) {
            assertEquals("ab", questionName("a${mark}b", "/f"), "U+" + Integer.toHexString(mark.codePointAt(0)) + " stayed in the name")
        }
        assertEquals("a‍b", questionName("a‍b", "/f"), "a zero-width joiner is part of an emoji and stays")
    }

    @Test
    fun `a long name is cut at a character and ends in an ellipsis`() {
        val long = "x".repeat(MAX_QUESTION_NAME + 20)
        val cut = questionName(long, "/f")
        assertEquals(MAX_QUESTION_NAME + 1, cut.length)
        assertTrue(cut.endsWith("…"))
        assertEquals("x".repeat(MAX_QUESTION_NAME) + "…", cut)

        // Characters outside the basic plane count once, and are not cut in half.
        val faces = "😀".repeat(MAX_QUESTION_NAME + 5)
        val shown = questionName(faces, "/f")
        assertEquals(MAX_QUESTION_NAME, shown.codePointCount(0, shown.length - 1))
        assertTrue(shown.endsWith("…"))
        assertFalse(Character.isHighSurrogate(shown[shown.length - 2]), "a character was cut in half")
        assertEquals("x".repeat(MAX_QUESTION_NAME), questionName("x".repeat(MAX_QUESTION_NAME), "/f"), "at the limit nothing is cut")
    }

    private companion object {
        const val PORT = 41234
    }
}
