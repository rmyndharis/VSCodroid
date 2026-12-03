package com.vscodroid

import android.net.Uri
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import com.vscodroid.webview.WorkspaceTrust
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What a device folder the person picked goes through before anything of it is taken.
 *
 * `openSafFolder` claims the copy, takes the persistent grant, copies the folder and starts its watcher as
 * its first acts, none of which can be taken back by a refusal, so the question has to come before it.
 * The two functions that do the work are stand-ins that write down what they were asked, and the one under
 * test, `chooseSafFolder` (the work `handleSafFolderSelected` launches), runs for real over a real record of
 * trusted folders.
 */
class SafFolderQuestionTest {

    @TempDir
    lateinit var temp: File

    private lateinit var activity: MainActivity
    private lateinit var trust: WorkspaceTrust
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var copy: File
    private val uri = mockk<Uri>()
    private val opened = mutableListOf<Boolean>()
    private val asked = mutableListOf<List<Any?>>()

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        val base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        copy = File(copies, "0123456789ab")
        trust = WorkspaceTrust(InMemoryPreferences(), { projects.path }, { copies.path })
        val storage = mockk<SafStorageManager>()
        every { storage.getMirrorDir(uri) } returns copy
        every { uri.lastPathSegment } returns "primary:Documents/Work"
        activity = mockk(relaxed = true)
        every { activity.safManager } returns storage
        every { activity.workspaceTrust } returns trust
        mockkStatic("com.vscodroid.MainActivitySafCoordinatorKt")
        mockkStatic("com.vscodroid.MainActivityWorkspaceTrustKt")
        // The receiver is the first argument of an extension function that is stubbed this way, so the
        // arguments are told apart by their type and not by their place.
        every { activity.openSafFolder(any(), any(), any()) } answers { opened += args.filterIsInstance<Boolean>() }
        every { activity.askAboutDeviceFolder(any(), any(), any()) } answers { asked.add(args.toList()) }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `a device folder that is not trusted is asked about before anything of it is opened`() {
        runBlocking { activity.chooseSafFolder(uri) }

        assertEquals(emptyList<Boolean>(), opened, "the copy was claimed, granted and synced before the question")
        assertEquals(1, asked.size)
        val strings = asked.single().filterIsInstance<String>()
        assertEquals(listOf(copy.path, "Work"), strings, "the question names the copy it is about, and the folder as the picker shows it")
        val open = asked.single().filterIsInstance<Function0<*>>().single()

        // The yes of the dialog runs this, after it has recorded the trust.
        open.invoke()
        assertEquals(listOf(true), opened, "a yes opens the folder and navigates to it")
    }

    @Test
    fun `a device folder that was trusted opens at once`() {
        trust.trust(copy.path)

        runBlocking { activity.chooseSafFolder(uri) }

        assertEquals(listOf(true), opened)
        assertEquals(0, asked.size, "a folder the person said yes to was asked about again")
    }

    @Test
    fun `a copy the earlier release had is opened without a question after the update`() {
        check(copy.mkdirs())
        assertNotNull(copy.list())
        trust.seedOnce()

        runBlocking { activity.chooseSafFolder(uri) }

        assertEquals(listOf(true), opened)
        assertEquals(0, asked.size, "an update asked about a device folder the person was already working in")
    }

    @Test
    fun `a device folder that is picked again after a no is asked about again`() {
        runBlocking { activity.chooseSafFolder(uri) }
        runBlocking { activity.chooseSafFolder(uri) }

        assertEquals(2, asked.size, "a no is not remembered")
        assertEquals(emptyList<Boolean>(), opened)
    }
}
