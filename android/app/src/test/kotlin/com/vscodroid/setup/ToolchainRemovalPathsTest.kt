package com.vscodroid.setup

import android.content.Context
import android.content.res.AssetManager
import android.system.Os
import android.system.StructStat
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * A removal deletes what a record or a marker names, so what it names has to be what a toolchain may own.
 *
 * `toolchains.json` and the markers in `toolchain-installing/` are files a program running as the app can write,
 * and an install held their paths to a shape (`isToolchainPath`: under `usr/`, deep enough, one name for a
 * library) that a removal never asked. A marker that said `"installRoot": "usr"` was refused by an install and
 * taken as an instruction by the launch repair: `usr/` went at the next start, and with setup not stale nothing
 * wrote it back, so the server could not start. Damage, not escalation, and just as complete.
 *
 * The legitimate cases are built from the shapes the packs really write: Ruby with its libraries and library
 * links, Java 17, 21 and 25 with links into `usr/bin`, C/C++ with a tree of owned paths and no install root,
 * Codex, and the Go toolchain this app no longer offers. Every one of them still comes out whole. The hostile
 * ones are what the shape does not allow, what another toolchain owns, and what the base APK ships.
 */
class ToolchainRemovalPathsTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var assets: AssetManager
    private val managers = mutableListOf<ToolchainManager>()
    private val outcomes: MutableList<Triple<String, Int, ToolchainFailure?>> =
        Collections.synchronizedList(mutableListOf())

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        // Backed by the real filesystem, so a link is found and unlinked the way it is on a device.
        mockkStatic(Os::class)
        every { Os.lstat(any()) } answers {
            val path = Path.of(firstArg<String>())
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) throw java.io.FileNotFoundException(path.toString())
            mockk<StructStat>(relaxed = true)
        }

        assets = mockk(relaxed = true)
        // What the base APK ships in usr/lib: libffi, and Python's standard library.
        every { assets.list("usr/lib") } returns arrayOf("libffi.so", "libz.so.1", "python3.14")
        every { assets.list("usr/lib/python3.14") } returns arrayOf("os.py")
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(filesDir, "cache")
        every { context.assets } returns assets
        every { context.packageName } returns "com.vscodroid"

        File(filesDir, "home/.vscodroid").mkdirs()
        decoys()
    }

    @AfterEach
    fun tearDown() {
        val executors = managers.map { manager ->
            ToolchainManager::class.java.getDeclaredField("ioExecutor")
                .apply { isAccessible = true }.get(manager) as ExecutorService
        }
        try {
            executors.forEach { it.shutdown() }
            executors.forEach { it.awaitTermination(10, TimeUnit.SECONDS) }
        } finally {
            executors.forEach { it.shutdownNow() }
            unmockkAll()
        }
    }

    private fun manager() = ToolchainManager(context).also { managers.add(it) }.apply {
        onStateChange = { pack, status, _, why, _ -> outcomes.add(Triple(pack, status, why)) }
    }

    private fun file(rel: String, text: String = "x") = File(filesDir, rel).apply {
        parentFile?.mkdirs()
        writeText(text)
    }

    private fun exists(rel: String) = Files.exists(File(filesDir, rel).toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun link(rel: String, target: String) {
        File(filesDir, rel).parentFile?.mkdirs()
        Files.createSymbolicLink(File(filesDir, rel).toPath(), Path.of(target))
    }

    private fun record(body: String) = File(filesDir, "home/.vscodroid/toolchains.json").writeText(body)

    private fun recordNames(): List<String> {
        val array = JSONArray(File(filesDir, "home/.vscodroid/toolchains.json").readText())
        return (0 until array.length()).map { array.getJSONObject(it).getString("name") }
    }

    private fun uninstall(name: String, m: ToolchainManager = manager()) {
        ToolchainManager::class.java.getDeclaredMethod("uninstallSync", String::class.java)
            .apply { isAccessible = true }
            .invoke(m, name)
    }

    private fun reclaimInterrupted() {
        ToolchainManager::class.java.getDeclaredMethod("reclaimInterruptedInstallsSync")
            .apply { isAccessible = true }
            .invoke(manager())
    }

    private fun plantMarker(pack: String, body: String) =
        File(filesDir, "home/.vscodroid/toolchain-installing/$pack.json").apply {
            parentFile?.mkdirs()
            writeText(body)
        }

    /** What is not a toolchain's, anywhere a hostile path could reach. */
    private val decoyPaths = listOf(
        "usr/bin/node", "usr/lib/libffi.so", "usr/lib/python3.14/os.py", "home/keep/notes.txt", "home/.bashrc",
        "server/server.js",
    )

    private fun decoys() = decoyPaths.forEach { file(it) }

    private fun assertDecoysStand(what: String) {
        for (kept in decoyPaths) assertTrue(exists(kept), "$kept was deleted: $what")
    }

    // -- what a toolchain legitimately owns ------------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("shapeNames")
    fun `every legitimate toolchain is removed whole and nothing else with it`(index: Int) {
        val shape = shapes[index]
        shape.files.forEach { file(it) }
        shape.links.forEach { (rel, target) -> link(rel, File(filesDir, target).path) }
        val others = file("usr/lib/libother.so")
        record("[${shape.manifest}]")

        uninstall(shape.manifest.substringAfter("\"name\":\"").substringBefore("\""))

        for (gone in shape.files + shape.links.keys) assertFalse(exists(gone), "${shape.name}: $gone survived its own removal")
        assertDecoysStand("removing ${shape.name}")
        assertTrue(others.exists(), "${shape.name}: a library of nobody's in usr/lib went with it")
        assertEquals(emptyList<String>(), recordNames(), "${shape.name}: the record still names it")
        assertEquals(
            listOf(AssetPackStatus.NOT_INSTALLED to null),
            outcomes.map { it.second to it.third },
            "${shape.name}: the removal did not end as done",
        )
    }

    // -- what a record or a marker must not be able to delete ---------------------------------------------

    /** A manifest fragment for `evil`, each one a path a toolchain does not own. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            """"installRoot":"usr"""", """"installRoot":"home"""", """"installRoot":"usr/lib"""", """"installRoot":"server"""",
            """"installRoot":"usr/../home/keep"""", """"installRoot":"/data/data/x"""", """"installRoot":"usr/lib/python3.14/../../../home"""",
            """"binaries":["home/.bashrc","server/server.js","usr"]""", """"binaries":["usr/lib/python3.14/os.py"]""",
            """"libs":["../../home/keep/notes.txt","a/b",".."]""",
            """"symlinks":{"../../home/.bashrc":"usr/bin/node","a/b":"usr/bin/node"}""",
            """"libSymlinks":{"../../home/.bashrc":"libffi.so"}""",
            """"ownedPaths":["usr","home/keep","usr/lib","usr/share"]""",
        ],
    )
    fun `a record whose paths are not a toolchain's own deletes nothing`(fragment: String) {
        record("""[{"name":"evil",$fragment,"env":{}}]""")

        uninstall("evil")

        assertDecoysStand("a record naming `$fragment`")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """"installRoot":"usr"""", """"installRoot":"home"""", """"installRoot":"usr/lib/python3.14"""",
            """"binaries":["home/.bashrc","server/server.js"]""", """"libs":["../../home/.bashrc"]""",
        ],
    )
    fun `a marker the launch finds that names what a toolchain does not own deletes nothing`(fragment: String) {
        val marker = plantMarker("toolchain_evil", """{"name":"evil",$fragment,"env":{}}""")

        reclaimInterrupted()

        assertDecoysStand("a marker naming `$fragment`")
        assertFalse(marker.exists(), "the marker was kept, so the launch asks again every time")
    }

    /** What is refused is refused, and what is legitimate beside it in the same manifest is still taken. */
    @Test
    fun `the legitimate paths of a manifest are taken beside the refused ones`() {
        file("usr/opt/evil/bin/evil")
        file("usr/share/doc/evil/LICENSE")
        record(
            """[{"name":"evil","installRoot":"usr/opt/evil","binaries":["usr/opt/evil/bin/evil","home/.bashrc"],""" +
                """"ownedPaths":["usr/share/doc/evil","usr"],"env":{}}]""",
        )

        uninstall("evil")

        assertFalse(exists("usr/opt/evil"), "the legitimate install root was kept for the sake of a refused entry")
        assertFalse(exists("usr/share/doc/evil"))
        assertDecoysStand("a manifest that also named legitimate paths")
        assertEquals(emptyList<String>(), recordNames())
    }

    // -- what another toolchain owns, and what the base ships -----------------------------------------------

    @Test
    fun `a record cannot take the files of another installed toolchain`() {
        val ruby = shapes[0]
        val java = java(25)
        (ruby.files + java.files).forEach { file(it) }
        java.links.forEach { (rel, target) -> link(rel, File(filesDir, target).path) }
        record(
            "[${ruby.manifest},${java.manifest}," +
                """{"name":"evil","installRoot":"usr/lib/jvm/java-25-openjdk",""" +
                """"binaries":["usr/lib/jvm/java-25-openjdk/lib/modules","usr/lib/ruby/4.0.0/rubygems.rb"],""" +
                """"ownedPaths":["usr/include/ruby-4.0.0","usr/share/doc/openjdk-25","usr/share/doc"],"env":{}}]""",
        )

        uninstall("evil")

        for (kept in ruby.files + java.files + java.links.keys) assertTrue(exists(kept), "$kept belongs to an installed toolchain and went with `evil`")
        assertDecoysStand("a record that named another toolchain's trees")
        assertEquals(listOf("ruby", "java"), recordNames())
    }

    @Test
    fun `a marker cannot take the files of an installed toolchain either`() {
        val java = java(25)
        java.files.forEach { file(it) }
        record("[${java.manifest}]")
        plantMarker("toolchain_evil", """{"name":"evil","installRoot":"usr/lib/jvm/java-25-openjdk","env":{}}""")

        reclaimInterrupted()

        for (kept in java.files) assertTrue(exists(kept), "$kept was reclaimed from under an installed toolchain")
    }

    @Test
    fun `what the base APK ships is not a toolchain's to delete`() {
        record("""[{"name":"evil","installRoot":"usr/lib/python3.14","ownedPaths":["usr/lib/python3.14/os.py"],"env":{}}]""")

        uninstall("evil")

        assertTrue(exists("usr/lib/python3.14/os.py"), "Python's standard library went with a toolchain's record")
        assertDecoysStand("a record that named what the base ships")
    }

    // -- links ----------------------------------------------------------------------------------------------

    /** A leaf that is a link is unlinked, and what it points at is never followed. */
    @Test
    fun `an install root that is a link to elsewhere is unlinked and its target is left`() {
        link("usr/opt/evil", File(filesDir, "home/keep").path)
        record("""[{"name":"evil","installRoot":"usr/opt/evil","env":{}}]""")

        uninstall("evil")

        assertDecoysStand("an install root that was a link")
        assertTrue(exists("home/keep/notes.txt"))
    }

    @Test
    fun `a path behind a link in usr is refused and the link's target is left`() {
        link("usr/opt/evil", File(filesDir, "home/keep").path)
        record("""[{"name":"evil","binaries":["usr/opt/evil/notes.txt"],"env":{}}]""")
        val m = manager()

        uninstall("evil", m)

        assertDecoysStand("a path behind a link")
        assertEquals(listOf("evil"), recordNames(), "a removal that could not be done dropped its record")
        assertEquals(
            listOf(Triple("toolchain_evil", AssetPackStatus.UNKNOWN, ToolchainFailure.REMOVAL)), outcomes.toList(),
        )
    }

    // -- an install that replaces a record ------------------------------------------------------------------

    private fun stage(): File {
        val dir = File(filesDir, "stage").apply { mkdirs() }
        File(dir, "toolchain_demo.json").writeText(
            """{"name":"demo","installRoot":"usr/opt/demo","binaries":["usr/opt/demo/bin/demo"],"env":{}}""",
        )
        File(dir, "usr/opt/demo/bin/demo").apply { parentFile?.mkdirs(); writeText("payload") }
        return dir
    }

    /** The tree of the record an install replaces is deleted after it, and only when it is a toolchain's own. */
    @ParameterizedTest
    @ValueSource(strings = ["home", "usr", "usr/lib/python3.14", "usr/lib/jvm/java-25-openjdk"])
    fun `a reinstall does not delete a tree the replaced record had no right to`(oldRoot: String) {
        val java = java(25)
        java.files.forEach { file(it) }
        record("""[${java.manifest},{"name":"demo","installRoot":"$oldRoot","env":{}}]""")

        assertTrue(manager().installFromStaging("toolchain_demo", stage(), null))

        assertDecoysStand("a reinstall over a record whose root was `$oldRoot`")
        for (kept in java.files) assertTrue(exists(kept), "$kept was deleted as the superseded root")
        assertEquals(listOf("java", "demo"), recordNames())
    }

    /** The control: an old root that is the toolchain's own is still removed when the new one is elsewhere. */
    @Test
    fun `a reinstall still removes the root it replaced`() {
        file("usr/opt/demo-old/bin/demo")
        record("""[{"name":"demo","installRoot":"usr/opt/demo-old","binaries":["usr/opt/demo-old/bin/demo"],"env":{}}]""")

        assertTrue(manager().installFromStaging("toolchain_demo", stage(), null))

        assertFalse(exists("usr/opt/demo-old"), "the superseded tree was kept")
        assertTrue(exists("usr/opt/demo/bin/demo"))
    }

    // -- one rule for both halves ---------------------------------------------------------------------------

    @Test
    fun `the shape every path must have is one function that install and removal both ask`() {
        val ok = mapOf(
            ManifestPath.ROOT to listOf("usr/lib/ruby", "usr/lib/jvm/java-25-openjdk", "usr/libexec/codex"),
            ManifestPath.OWNED to listOf("usr/include/stdio.h", "usr/share/doc/ruby", "usr/lib/crtend_so.o"),
            ManifestPath.BINARY to listOf("usr/bin/ruby", "usr/lib/go/bin/go"),
            ManifestPath.LIB to listOf("libruby.so", "libxml2.so.16"),
            ManifestPath.LINK to listOf("java", "clang++"),
            ManifestPath.LINK_TARGET to listOf("usr/lib/jvm/java-25-openjdk/bin/java", "usr/bin/clang-21"),
            ManifestPath.LIB_LINK to listOf("libruby.so.4.0"),
            ManifestPath.LIB_LINK_TARGET to listOf("libruby.so"),
        )
        val bad = mapOf(
            ManifestPath.ROOT to listOf("", "usr", "usr/lib", "home", "/usr/lib/x", "usr/lib/../x", "usr/lib//x", "usr/lib/x/"),
            ManifestPath.OWNED to listOf("", "usr", "usr/lib", "home/keep/x", "usr/./lib/x"),
            ManifestPath.BINARY to listOf("", "usr", "bin/ruby", "home/.bashrc", "usr/../home/x", "/usr/bin/x", "usr//bin/x"),
            ManifestPath.LIB to listOf("", ".", "..", "a/b", "a\\b"),
            ManifestPath.LINK to listOf("", "..", "a/b"),
            ManifestPath.LINK_TARGET to listOf("", "bin/x", "../usr/bin/x", "/usr/bin/x"),
            ManifestPath.LIB_LINK to listOf("", "a/b"),
            ManifestPath.LIB_LINK_TARGET to listOf("", "../x", "a//b", "/x"),
        )
        for ((kind, values) in ok) for (v in values) assertTrue(isToolchainPath(kind, v), "$kind: `$v` is a path a toolchain owns")
        for ((kind, values) in bad) for (v in values) assertFalse(isToolchainPath(kind, v), "$kind: `$v` is not")
    }

    @Test
    fun `an install refuses the manifest that a removal would have refused part of`() {
        for (fragment in listOf(""""installRoot":"usr"""", """"binaries":["home/.bashrc"]""", """"libs":["a/b"]""")) {
            outcomes.clear()
            val stageDir = File(filesDir, "stage-${fragment.hashCode()}").apply { mkdirs() }
            File(stageDir, "toolchain_demo.json").writeText("""{"name":"demo",$fragment,"env":{}}""")
            File(stageDir, "usr/bin").mkdirs()

            manager().installFromStaging("toolchain_demo", stageDir, null)

            assertEquals(
                listOf(ToolchainFailure.CORRUPT), outcomes.mapNotNull { it.third },
                "the install accepted a manifest naming `$fragment`",
            )
        }
    }

    companion object {
        class Shape(val name: String, val manifest: String, val files: List<String>, val links: Map<String, String> = emptyMap())

        fun java(version: Int): Shape {
            val root = "usr/lib/jvm/java-$version-openjdk"
            return Shape(
                "java $version",
                """{"name":"java","installRoot":"$root","binaries":["$root/bin/java","$root/bin/javac"],""" +
                    """"symlinks":{"java":"$root/bin/java","javac":"$root/bin/javac"},"libs":["libandroid-shmem.so"],""" +
                    """"ownedPaths":["usr/share/doc/openjdk-$version","usr/share/doc/libandroid-shmem"],"env":{},"pathDirs":["$root/bin"]}""",
                listOf(
                    "$root/bin/java", "$root/bin/javac", "$root/lib/modules", "usr/lib/libandroid-shmem.so",
                    "usr/share/doc/openjdk-$version/LICENSE", "usr/share/doc/libandroid-shmem/LICENSE",
                ),
                mapOf("usr/bin/java" to "$root/bin/java", "usr/bin/javac" to "$root/bin/javac"),
            )
        }

        val shapes = listOf(
            Shape(
                "ruby",
                """{"name":"ruby","installRoot":"usr/lib/ruby","binaries":["usr/bin/ruby","usr/bin/gem"],""" +
                    """"ownedPaths":["usr/include/ruby-4.0.0","usr/share/doc/ruby"],"libs":["libruby.so","libgmp.so"],""" +
                    """"libSymlinks":{"libruby.so.4.0":"libruby.so"},"env":{},"pathDirs":["usr/bin"],""" +
                    """"scriptWrappers":{"interpreter":"ruby","scripts":{"gem":"usr/bin/gem"}}}""",
                listOf(
                    "usr/bin/ruby", "usr/bin/gem", "usr/lib/ruby/4.0.0/rubygems.rb", "usr/include/ruby-4.0.0/ruby.h",
                    "usr/share/doc/ruby/LICENSE", "usr/lib/libruby.so", "usr/lib/libgmp.so",
                ),
                mapOf("usr/lib/libruby.so.4.0" to "libruby.so"),
            ),
            java(17), java(21), java(25),
            Shape(
                "cpp",
                """{"name":"cpp","preloadOnly":true,"binaries":["usr/bin/clang-21","usr/bin/lld"],""" +
                    """"symlinks":{"clang":"usr/bin/clang-21","cc":"usr/bin/clang-21"},"libs":["libLLVM.so"],"env":{},""" +
                    """"ownedPaths":["usr/lib/clang","usr/lib/crtbegin_so.o","usr/include/stdio.h","usr/include/c++","usr/share/doc/libllvm"]}""",
                listOf(
                    "usr/bin/clang-21", "usr/bin/lld", "usr/lib/libLLVM.so", "usr/lib/clang/21/include/stddef.h",
                    "usr/lib/crtbegin_so.o", "usr/include/stdio.h", "usr/include/c++/v1/vector", "usr/share/doc/libllvm/LICENSE.TXT",
                ),
                mapOf("usr/bin/clang" to "usr/bin/clang-21", "usr/bin/cc" to "usr/bin/clang-21"),
            ),
            Shape(
                "codex",
                """{"name":"codex","installRoot":"usr/libexec/codex","binaries":["usr/libexec/codex/lib/codex"],"env":{},""" +
                    """"ownedPaths":["usr/share/doc/codex"]}""",
                listOf("usr/libexec/codex/lib/codex", "usr/libexec/codex/lib/codex-helper", "usr/share/doc/codex/LICENSE"),
            ),
            Shape(
                "go, withdrawn in 1.1.0",
                """{"name":"go","installRoot":"usr/lib/go","binaries":["usr/lib/go/bin/go","usr/lib/go/bin/gofmt"],""" +
                    """"symlinks":{"go":"usr/lib/go/bin/go","gofmt":"usr/lib/go/bin/gofmt"},"env":{},"pathDirs":["usr/lib/go/bin"],"libs":[]}""",
                listOf("usr/lib/go/bin/go", "usr/lib/go/bin/gofmt", "usr/lib/go/src/fmt/print.go"),
                mapOf("usr/bin/go" to "usr/lib/go/bin/go", "usr/bin/gofmt" to "usr/lib/go/bin/gofmt"),
            ),
        )

        @JvmStatic
        fun shapeNames(): List<Int> = shapes.indices.toList()
    }
}
