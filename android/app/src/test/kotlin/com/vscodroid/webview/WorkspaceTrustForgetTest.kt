package com.vscodroid.webview

import com.vscodroid.MainActivity
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Taking a trust back: what Manage Trusted Folders lists ([WorkspaceTrust.trustedKeys]) and what
 * forgetting one does ([WorkspaceTrust.forget]). The same setting as `WorkspaceTrustTest`: real
 * directories in a temporary tree and the preferences file in memory.
 */
class WorkspaceTrustForgetTest {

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
        base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = WorkspaceTrust(prefs, { projects.path }, { copies.path })
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun dir(parent: File, name: String) = File(parent, name).also { check(it.mkdirs()) }

    @Test
    fun `the list is what was trusted, sorted, and never the projects directory`() {
        val zeta = dir(projects, "zeta")
        val alpha = dir(base, "elsewhere/alpha")
        trust.trust(zeta.path)
        trust.trust(alpha.path)
        trust.trust(projects.path)
        prefs.edit().putString(MainActivity.KEY_LAST_FOLDER, projects.path).apply()
        trust.seedOnce()

        assertEquals(listOf(trust.keyOf(alpha.path), trust.keyOf(zeta.path)), trust.trustedKeys())
        assertTrue(trust.isTrusted(projects.path), "the projects directory is trusted without being listed")
    }

    @Test
    fun `a folder under one that holds the projects directory is listed on its own, since that one passes nothing down`() {
        val files = checkNotNull(projects.parentFile)
        val home = dir(files, "home")
        trust.trust(files.path)
        trust.trust(home.path)

        assertEquals(
            listOf(trust.keyOf(files.path), trust.keyOf(home.path)).sorted(),
            trust.trustedKeys(),
            "a folder trusted by its own answer is hidden behind one that does not cover it, and cannot be forgotten",
        )

        trust.forget(listOf(trust.keyOf(files.path)))

        assertTrue(trust.isTrusted(home.path), "forgetting the folder above took the other one with it")
        assertFalse(trust.isTrusted(files.path))
    }

    @Test
    fun `a forgotten folder is asked about again and the others stay`() {
        val one = dir(projects, "one")
        val two = dir(projects, "two")
        trust.trust(one.path)
        trust.trust(two.path)

        trust.forget(listOf(trust.keyOf(one.path)))

        assertFalse(trust.isTrusted(one.path), "a forgotten folder opened without asking")
        assertFalse(trust.isTrusted(File(one, "src").path))
        assertTrue(trust.isTrusted(two.path), "forgetting one folder took another's trust with it")
        assertEquals(listOf(trust.keyOf(two.path)), trust.trustedKeys())
        assertTrue(
            WorkspaceTrust(prefs, { projects.path }, { copies.path }).isTrusted(two.path) &&
                !WorkspaceTrust(prefs, { projects.path }, { copies.path }).isTrusted(one.path),
            "the forget is not what the next process reads",
        )
    }

    @Test
    fun `forgetting a parent stops what is under it from inheriting the trust`() {
        val app = dir(projects, "app")
        val web = dir(app, "packages/web")
        trust.trust(app.path)
        assertTrue(trust.isTrusted(web.path), "the control: a folder inside a trusted one inherits")

        trust.forget(listOf(trust.keyOf(app.path)))
        assertFalse(trust.isTrusted(web.path))

        // A folder trusted on its own keeps its trust when the parent goes.
        trust.trust(app.path)
        trust.trust(web.path)
        trust.forget(listOf(trust.keyOf(app.path)))
        assertTrue(trust.isTrusted(web.path))
        assertFalse(trust.isTrusted(dir(app, "packages/api").path))
    }

    @Test
    fun `a folder another listed one holds is listed only once that one is forgotten`() {
        val app = dir(projects, "app")
        val web = dir(app, "packages/web")
        trust.trust(app.path)
        trust.trust(web.path)

        // Listed, a forget of it would change nothing: the outer folder still holds it.
        assertEquals(listOf(trust.keyOf(app.path)), trust.trustedKeys())

        trust.forget(trust.trustedKeys())
        assertFalse(trust.isTrusted(app.path))
        assertTrue(trust.isTrusted(web.path), "the inner folder was trusted on its own")
        assertEquals(listOf(trust.keyOf(web.path)), trust.trustedKeys())

        trust.forget(trust.trustedKeys())
        assertFalse(trust.isTrusted(web.path), "a listed folder still opened without asking after Forget")
        assertEquals(emptyList<String>(), trust.trustedKeys())
    }

    @Test
    fun `forgetting everything leaves the projects directory trusted`() {
        trust.trust(dir(projects, "a").path)
        trust.trust(dir(base, "b").path)

        trust.forget(trust.trustedKeys())

        assertEquals(emptyList<String>(), trust.trustedKeys())
        assertTrue(trust.isTrusted(projects.path))
        assertFalse(trust.isTrusted(File(projects, "a").path))
    }

    @Test
    fun `what the seed put in can be forgotten, and the seed does not put it back`() {
        val old = dir(projects, "old")
        val copy = dir(copies, "0123456789ab")
        assertTrue(trust.seedOnce())
        assertTrue(trust.isTrusted(old.path) && trust.isTrusted(copy.path))

        trust.forget(trust.trustedKeys())

        assertFalse(trust.seedOnce(), "the seed ran a second time")
        assertFalse(trust.isTrusted(old.path))
        assertFalse(trust.isTrusted(File(copies, "by-name/0123456789ab/Work").path), "a named path of the forgotten copy")
    }

    @Test
    fun `a key is forgotten as it is listed, for a folder that is gone and for one that is not a path`() {
        val gone = dir(base, "deleted-later")
        trust.trust(gone.path)
        trust.trust("vscode-remote://127.0.0.1:1/a/b")
        check(gone.delete())

        trust.forget(trust.trustedKeys())

        assertEquals(emptyList<String>(), trust.trustedKeys())
        assertFalse(trust.isTrusted("vscode-remote://127.0.0.1:1/a/b"))
    }

    @Test
    fun `the projects directory's files and a folder's unchecked answer are listed beside the folders, and forgetting one asks again`() {
        File(projects, "pytest.ini").writeText("[pytest]")
        val app = dir(projects, "app")
        trust.trust(app.path)
        val files = trust.untrustedWith(trust.keyOf(projects.path), "projects").single()
        val unchecked = UncheckedFolder.keyFor(trust.keyOf(app.path))
        trust.trustKey(files.key)
        trust.trustKey(unchecked)

        assertEquals(listOf(trust.keyOf(app.path), files.key, unchecked).sorted(), trust.trustedKeys())

        trust.forget(listOf(files.key))
        assertEquals(listOf(files), trust.untrustedWith(trust.keyOf(projects.path), "projects"), "the files were not asked about again")
        assertTrue(trust.isTrustedKey(unchecked), "forgetting the files took another answer with it")

        trust.forget(listOf(unchecked))
        assertFalse(trust.isTrustedKey(unchecked))
        assertTrue(trust.isTrusted(app.path), "forgetting the answer for a folder's links forgot the folder")
    }

    @Test
    fun `an answer to new content replaces the one for the old, in one write of the list`() {
        val config = File(projects, "tailwind.config.js").also { it.writeText("module.exports = {}") }
        val old = trust.untrustedWith(trust.keyOf(projects.path), "projects").single()
        trust.trustKey(old.key)
        config.writeText("module.exports = { content: [] }")
        val new = trust.untrustedWith(trust.keyOf(projects.path), "projects").single()
        val before = prefs.transactions.size

        trust.trustKey(new.key)

        assertEquals(before + 1, prefs.transactions.size)
        assertEquals(setOf("workspace_trusted_paths"), prefs.transactions.last().keys)
        assertEquals(listOf(new.key), trust.trustedKeys())
        assertFalse(trust.isTrustedKey(old.key), "the key of the content that was replaced is still trusted")
    }

    @Test
    fun `a forget writes the trusted list alone, once`() {
        trust.trust(dir(projects, "a").path)
        val before = prefs.transactions.size

        trust.forget(trust.trustedKeys())

        assertEquals(before + 1, prefs.transactions.size)
        assertEquals(setOf("workspace_trusted_paths"), prefs.transactions.last().keys)
    }
}
