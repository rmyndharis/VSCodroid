package com.vscodroid.bridge

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WorkspaceResourceBridgeTest {
    @AfterEach fun tearDown() = unmockkAll()

    @Test
    fun onlyCurrentAuthenticatedPublicationsReplaceTheCompleteRootSet() {
        AuthTabWindow.beginPage()
        val generation = AuthTabWindow.pageGeneration()
        val security = mockk<SecurityManager>()
        every { security.validateToken(any()) } answers { firstArg<String>() == "session" }
        val seen = mutableListOf<List<String>>()
        val bridge = AndroidBridge(mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {},
            onWorkspaceRoots = { _, roots -> seen += roots; true })
        assertFalse(bridge.publishWorkspaceRoots("wrong", generation, "[\"/project\"]"))
        assertFalse(bridge.publishWorkspaceRoots("session", generation - 1, "[\"/project\"]"))
        assertFalse(bridge.publishWorkspaceRoots("session", generation, "[\"relative\"]"))
        assertFalse(bridge.publishWorkspaceRoots("session", generation, "[1]"))
        assertTrue(bridge.publishWorkspaceRoots("session", generation, "[\"/project\"]"))
        assertTrue(bridge.publishWorkspaceRoots("session", generation, "[]"))
        assertEquals(listOf(listOf("/project"), emptyList<String>()), seen)
    }

    @Test
    fun foldersJoinAnOpenWorkspaceInPlaceOnlyWhenEveryOneIsTrusted() {
        val security = mockk<SecurityManager>()
        every { security.validateToken(any()) } answers { firstArg<String>() == "session" }
        val asked = mutableListOf<String>()
        val bridge = AndroidBridge(mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {},
            folderIsTrusted = { path -> asked += path; path.startsWith("/trusted/") })
        assertTrue(bridge.workspaceFoldersTrusted("session", "[\"/trusted/a\", \"/trusted/b\"]"))
        assertFalse(bridge.workspaceFoldersTrusted("session", "[\"/trusted/a\", \"/elsewhere\"]"))
        assertEquals(listOf("/trusted/a", "/trusted/b", "/trusted/a", "/elsewhere"), asked)
        asked.clear()
        assertFalse(bridge.workspaceFoldersTrusted("wrong", "[\"/trusted/a\"]"), "a page without the token was answered")
        assertFalse(bridge.workspaceFoldersTrusted("session", "[\"memfs:/trusted/a\"]"), "a folder that is not a path joined in place")
        assertFalse(bridge.workspaceFoldersTrusted("session", "[1]"))
        assertFalse(bridge.workspaceFoldersTrusted("session", "not json"))
        assertFalse(bridge.workspaceFoldersTrusted("session", "[\"" + "/x".repeat(140000) + "\"]"), "an unbounded list was read")
        assertEquals(emptyList<String>(), asked, "a refused question still asked the record")

        val unwired = AndroidBridge(mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {})
        assertFalse(unwired.workspaceFoldersTrusted("session", "[\"/trusted/a\"]"), "a bridge nobody told about trust trusted a folder")
    }

    @Test
    fun aFileIsAskedAboutOnlyByAPageThatHoldsTheTokenAndNamesAPath() {
        val security = mockk<SecurityManager>()
        every { security.validateToken(any()) } answers { firstArg<String>() == "session" }
        val asked = mutableListOf<String>()
        val bridge = AndroidBridge(mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {},
            fileIsTrusted = { path -> path.startsWith("/trusted/") }, onAskAboutFile = { path -> asked += path })
        assertTrue(bridge.fileOpensWithoutQuestion("session", "/trusted/a.ts"))
        assertFalse(bridge.fileOpensWithoutQuestion("session", "/elsewhere/a.ts"))
        assertFalse(bridge.fileOpensWithoutQuestion("wrong", "/trusted/a.ts"), "a page without the token was answered")
        assertFalse(bridge.fileOpensWithoutQuestion("session", "trusted/a.ts"))

        assertTrue(bridge.askAboutFile("session", "/elsewhere/a.ts"))
        assertFalse(bridge.askAboutFile("wrong", "/elsewhere/b.ts"), "the page would wait for a question nobody asks")
        assertFalse(bridge.askAboutFile("session", "b.ts"))
        assertEquals(listOf("/elsewhere/a.ts"), asked)

        val unwired = AndroidBridge(mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {})
        assertFalse(unwired.fileOpensWithoutQuestion("session", "/trusted/a.ts"), "a bridge nobody told about trust trusted a file")
    }
}
