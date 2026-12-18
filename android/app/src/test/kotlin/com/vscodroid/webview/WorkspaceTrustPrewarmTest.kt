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
    fun `isTrusted uses prewarmed resolution without re-querying filesystem roots`() {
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

        trust.prepareOnIo(site.path)
        assertTrue(trust.hasPrepared(site.path))
        val afterPrepareProjects = projectsCalls
        val afterPrepareMirrors = mirrorsCalls
        val afterPrepareUntitled = untitledCalls

        assertFalse(trust.isTrusted(site.path))
        trust.trustKey(trust.keyOf(site.path))
        assertTrue(trust.isTrusted(site.path))
        trust.forget(listOf(trust.keyOf(site.path)))
        assertFalse(trust.isTrusted(site.path))

        assertEquals(afterPrepareProjects, projectsCalls, "isTrusted re-queried projectsRoot after prepareOnIo")
        assertEquals(afterPrepareMirrors, mirrorsCalls, "isTrusted re-queried mirrorsRoot after prepareOnIo")
        assertEquals(afterPrepareUntitled, untitledCalls, "isTrusted re-queried untitledRoot after prepareOnIo")
    }

    @Test
    fun `prewarmed untitled workspace files remain trusted while symlinked files stay untrusted`() {
        val trust = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })
        val valid = File(untitled, "Untitled-1.code-workspace").apply { writeText("{\"folders\":[]}") }
        val outside = File(base, "outside.code-workspace").apply { writeText("{\"folders\":[]}") }
        val planted = File(untitled, "Untitled-2.code-workspace")
        assumeTrue(runCatching { Files.createSymbolicLink(planted.toPath(), outside.toPath()) }.isSuccess)

        trust.prepareOnIo(valid.path)
        trust.prepareOnIo(planted.path)

        assertTrue(trust.isTrusted(valid.path))
        assertFalse(trust.isTrusted(planted.path))
    }
}
