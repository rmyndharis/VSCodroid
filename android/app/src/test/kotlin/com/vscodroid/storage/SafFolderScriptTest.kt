package com.vscodroid.storage

import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * Folders made, moved and removed faster than the device follows: whatever the order in which the app hears of it, the
 * device ends up with what the folder shows, and each folder there with what the device alone holds in it.
 *
 * A row is what happens in the folder, what the device held before, and the steps, which [DeviceFolderScript] explains.
 * Where a folder is removed whose device copy holds what the app never read, the last column names where that stays.
 */
open class SafFolderScriptTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private var folder: DeviceFolderScript? = null

    @AfterEach
    fun tearDown() {
        folder?.close()
        unmockkAll()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `the device follows the folder`(what: String, held: String, script: String, kept: String?) {
        val folder = DeviceFolderScript(root.canonicalFile, pathIds, held.split(' ')).also { folder = it }

        assertTrue(folder.run(script), "$what: the watcher's thread never stood where the script stops it")

        folder.assertDeviceFollows(kept)
    }

    companion object {
        /** Two folders the app has read whole. */
        private const val READ = "repo/x lib/z k"

        /** The same two, each with what the device alone holds in it. */
        private const val UNREAD = "repo/x repo/.git/HEAD lib/z lib/.git/HEAD k"

        /** The same two, the first alone with what the device alone holds in it. */
        private const val ONE_UNREAD = "repo/x repo/.git/HEAD lib/z k"

        private fun row(what: String, held: String, script: String, kept: String? = null) =
            Arguments.of(what, held, script, kept)

        @JvmStatic
        fun rows() = listOf(
            // -- while the device makes a new folder --
            row(
                "a new folder is filled and renamed while the device makes it, and renamed back",
                ONE_UNREAD,
                "mkdir tmp; hold 1; hear; mv repo tmp/old; mv tmp t2; go; sent; mv t2 tmp; hear",
            ),
            row(
                "a folder is renamed and deleted, and another takes its name, while the device makes a new one",
                UNREAD,
                "mkdir tmp; hold 2; hear; mv tmp t2; mv repo t3; rmr t3; mv lib repo; go; sent",
                kept = "t3",
            ),
            row(
                "a folder takes the name of a file while the device takes the file in, heard of after",
                ONE_UNREAD,
                "write f v; hold 2; handle; rm f; mv repo f; go; hear; sent",
            ),
            row(
                "a folder takes the name of a file while the device takes the file in, heard of before",
                ONE_UNREAD,
                "write f v; hold 4; handle; rm f; mv repo f; hear; go; sent",
            ),
            row(
                "a folder takes the name of a file while the device takes the file in, and takes its own back",
                READ,
                "write f v; hold 1; handle; rm f; mv repo f; go; sent; mv f repo; hear; sent",
            ),
            row(
                "a file is removed while the device takes it in, and a folder made at its name is removed after it",
                READ,
                "write f v; hold 2; handle; rm f; mkdir f; go; sent; rmr f; hear; sent",
            ),

            // -- the names of folders go on while the app is behind --
            row(
                "a file is removed, and a folder made at its name is removed too",
                READ,
                "rm k; mkdir k; rmr k; hear; sent",
            ),
            row(
                "a folder is removed, and a file made at its name is removed too",
                READ,
                "rmr lib; write lib v; rm lib; hear; sent",
            ),
            row(
                "a folder is renamed and deleted, its new name is made again and its old one taken",
                UNREAD,
                "mv lib t1; rmr t1; hear; mkdir t1; hear; park; mv repo lib; unpark; sent",
                kept = "t1",
            ),
            row(
                "a folder is renamed and deleted, one with its number is made at its new name, and its old one is taken",
                UNREAD,
                "park; mv lib t1; rmr t1; remake t1; mv repo lib; hear; unpark; sent",
                kept = "t1",
            ),
            row(
                "a folder is renamed and deleted, and before the device is told, one with its number is made at its new name",
                UNREAD,
                "busy; mv lib t1; rmr t1; handle; remake t1; mv repo lib; hear; go; sent",
                kept = "t1",
            ),
            row(
                "a folder goes into another that is renamed twice, and into the new one at the name that had",
                UNREAD,
                "write lib/f1 w1; mv repo t1; mv t1 repo; hear; mv lib repo/in; mkdir tmp; mv repo lib; mv lib t1; " +
                    "mv tmp repo; hear; mv t1/in repo/in; hear; sent",
            ),
            row(
                "a folder moved into another moves on into a new one of that name",
                UNREAD,
                "mv lib repo/in; hear; mv repo lib; mkdir tmp; mv tmp repo; mv lib/in repo/in; hear; sent",
            ),
            row(
                "a folder goes into another and back, and into a new one at the other's name",
                UNREAD,
                "mv lib repo/in; mv repo/in lib; mv repo t1; mkdir repo; hear; mv lib repo/in; hear; sent",
            ),
            row(
                "a folder goes into the one that took its name, and takes the name back",
                UNREAD,
                "mv lib t1; mv repo lib; park; mv t1 lib/in; hear; mv lib tmp; mv tmp/in lib; hear; unpark; sent",
            ),
            row(
                "two folders and a new one go into each other under each other's names",
                UNREAD,
                "mv lib tmp; mv repo lib; park; mkdir repo; mv lib repo/in; mv repo tmp/in; mv tmp repo; hear; unpark; " +
                    "mv repo lib; hear; sent",
            ),
            row(
                "a new folder inside a moved one trades names with it",
                UNREAD,
                "busy; mv lib repo/in; mv repo/in t1; mv repo tmp; mkdir tmp/in; hear; park; mv tmp/in repo; mv tmp repo/in; " +
                    "hear; unpark; mv repo tmp; mv t1 repo; handle; go; sent",
            ),
            row(
                "three folders inside each other are turned inside out",
                UNREAD,
                "mkdir lib/in; mv lib repo/in; mv repo t1; hear; park; mv t1/in/in lib; mv t1/in lib/in; hear; " +
                    "mv lib repo; mv t1 lib; hear; unpark; sent",
            ),
            row(
                "a renamed folder is deleted while the app reads the folder again for what it lost word of",
                READ,
                "park; mv lib repo/in; mv repo/in tmp; lost; at 3; unpark; rmr tmp; on; mv repo lib; mkdir repo; " +
                    "mv lib tmp; hear; sent",
            ),
            row(
                "folders go into each other under each other's names while the app reads the folder again",
                UNREAD,
                "mkdir e; hear; sent; park; mv lib tmp; mv repo lib; lost; at 3; unpark; mkdir repo; mv lib repo/in; " +
                    "mv repo tmp/in; mv tmp repo; on 2; mv repo lib; on; hear; sent",
            ),

            // -- all heard before anything is sent --
            row(
                "a folder leaves the device folder, and comes back at the name of the one that took its own",
                UNREAD,
                "busy; mkdir n; handle; mv lib tmp; handle; mv tmp t1; handle; out t1 o1; handle; mv repo t1; handle; " +
                    "park; in o1 repo; go; sent; unpark; sent",
            ),
            row(
                "a folder moved into another leaves the device folder, and both its names are taken",
                "c/f d/g a/x k",
                "busy; mv c a/a; handle; mkdir a/n; handle; mv d c; handle; out a/a o1; handle; mv a/n a/a; handle; " +
                    "go; sent",
            ),
            row(
                "folders trade names while the app looks again at the ones it was not sure of",
                UNREAD,
                "busy; mkdir tmp; handle; mv repo tmp/in; mv tmp repo; mv repo/in tmp; handle; at 2; go; stand; " +
                    "mv lib t3; mv tmp lib; mkdir tmp; mv lib tmp/in; on 2; mv tmp t3/in; mv t3 tmp; mv tmp lib; on; " +
                    "hear; sent",
            ),

            // -- the app's process ends --
            row(
                "a new folder is filled, renamed and made again, and the process ends in the middle of sending it",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; mv repo tmp/old; mv tmp t2; mkdir tmp; hear; die rename; " +
                    "device k lib/z tmp/repo/x",
            ),
            row(
                "a folder moves out of another onto the name that one had, and the process ends between the two calls",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; mv repo tmp/old; hear; mv tmp t2; hear; go; settle; mv t2/old tmp; " +
                    "hold 1; hear; die rename; device k lib/z old/x t2/",
            ),
            row(
                "a folder moves up under another name, and the process ends between the two calls",
                "a/repo/x a/repo/.git/HEAD lib/z k",
                "mv a/repo r; hold 1; hear; die rename; device a/ k lib/z repo/x",
            ),
            row(
                "a new folder is moved under another name as it is made, and the process ends between the two calls of that move",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; mv tmp lib/in; mv lib tmp; hear; die rename; device k lib/tmp/ lib/z repo/x",
            ),
            row(
                "a new folder is moved as it is made, the folder it went into is renamed, and the process ends between two calls",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; mv tmp lib/in; hear; mv lib tmp; hear; mv tmp t2; hear; die rename; " +
                    "device k lib/tmp/ lib/z repo/x",
            ),
            row(
                "a new folder is moved out under another name while a folder has the name it leaves, " +
                    "and the process ends between the two calls of that move",
                ONE_UNREAD,
                "mkdir tmp; sent; busy; mv tmp lib/repo; hear; mv lib/repo t3; hear; mv repo r2; hear; hold rename; " +
                    "release; hear; again; hear; die; device busy k lib/t3/ lib/z repo/x",
            ),
            row(
                "a folder is moved twice as a save is held while a folder has the name it leaves, " +
                    "and the process ends between the two calls of the second move",
                "repo/x repo/.git/HEAD lib/z s/q k",
                "busy; mv lib s/repo; hear; mv s/repo t3; hear; mv repo r2; hear; hold rename; release; hear; again; " +
                    "hear; die; device busy k repo/x s/q s/t3/z",
            ),
            row(
                "a folder is back at its name when the one made there meanwhile is sent, and that one has a new name",
                UNREAD,
                "busy; mv lib t1; drop 99; mkdir lib; hear; handle; mv lib tmp; mv t1 lib; go; sent; lost; sent",
            ),
            row(
                "a new folder is deleted with what was moved into it and made again, and the process ends before the removal",
                READ,
                "mkdir tmp; hold 1; handle; mv repo tmp/old; hear; out tmp o1; hear; mkdir tmp; handle; hold rename; again; " +
                    "hear; die delete; device k lib/z tmp/old/x",
            ),
            row(
                "an empty folder is renamed and made again, and the process ends before the second is sent",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; mv tmp t2; mkdir tmp; hear; die create; device k lib/z repo/x t2/",
            ),
            row(
                "a new folder is deleted, made again and deleted, and the process ends before the last is sent",
                ONE_UNREAD,
                "mkdir tmp; hold create; hear; rmr tmp; mkdir tmp; go; settle; rmr tmp; hold 1; hear; die delete; " +
                    "device k lib/z repo/x tmp/",
            ),
            row(
                "a folder is deleted and made again unheard, renamed twice over, and the process ends",
                READ,
                "park; rmr lib; drop 99; mkdir lib; lost; at 3; unpark; write lib/z v2; on 2; mv lib t1; mkdir lib; " +
                    "mv lib t2; die",
            ),
            row(
                "a folder is deleted and made again unheard, and renamed, and the process ends",
                READ,
                "park; rmr lib; drop 99; mkdir lib; lost; at 3; unpark; write lib/z v2; on 2; mv lib t1; die",
            ),
            row(
                "a folder is deleted, and made again, renamed and made again unheard, and the process ends",
                READ,
                "park; rmr lib; drop 99; mkdir lib; lost; mv lib t1; mkdir lib; die",
            ),
            row(
                "a folder in another is deleted and made again unheard, both are renamed, and the process ends",
                "repo/x lib/z lib/q/w k",
                "park; rmr lib/q; drop 99; mkdir lib/q; lost; unpark; write lib/q/w v2; mv lib/q t1; mv lib t2; die",
            ),
        )
    }
}

/** The same rows on a provider whose document ids are paths, as external storage's are. */
class SafFolderScriptPathIdTest : SafFolderScriptTest() {
    override val pathIds = true
}
