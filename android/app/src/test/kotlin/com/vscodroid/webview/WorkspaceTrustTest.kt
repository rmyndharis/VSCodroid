package com.vscodroid.webview

import com.vscodroid.MainActivity
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.unmockkAll
import com.vscodroid.util.Logger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

/**
 * The record of the folders the person has let the app open, as a value: the key a path is kept
 * under, what is trusted without asking, what a trust covers, what an update puts in, and that all of
 * it survives the process.
 *
 * Real directories and real links in a temporary tree, and the preferences file in memory
 * ([InMemoryPreferences]). Nothing of the platform is faked except the one place a file's name is
 * said on a device and cannot be here: the data directory's two spellings, which are strings.
 */
class WorkspaceTrustTest {

    @TempDir
    lateinit var temp: File

    private lateinit var base: File
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var prefs: InMemoryPreferences
    private lateinit var trust: WorkspaceTrust

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        // The canonical form of the temporary directory: on a Mac it is behind a link.
        base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = WorkspaceTrust(prefs, { projects.path }, { copies.path })
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun dir(parent: File, name: String) = File(parent, name).also { check(it.mkdirs()) }

    private fun link(at: File, to: File) {
        assumeTrue(runCatching { Files.createSymbolicLink(at.toPath(), to.toPath()) }.isSuccess) {
            "this filesystem makes no symbolic links"
        }
    }

    // ---- the key -------------------------------------------------------------------------------

    @Test
    fun `the two spellings of the data directory are one key`() {
        val home = WorkspaceTrust(
            prefs,
            { "/data/user/0/com.vscodroid/files/projects" },
            { "/data/user/0/com.vscodroid/files/saf-mirrors" },
        )
        assertEquals(
            home.keyOf("/data/user/0/com.vscodroid/files/projects/app"),
            home.keyOf("/data/data/com.vscodroid/files/projects/app"),
            "the platform's canonical form of the data directory differs from one release to the next, " +
                "so a folder trusted under one spelling would be asked about again under the other",
        )
        assertEquals(
            "/data/user/0/com.vscodroid/files/projects/app",
            home.keyOf("/data/data/com.vscodroid/files/projects/app"),
        )
        assertEquals(
            "/data/user/10/com.vscodroid/files/projects/app",
            home.keyOf("/data/user/10/com.vscodroid/files/projects/app"),
            "another user's data directory is not user 0's",
        )
    }

    @Test
    fun `a trailing slash, a dot and a parent segment change nothing`() {
        val app = dir(projects, "app")
        val key = trust.keyOf(app.path)
        assertEquals(key, trust.keyOf(app.path + "/"))
        assertEquals(key, trust.keyOf(app.path + "/."))
        assertEquals(key, trust.keyOf(File(projects, "other/../app").path))
        assertEquals(key, trust.keyOf(File(projects, "./app").path))
    }

    @Test
    fun `a link is followed to the folder it leads to`() {
        val real = dir(base, "elsewhere/real")
        val link = File(projects, "link")
        link(link, real)
        assertEquals(trust.keyOf(real.path), trust.keyOf(link.path))
        assertEquals(trust.keyOf(File(real, "sub/deep").path), trust.keyOf(File(link, "sub/deep").path))
    }

    @Test
    fun `a parent segment after a link goes where the system takes it`() {
        val app = dir(projects, "app")
        val outside = dir(base, "elsewhere/untrusted")
        val beside = File(base, "elsewhere/b").also { check(it.mkdirs()) }
        link(File(app, "a"), outside)

        // `app/a/..` is `elsewhere` once the link is followed, and not `app`, which is what tidying the
        // text first would say: that would put a folder of the other tree inside the trusted one.
        val path = File(app, "a/../b").path
        assertEquals(trust.keyOf(beside.path), trust.keyOf(path))
        assertNotEquals(trust.keyOf(File(app, "b").path), trust.keyOf(path))
        trust.trust(app.path)
        assertFalse(trust.isTrusted(path), "a folder outside the trusted one was taken for inside it")
        assertTrue(trust.isTrusted(File(app, "b").path), "the control: the folder the text names, when no link is in the way")
    }

    @Test
    fun `the named path of a device folder is the copy it links to, whether or not the link is there`() {
        val copy = dir(copies, "0123456789ab")
        val named = File(copies, "by-name/0123456789ab").also { check(it.mkdirs()) }
        val withLink = File(named, "Work")
        link(withLink, File("../../0123456789ab"))
        assertEquals(trust.keyOf(copy.path), trust.keyOf(withLink.path))
        assertEquals(trust.keyOf(File(copy, "src").path), trust.keyOf(File(withLink, "src").path))

        // The link a person deleted, or one this app has not made yet: the same copy, by its text.
        assertEquals(
            trust.keyOf(File(copy, "src").path),
            trust.keyOf(File(copies, "by-name/0123456789ab/Missing/src").path),
        )
    }

    @Test
    fun `a named path whose link leads to another copy is that other copy`() {
        val trusted = dir(copies, "0123456789ab")
        val other = dir(copies, "fedcba987654")
        val named = File(copies, "by-name/0123456789ab").also { check(it.mkdirs()) }
        val tampered = File(named, "Work")
        link(tampered, File("../../fedcba987654"))

        assertEquals(trust.keyOf(other.path), trust.keyOf(tampered.path))
        assertNotEquals(trust.keyOf(trusted.path), trust.keyOf(tampered.path))
        trust.trust(trusted.path)
        assertFalse(
            trust.isTrusted(tampered.path),
            "the name says one copy and the link opens another: the workbench opens what the link leads to",
        )
    }

    @Test
    fun `a value that is not an absolute path is kept as written`() {
        for (raw in listOf("vscode-remote://127.0.0.1:1/a/b", "file:///a", "relative/dir", "")) {
            assertEquals(raw, trust.keyOf(raw))
            assertFalse(trust.isTrusted(raw), "'$raw' is not a path this app can place, so it asks")
        }
        trust.trust("vscode-remote://127.0.0.1:1/a/b")
        assertTrue(trust.isTrusted("vscode-remote://127.0.0.1:1/a/b"))
        assertFalse(
            trust.isTrusted("vscode-remote://127.0.0.1:1/a/b/c"),
            "a text that is not a path passes nothing down: it never inherits",
        )
        assertFalse(trust.isTrusted("/a/b"), "and it is not the path it names")
    }

    @Test
    fun `a path the platform cannot spell asks and does not throw`() {
        assertFalse(trust.isTrusted("/a\u0000b"))
    }

    // ---- what is trusted without asking ------------------------------------------------------

    @Test
    fun `the projects directory is trusted as that exact path and its children are not`() {
        assertTrue(trust.isTrusted(projects.path))
        assertTrue(trust.isTrusted(projects.path + "/"))
        assertFalse(trust.isTrusted(dir(projects, "cloned").path), "what arrives there later is what to ask about")
        assertFalse(trust.isTrusted(base.path), "its parent is not the projects directory")
    }

    @Test
    fun `the projects directory is trusted through a link to it`() {
        val home = dir(base, "files/home")
        val link = File(home, "projects")
        link(link, projects)
        assertTrue(trust.isTrusted(link.path), "the terminal's ~/projects is the projects directory")
        assertFalse(trust.isTrusted(dir(projects, "x").let { File(link, "x").path }))
    }

    // ---- what opens with the projects directory --------------------------------------------------

    @Test
    fun `the folders in the projects directory that nobody trusted open with it, each named once`() {
        val evil = dir(projects, "evil")
        val second = dir(projects, "second")
        dir(projects, "trusted").also { trust.trust(it.path) }
        dir(projects, ".vscode")
        File(projects, "notes.txt").writeText("a file is the directory's own content")
        val elsewhere = dir(base, "elsewhere")
        link(File(projects, "outlink"), elsewhere)
        link(File(projects, "zz-same"), elsewhere)
        link(File(projects, "dangling"), File(base, "gone"))
        link(File(projects, "to-a-file"), File(projects, "notes.txt"))
        link(File(projects, "to-trusted"), File(projects, "trusted"))
        link(File(projects, "self"), projects)

        assertEquals(
            listOf("evil" to trust.keyOf(evil.path), "outlink" to trust.keyOf(elsewhere.path), "second" to trust.keyOf(second.path)),
            trust.untrustedIn(trust.keyOf(projects.path)),
            "a link is named as the directory shows it and recorded as where it leads, once per place",
        )
        assertFalse(trust.opensWithoutQuestion(projects.path))
        assertTrue(trust.isTrusted(projects.path), "the screen's records ask about the path alone, which stays trusted")

        listOf(evil, second, elsewhere).forEach { trust.trust(it.path) }
        assertEquals(emptyList<Pair<String, String>>(), trust.untrustedIn(trust.keyOf(projects.path)))
        assertTrue(trust.opensWithoutQuestion(projects.path))
    }

    @Test
    fun `a link named like the projects directory's settings is followed`() {
        val elsewhere = dir(base, "elsewhere")
        link(File(projects, ".vscode"), elsewhere)
        assertEquals(listOf(".vscode" to trust.keyOf(elsewhere.path)), trust.untrustedIn(trust.keyOf(projects.path)))
    }

    @Test
    fun `an empty projects directory, a trusted folder and one nobody trusted open as their own trust says`() {
        assertTrue(trust.opensWithoutQuestion(projects.path))
        val site = dir(projects, "site")
        dir(site, "inside")
        assertFalse(trust.opensWithoutQuestion(site.path))
        trust.trust(site.path)
        assertTrue(trust.opensWithoutQuestion(site.path), "a trusted folder passes its trust to what it holds")
        assertEquals(emptyList<Pair<String, String>>(), trust.untrustedIn(trust.keyOf(site.path)))
        assertEquals(emptyList<Pair<String, String>>(), trust.untrustedIn("vscode-remote://x/data"), "not a path, so nothing is listed")
    }

    @Test
    fun `a folder holding a link to the projects directory opens the folders in it too`() {
        val home = dir(base, "files/home").also { trust.trust(it.path) }
        link(File(home, "projects"), projects)
        val evil = dir(projects, "evil")

        assertEquals(listOf("projects/evil" to trust.keyOf(evil.path)), trust.untrustedIn(trust.keyOf(home.path)))
        assertFalse(trust.opensWithoutQuestion(home.path), "the home directory reached the projects directory's folders through its link")
        trust.trust(evil.path)
        assertTrue(trust.opensWithoutQuestion(home.path))
    }

    @Test
    fun `the empty window is not a path and is never asked about`() {
        // The gate never calls with it; a record that answered yes for nothing would be a hole.
        assertFalse(trust.isTrusted(""))
    }

    // ---- untitled workspaces ------------------------------------------------------------------------

    private fun untitledRecord(untitled: File) = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })

    @Test
    fun `an untitled workspace's file is trusted by its place, and nothing under or beside it`() {
        val untitled = dir(base, "files/untitled-workspaces")
        val record = untitledRecord(untitled)
        val file = File(untitled, "Untitled-1.code-workspace").also { it.writeText("{\"folders\": []}") }
        assertTrue(record.isTrusted(file.path), "the workbench's own file")
        assertFalse(record.isTrusted(untitled.path), "the directory itself")
        assertFalse(record.isTrusted(dir(untitled, "folder").path), "a folder in it")
        val nested = File(dir(untitled, "deeper"), "Untitled-2.code-workspace").also { it.writeText("{}") }
        assertFalse(record.isTrusted(nested.path), "a workspace file below it")
        assertFalse(record.isTrusted(dir(untitled, "Untitled-3.code-workspace").path), "a directory with the suffix")
        assertFalse(record.isTrusted(File(untitled, "Untitled-4.code-workspace").path), "a file that is not there")
        assertEquals(emptyList<String>(), prefs.writes, "a place is never stored, so nothing inherits it")
        assertFalse(trust.isTrusted(file.path), "a record that names no such directory trusts nothing there")
    }

    @Test
    fun `a link in the untitled workspaces directory is judged by where it leads`() {
        val untitled = dir(base, "files/untitled-workspaces")
        val elsewhere = File(dir(base, "downloads"), "other.code-workspace").also { it.writeText("{}") }
        val planted = File(untitled, "Untitled-1.code-workspace")
        link(planted, elsewhere)
        assertFalse(untitledRecord(untitled).isTrusted(planted.path))
    }

    @Test
    fun `an untitled workspaces directory that is a link trusts nothing`() {
        val elsewhere = dir(base, "downloads")
        File(elsewhere, "Untitled-1.code-workspace").writeText("{}")
        val untitled = File(base, "files/untitled-workspaces")
        link(untitled, elsewhere)
        assertFalse(untitledRecord(untitled).isTrusted(File(untitled, "Untitled-1.code-workspace").path))
    }

    // ---- what a trust covers --------------------------------------------------------------------

    @Test
    fun `a trusted folder covers what is inside it and nothing beside it`() {
        val app = dir(projects, "app")
        val sibling = dir(projects, "app-two")
        assertFalse(trust.isTrusted(app.path))
        trust.trust(app.path)
        assertTrue(trust.isTrusted(app.path))
        assertTrue(trust.isTrusted(dir(app, "packages/web").path))
        assertTrue(trust.isTrusted(File(app, "x.code-workspace").path))
        assertFalse(trust.isTrusted(sibling.path), "a name that is a prefix of another is not its parent")
        assertFalse(trust.isTrusted(projects.path + "/appx"))
    }

    @Test
    fun `a link inside a trusted folder that leads out does not carry the trust`() {
        val app = dir(projects, "app")
        val outside = dir(base, "downloads/untrusted-repo")
        link(File(app, "vendor"), outside)
        trust.trust(app.path)
        assertFalse(
            trust.isTrusted(File(app, "vendor").path),
            "the key is where the link leads, which is not inside the folder that was trusted",
        )
    }

    @Test
    fun `trusting the projects directory stores nothing and trusts no child`() {
        trust.trust(projects.path)
        assertFalse(trust.isTrusted(dir(projects, "cloned").path))
        assertEquals(emptyList<String>(), prefs.writes, "the root is trusted as itself and is never stored")
    }

    @Test
    fun `a trust is kept across the process`() {
        val app = dir(projects, "app")
        trust.trust(app.path)
        val later = WorkspaceTrust(prefs, { projects.path }, { copies.path })
        assertTrue(later.isTrusted(File(app, "deep").path))
    }

    @Test
    fun `a trust under the other spelling of the data directory is the same trust`() {
        val home = WorkspaceTrust(
            prefs,
            { "/data/user/0/com.vscodroid/files/projects" },
            { "/data/user/0/com.vscodroid/files/saf-mirrors" },
        )
        home.trust("/data/data/com.vscodroid/files/elsewhere/site")
        assertTrue(home.isTrusted("/data/user/0/com.vscodroid/files/elsewhere/site/src"))
    }

    // ---- the seed ---------------------------------------------------------------------------

    @Test
    fun `an update trusts what the earlier release had in use and asks about nothing of it`() {
        val a = dir(projects, "a")
        val b = dir(projects, "b")
        val workspaceFile = File(projects, "multi.code-workspace").also { it.writeText("{}") }
        val notes = File(projects, "README.md").also { it.writeText("hello") }
        val copy = dir(copies, "0123456789ab")
        val other = dir(copies, "fedcba987654")
        // None of these is a copy of a device folder.
        dir(copies, "by-name")
        dir(copies, "discarded-0123456789ab")
        File(copies, "0123456789ab.synced").writeText("{}")
        val remembered = dir(base, "sdcard/Download/site")
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, remembered.path).apply()

        assertTrue(trust.seedOnce())

        for (path in listOf(a, b, copy, other, remembered, workspaceFile)) {
            assertTrue(trust.isTrusted(path.path), "${path.name} was in use and is asked about")
        }
        assertTrue(trust.isTrusted(dir(a, "packages/x").path), "a folder inside a project that was in use")
        assertTrue(trust.isTrusted(File(copies, "by-name/0123456789ab/Work/src").path), "a named path of a copy")
        assertFalse(trust.isTrusted(notes.path), "a plain file is not a folder")
        assertFalse(trust.isTrusted(File(copies, "discarded-0123456789ab").path))
        assertFalse(trust.isTrusted(File(copies, "by-name").path))
        assertFalse(trust.isTrusted(dir(base, "somewhere/else").path))
    }

    @Test
    fun `a link among the projects is not trusted by what it leads to`() {
        val downloads = dir(base, "sdcard/Download")
        val repository = dir(downloads, "unpacked-repository")
        val link = File(projects, "dl")
        link(link, downloads)
        val copyLink = File(copies, "0123456789ab")
        link(copyLink, downloads)
        val own = dir(projects, "own")

        trust.seedOnce()

        assertTrue(trust.isTrusted(own.path))
        assertFalse(trust.isTrusted(link.path), "a link asks once, and so does what it leads to")
        assertFalse(trust.isTrusted(downloads.path), "the whole of a folder of downloads was trusted through a link")
        assertFalse(trust.isTrusted(repository.path))
        assertFalse(trust.isTrusted(copyLink.path))
    }

    @Test
    fun `the folder open last is seeded through any spelling it was recorded under`() {
        val copy = dir(copies, "0123456789ab")
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, File(copies, "by-name/0123456789ab/Work").path).apply()
        trust.seedOnce()
        assertTrue(trust.isTrusted(copy.path))
    }

    @Test
    fun `a workspace that was in use passes its folders on, from the projects directory or as the one open last`() {
        val elsewhere = dir(base, "files/elsewhere")
        val other = dir(base, "files/other")
        File(projects, "all.code-workspace").writeText("""{"folders": [{"path": "../elsewhere"}]}""")
        val last = File(dir(base, "files/home"), "last.code-workspace").apply {
            writeText("""{"folders": [{"uri": "file://${other.path}"}]}""")
        }
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, last.path).apply()

        trust.seedOnce()

        assertTrue(trust.isTrusted(elsewhere.path), "an update asks about a folder a workspace under projects opened")
        assertTrue(trust.isTrusted(other.path), "an update asks about a folder the workspace open last opened")
        assertTrue(trust.isTrusted(last.path))
        assertFalse(trust.isTrusted(dir(base, "files/never-listed").path))
    }

    @Test
    fun `a key is trusted and recorded as its path is`() {
        val site = dir(projects, "site")
        val key = trust.keyOf(site.path)
        assertFalse(trust.isTrustedKey(key))
        trust.trustKey(key)
        assertTrue(trust.isTrusted(site.path))
        assertTrue(trust.isTrustedKey(trust.keyOf(File(site, "sub").path)), "a trust by key does not cover what is under it")
        assertTrue(trust.isTrustedKey(trust.keyOf(projects.path)), "the projects directory is trusted by its key too")
        trust.trustKey(trust.keyOf(projects.path))
        assertFalse(trust.isTrusted(dir(projects, "later").path), "the projects directory was stored through its key")
    }

    @Test
    fun `the projects directory as the folder open last does not trust the folders under it`() {
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, projects.path).apply()
        trust.seedOnce()
        assertFalse(
            trust.isTrusted(dir(projects, "cloned-after-the-update").path),
            "the remembered folder is very often the projects directory: stored, it would trust every " +
                "repository cloned into it afterwards",
        )
    }

    @Test
    fun `the closed-folder record and an unreadable one are not trusted`() {
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, "vscodroid:closed").apply()
        trust.seedOnce()
        assertFalse(trust.isTrusted("vscodroid:closed"))
    }

    @Test
    fun `the seed runs once and a folder made afterwards asks`() {
        val old = dir(projects, "old")
        assertTrue(trust.seedOnce())
        val cloned = dir(projects, "cloned-later")
        assertFalse(trust.seedOnce(), "the second launch finds the mark and does nothing")
        assertTrue(trust.isTrusted(old.path))
        assertFalse(trust.isTrusted(cloned.path), "made after the update, so it is not something the update vouches for")
    }

    @Test
    fun `a fresh install trusts nothing but what the app itself makes`() {
        // The splash's repairs run on an empty projects directory.
        assertTrue(trust.seedOnce())
        assertTrue(trust.isTrusted(projects.path))
        assertFalse(trust.isTrusted(dir(projects, "first-clone").path))
        assertEquals(emptySet<String>(), prefs.getStringSet("workspace_trusted_paths", null))
    }

    @Test
    fun `the seed and its mark are one transaction, written to the disk before the repair ends`() {
        val old = dir(projects, "old")

        assertTrue(trust.seedOnce())

        val written = prefs.transactions.single()
        assertEquals(
            setOf("workspace_trusted_paths", "workspace_trust_seeded"), written.keys,
            "a mark without the list would lose the seed for good, and a list without the mark would be put in again",
        )
        assertTrue(
            written.committed,
            "an apply that the process can outlive only by luck: a repository cloned right after the repair " +
                "would be there when the next launch seeds again, and be taken for one the update found",
        )
        assertTrue(trust.isTrusted(old.path))
    }

    @Test
    fun `a seed that was never marked is made again, and one that was is not`() {
        val old = dir(projects, "old")
        // What a launch leaves when its write never reached the disk: the file as it was.
        val fresh = InMemoryPreferences()
        assertTrue(WorkspaceTrust(fresh, { projects.path }, { copies.path }).seedOnce())
        assertTrue(WorkspaceTrust(fresh, { projects.path }, { copies.path }).isTrusted(old.path))

        val later = dir(projects, "made-after")
        assertFalse(WorkspaceTrust(fresh, { projects.path }, { copies.path }).seedOnce(), "the mark ends it")
        assertFalse(WorkspaceTrust(fresh, { projects.path }, { copies.path }).isTrusted(later.path))

        val untouched = InMemoryPreferences()
        assertTrue(WorkspaceTrust(untouched, { projects.path }, { copies.path }).seedOnce(), "no mark, so it is made")
        assertTrue(WorkspaceTrust(untouched, { projects.path }, { copies.path }).isTrusted(later.path))
    }

    @Test
    fun `a trust given before the seed is kept by it`() {
        val mine = dir(base, "mine")
        trust.trust(mine.path)
        val old = dir(projects, "old")
        trust.seedOnce()
        assertTrue(trust.isTrusted(mine.path))
        assertTrue(trust.isTrusted(old.path))
    }

    @Test
    fun `two trusts in a row both stay`() {
        // The fake hands back a copy that cannot be changed, as the real file's set must be treated: a
        // record that added to what it read would fail here, or lose the first trust.
        val one = dir(base, "one")
        val two = dir(base, "two")
        trust.trust(one.path)
        trust.trust(two.path)
        assertEquals(2, prefs.getStringSet("workspace_trusted_paths", null)!!.size)
        assertNotEquals(trust.keyOf(one.path), trust.keyOf(two.path))
        assertTrue(trust.isTrusted(one.path) && trust.isTrusted(two.path))
    }
}
