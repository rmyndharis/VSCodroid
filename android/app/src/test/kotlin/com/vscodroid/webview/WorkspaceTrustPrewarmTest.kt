package com.vscodroid.webview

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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class WorkspaceTrustPrewarmTest {

    @TempDir
    lateinit var temp: File

    private lateinit var base: File
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var untitled: File
    private lateinit var prefs: InMemoryPreferences

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        base = temp.canonicalFile
        projects = File(base, "files/projects").apply { check(mkdirs()) }
        copies = File(base, "files/saf-mirrors").apply { check(mkdirs()) }
        untitled = File(base, "files/untitled-workspaces").apply { check(mkdirs()) }
        prefs = InMemoryPreferences()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `isTrustedPrepared uses one-shot resolveOnIo snapshot without re-querying filesystem roots`() {
        val site = File(projects, "site").apply { check(mkdirs()) }
        var projectsCalls = 0
        var mirrorsCalls = 0
        var untitledCalls = 0
        val trust = WorkspaceTrust(
            prefs,
            {
                projectsCalls++
                projects.path
            },
            {
                mirrorsCalls++
                copies.path
            },
            {
                untitledCalls++
                untitled.path
            },
        )

        val prepared = trust.resolveOnIo(site.path)
        val afterPrepareProjects = projectsCalls
        val afterPrepareMirrors = mirrorsCalls
        val afterPrepareUntitled = untitledCalls

        assertFalse(trust.isTrustedPrepared(prepared))
        trust.trustKey(prepared.key)
        assertTrue(trust.isTrustedPrepared(prepared))
        trust.forget(listOf(prepared.key))
        assertFalse(trust.isTrustedPrepared(prepared))

        assertEquals(afterPrepareProjects, projectsCalls, "isTrustedPrepared re-queried projectsRoot")
        assertEquals(afterPrepareMirrors, mirrorsCalls, "isTrustedPrepared re-queried mirrorsRoot")
        assertEquals(afterPrepareUntitled, untitledCalls, "isTrustedPrepared re-queried untitledRoot")
    }

    @Test
    fun `retargeted symlink never inherits stale trust across isTrusted or subsequent resolveOnIo`() {
        val trustedDir = File(projects, "trusted").apply { check(mkdirs()) }
        val untrustedDir = File(projects, "untrusted").apply { check(mkdirs()) }
        val link = File(base, "active-link")
        assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), trustedDir.toPath()) }.isSuccess)

        val trust = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })
        trust.trust(trustedDir.path)

        val first = trust.resolveOnIo(link.path)
        assertTrue(trust.isTrustedPrepared(first))
        assertTrue(trust.isTrusted(link.path))

        // Retarget the same path to an untrusted folder.
        Files.delete(link.toPath())
        Files.createSymbolicLink(link.toPath(), untrustedDir.toPath())

        assertFalse(
            trust.isTrusted(link.path),
            "isTrusted returned stale trust after symlink retargeted to an untrusted folder",
        )
        val second = trust.resolveOnIo(link.path)
        assertFalse(
            trust.isTrustedPrepared(second),
            "fresh resolveOnIo returned stale trust after symlink retargeted to an untrusted folder",
        )
    }

    @Test
    fun `resolved untitled workspace files remain trusted while symlinked files stay untrusted`() {
        val trust = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })
        val valid = File(untitled, "Untitled-1.code-workspace").apply { writeText("{\"folders\":[]}") }
        val outside = File(base, "outside.code-workspace").apply { writeText("{\"folders\":[]}") }
        val planted = File(untitled, "Untitled-2.code-workspace")
        assumeTrue(runCatching { Files.createSymbolicLink(planted.toPath(), outside.toPath()) }.isSuccess)

        val validPrepared = trust.resolveOnIo(valid.path)
        val plantedPrepared = trust.resolveOnIo(planted.path)

        assertTrue(trust.isTrustedPrepared(validPrepared))
        assertFalse(trust.isTrustedPrepared(plantedPrepared))
        assertTrue(trust.isTrusted(valid.path))
        assertFalse(trust.isTrusted(planted.path))
    }
}
