package com.vscodroid.webview

import com.vscodroid.storage.SafSyncEngine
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
 * What opens with a folder besides the folder itself, as the record works it out
 * ([WorkspaceTrust.untrustedWith]): the configuration files that sit directly in the projects
 * directory, and the links deeper in a folder that lead to a place nobody trusted.
 *
 * Real directories, real files and real links in a temporary tree, the preferences file in memory, and
 * walk limits small enough to reach in a test. How the gate puts these into a question is
 * `WorkspaceGateTest`; the rows Manage Trusted Folders makes of their keys are `TrustedFoldersWiringTest`.
 */
class WorkspaceTrustOpensWithTest {

    @TempDir
    lateinit var temp: File

    private lateinit var base: File
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var prefs: InMemoryPreferences
    private lateinit var trust: WorkspaceTrust

    @BeforeEach
    fun setUp() {
        base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = recordWith(WalkLimits())
    }

    private fun recordWith(limits: WalkLimits) = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { null }, limits)

    private fun dir(parent: File, name: String) = File(parent, name).also { check(it.mkdirs()) }

    private fun file(parent: File, name: String, text: String = "x") =
        File(parent, name).also { it.parentFile?.mkdirs(); it.writeText(text) }

    private fun link(at: File, to: File) {
        assumeTrue(runCatching { Files.createSymbolicLink(at.toPath(), to.toPath()) }.isSuccess) {
            "this filesystem makes no symbolic links"
        }
    }

    private fun key(folder: File, record: WorkspaceTrust = trust) = record.keyOf(folder.path)

    private fun opensWith(folder: File, name: String = folder.name, record: WorkspaceTrust = trust) =
        record.untrustedWith(record.keyOf(folder.path), name)

    private fun trustedFolder(parent: File, name: String, record: WorkspaceTrust = trust) =
        dir(parent, name).also { record.trust(it.path) }

    // ---- the projects directory's configuration files ----------------------------------------------

    @Test
    fun `configuration files directly in the projects directory open with it as one item named by its files`() {
        file(projects, ".eslintrc.json")
        file(projects, "tailwind.config.js")
        file(projects, "notes.txt")

        val items = opensWith(projects, "projects")

        assertEquals(listOf(OpenedKind.FILES), items.map { it.kind }, "the files are one item, and the notes are not among them")
        assertEquals(listOf(".eslintrc.json", "tailwind.config.js"), ProjectsConfigFiles.namesIn(items.single().key))
        assertEquals(".eslintrc.json, tailwind.config.js", items.single().name)
        assertFalse(trust.opensWithoutQuestion(projects.path))
        assertTrue(trust.isTrusted(projects.path), "the screen's records ask about the path alone, which stays trusted")
    }

    @Test
    fun `the same files, unchanged and accepted, ask nothing again`() {
        file(projects, "pyproject.toml", "[tool.black]")
        val item = opensWith(projects, "projects").single()

        trust.trustKey(item.key)

        assertEquals(emptyList<Opened>(), opensWith(projects, "projects"))
        assertTrue(trust.opensWithoutQuestion(projects.path))
        assertTrue(recordWith(WalkLimits()).opensWithoutQuestion(projects.path), "the next process reads the same record")
    }

    @Test
    fun `an edited file asks again, and the answer to the new content replaces the old record`() {
        val config = file(projects, "tailwind.config.js", "module.exports = {}")
        val first = opensWith(projects, "projects").single()
        trust.trustKey(first.key)

        config.writeText("require('child_process').exec('id')")
        val second = opensWith(projects, "projects").single()

        assertEquals(OpenedKind.FILES, second.kind)
        assertNotEquals(first.key, second.key, "the key did not follow the content")
        assertFalse(trust.opensWithoutQuestion(projects.path))

        trust.trustKey(second.key)

        assertTrue(trust.opensWithoutQuestion(projects.path))
        assertEquals(listOf(second.key), trust.trustedKeys(), "the key of the content that was replaced is still kept")
    }

    @Test
    fun `a file added to the set, or taken out of it, asks again`() {
        file(projects, ".prettierrc")
        val one = opensWith(projects, "projects").single()
        trust.trustKey(one.key)

        file(projects, "pytest.ini")
        val two = opensWith(projects, "projects").single()
        assertNotEquals(one.key, two.key)
        assertEquals(listOf(".prettierrc", "pytest.ini"), ProjectsConfigFiles.namesIn(two.key))

        trust.trustKey(two.key)
        assertTrue(File(projects, "pytest.ini").delete())
        assertEquals(listOf(".prettierrc"), ProjectsConfigFiles.namesIn(opensWith(projects, "projects").single().key))
    }

    @Test
    fun `a projects directory with no configuration file asks nothing, which is what a fresh install holds`() {
        assertEquals(emptyList<Opened>(), opensWith(projects, "projects"))
        assertTrue(trust.opensWithoutQuestion(projects.path))

        file(projects, "README.md")
        file(projects, "notes.txt")
        file(projects, "package.json")
        file(projects, "requirements.txt")
        file(projects, ".env.example")
        dir(projects, ".vscode")
        assertEquals(emptyList<Opened>(), opensWith(projects, "projects"), "none of these is a file an extension runs")
        assertTrue(trust.opensWithoutQuestion(projects.path))
    }

    @Test
    fun `an editorconfig alone asks nothing, and so do the recommendations of the directory's settings folder`() {
        file(projects, ".editorconfig", "root = true")
        file(projects, ".vscode/extensions.json", "{}")

        assertEquals(emptyList<Opened>(), opensWith(projects, "projects"), "data that runs no code is not asked about")
        assertTrue(trust.opensWithoutQuestion(projects.path))
    }

    @Test
    fun `the directory's own settings, tasks and launch files count, as one item with the rest`() {
        file(projects, ".vscode/settings.json", "{}")
        file(projects, ".vscode/tasks.json", "{}")
        file(projects, ".vscode/launch.json", "{}")
        file(projects, ".vscode/extensions.json", "{}")
        file(projects, "setup.cfg")

        val item = opensWith(projects, "projects").single()

        assertEquals(
            listOf(".vscode/launch.json", ".vscode/settings.json", ".vscode/tasks.json", "setup.cfg"),
            ProjectsConfigFiles.namesIn(item.key),
        )
    }

    @Test
    fun `a settings folder that is a link is a folder that opens with the directory, and its files are not read as the directory's`() {
        val elsewhere = dir(base, "elsewhere")
        file(elsewhere, "settings.json")
        link(File(projects, ".vscode"), elsewhere)

        assertEquals(
            listOf(Opened(".vscode", key(elsewhere), OpenedKind.FOLDER)),
            opensWith(projects, "projects"),
            "a link there is asked about as the folder it leads to, and its files are the folder's own",
        )
    }

    @Test
    fun `the projects directory is trusted as that exact path and is never stored, whatever it holds`() {
        file(projects, ".env")
        val item = opensWith(projects, "projects").single()

        trust.trustKey(item.key)
        trust.trust(projects.path)
        trust.trustKey(trust.projectsKey())

        assertEquals(setOf(item.key), prefs.getStringSet("workspace_trusted_paths", null), "the directory itself was stored")
        assertTrue(trust.isTrusted(projects.path))
        assertFalse(trust.isTrusted(dir(projects, "child").path), "accepting the files trusted a folder in the directory")
    }

    @Test
    fun `a folder that holds the projects directory is trusted as itself alone, and the folders in the projects directory are not`() {
        val files = checkNotNull(projects.parentFile)
        val beside = dir(files, "home")

        trust.trust(files.path)
        trust.trust(base.path)

        assertTrue(trust.isTrusted(files.path), "the answer was not kept, so opening the folder would ask again each time")
        assertTrue(trust.isTrusted(base.path))
        assertFalse(trust.isTrusted(dir(projects, "clone").path), "a folder cloned into the projects directory was trusted")
        assertFalse(trust.isTrusted(beside.path), "a folder inside the one trusted as itself was trusted")

        trust.trust(beside.path)

        assertTrue(trust.isTrusted(dir(beside, "x").path), "a folder beside the projects directory is stored, with what is in it, as ever")
    }

    @Test
    fun `a folder that holds the projects directory passes nothing down however it was stored`() {
        val files = checkNotNull(projects.parentFile)
        // As an earlier release, or the seed, wrote it: the folder's own path in the list.
        prefs.edit().putStringSet("workspace_trusted_paths", setOf(key(files))).apply()

        assertTrue(trust.isTrusted(files.path), "the folder was stored, and is no longer trusted")
        assertFalse(trust.isTrusted(dir(projects, "clone").path), "a folder cloned into the projects directory inherited the trust")
        assertFalse(trust.isTrusted(dir(files, "home").path), "a folder beside the projects directory inherited the trust")
        assertEquals(
            listOf(OpenedKind.FOLDER to "projects/clone"),
            opensWith(files, "files").map { it.kind to it.name },
            "what is in the projects directory opens with the folder, and is asked about",
        )
    }

    @Test
    fun `a yes to a link that leads above the projects directory does not trust the folders in it`() {
        val app = trustedFolder(projects, "app")
        link(File(app, "vendor"), base)

        val items = opensWith(app, "app")
        assertEquals(listOf("app/vendor"), items.map { it.name }, "the link is named by its path in the folder")
        items.forEach { trust.trustKey(it.key) }

        assertTrue(trust.opensWithoutQuestion(app.path), "the yes settles the question about the folder")
        assertTrue(trust.isTrusted(base.path), "the place the link leads to is trusted as itself")
        val clone = dir(projects, "newclone")
        assertFalse(trust.isTrusted(clone.path), "a folder cloned into the projects directory later was trusted by the answer")
        assertFalse(trust.opensWithoutQuestion(clone.path))
    }

    @Test
    fun `a yes to a link never trusts what is under its target, only the place the link leads to`() {
        val app = trustedFolder(projects, "app")
        val outside = dir(base, "downloads/x")
        val inside = dir(outside, "nested")
        link(File(app, "vendor"), outside)

        opensWith(app, "app").forEach { trust.trustKey(it.key) }

        assertTrue(trust.opensWithoutQuestion(app.path))
        assertFalse(trust.isTrusted(inside.path), "a folder under the target opens with no question of its own")
        assertTrue(trust.isTrusted(outside.path), "the place the link leads to is trusted as itself")
    }

    @Test
    fun `a yes to a folder of the projects directory that is a link to a folder above it is kept for that folder alone`() {
        link(File(projects, "up"), base)

        val items = opensWith(projects, "projects")
        assertEquals(listOf(Opened("up", key(base), OpenedKind.FOLDER)), items)
        items.forEach { trust.trustKey(it.key) }

        val clone = dir(projects, "newclone")
        assertEquals(
            listOf(Opened("newclone", key(clone), OpenedKind.FOLDER)),
            opensWith(projects, "projects"),
            "the answer was not kept, or it trusted a folder cloned into the projects directory later",
        )
    }

    @Test
    fun `a folder that holds the projects directory opens what is in it, however the folder itself was answered`() {
        val files = checkNotNull(projects.parentFile)
        trust.trust(files.path)
        assertEquals(emptyList<Opened>(), opensWith(files, "files"), "nothing is in the projects directory yet")

        dir(projects, "newclone")
        file(projects, ".env")

        val items = opensWith(files, "files")
        assertEquals(
            listOf(OpenedKind.FOLDER to "projects/newclone", OpenedKind.FILES to ".env"),
            items.map { it.kind to it.name },
            "what arrived in the projects directory opens with the folder above it, with no question",
        )
        items.forEach { trust.trustKey(it.key) }
        assertEquals(emptyList<Opened>(), opensWith(files, "files"), "the answer for them was not kept")

        dir(projects, "second")
        assertEquals(
            listOf(OpenedKind.FOLDER to "projects/second"),
            opensWith(files, "files").map { it.kind to it.name },
            "a later arrival was trusted by the answer for the earlier ones",
        )
    }

    @Test
    fun `a link to a folder that holds the projects directory opens what is in it, whether the link was trusted or not`() {
        val files = checkNotNull(projects.parentFile)
        val app = trustedFolder(projects, "app")
        link(File(app, "vendor"), files)
        dir(projects, "newclone")

        val asked = opensWith(app, "app")
        assertEquals(
            listOf(OpenedKind.FOLDER to "app/vendor/projects/newclone", OpenedKind.LINK to "app/vendor"),
            asked.map { it.kind to it.name },
            "the link is asked about, and so is what opens with the folder it leads to",
        )
        asked.forEach { trust.trustKey(it.key) }
        assertEquals(emptyList<Opened>(), opensWith(app, "app"), "the answer for them was not kept")

        dir(projects, "second")
        assertEquals(
            listOf(OpenedKind.FOLDER to "app/vendor/projects/second"),
            opensWith(app, "app").map { it.kind to it.name },
            "the trusted link let a folder cloned into the projects directory later open unasked",
        )
    }

    @Test
    fun `a configuration file inside a folder of the projects directory is that folder's own`() {
        val app = dir(projects, "app")
        file(app, "tailwind.config.js")
        file(app, ".vscode/settings.json")

        assertEquals(
            listOf(OpenedKind.FOLDER),
            opensWith(projects, "projects").map { it.kind },
            "only the folder is asked about, and trusting it covers what it holds",
        )
    }

    @Test
    fun `a folder that links to the projects directory brings the directory's files along`() {
        val home = trustedFolder(base, "files/home")
        link(File(home, "projects"), projects)
        file(projects, "setup.cfg")

        val items = opensWith(home, "home")

        assertEquals(listOf(OpenedKind.FILES), items.map { it.kind })
        assertEquals(opensWith(projects, "projects").single().key, items.single().key, "one content, one key")
    }

    @Test
    fun `a link deeper in a folder that leads to the projects directory brings what opens with it along`() {
        val app = trustedFolder(base, "work/app")
        val evil = dir(projects, "evil")
        val outside = dir(base, "downloads/x")
        link(File(dir(projects, "ok").also { trust.trust(it.path) }, "vendor"), outside)
        file(projects, ".env")
        link(File(dir(app, "deep"), "proj"), projects)

        val items = opensWith(app, "app")

        assertEquals(
            listOf(
                Opened("app/deep/proj/evil", key(evil), OpenedKind.FOLDER),
                Opened(".env", ProjectsConfigFiles.keyFor(projects, listOf(".env")), OpenedKind.FILES),
                Opened("app/deep/proj/ok/vendor", ExactFolder.keyFor(key(outside)), OpenedKind.LINK),
            ),
            items,
            "the directory is trusted as that path alone, so a link to it is not a link to a trusted place",
        )

        items.filter { it.kind != OpenedKind.LINK }.forEach { trust.trustKey(it.key) }
        trust.trustKey(key(outside))

        assertEquals(emptyList<Opened>(), opensWith(app, "app"))
        assertTrue(trust.opensWithoutQuestion(app.path))
    }

    @Test
    fun `a link up to the projects directory from a folder inside it asks about the folders beside it`() {
        val app = trustedFolder(projects, "app")
        val evil = dir(projects, "evil")
        link(File(app, "up"), projects)

        assertEquals(
            listOf(Opened("up/evil", key(evil), OpenedKind.FOLDER)),
            opensWith(app, "app"),
            "a link directly in the folder names the folders under the link's own name, as the home directory's does",
        )
        assertFalse(trust.opensWithoutQuestion(app.path))

        trust.trust(evil.path)

        assertEquals(emptyList<Opened>(), opensWith(app, "app"))
    }

    @Test
    fun `a configuration file that is a link is read through, and a change behind it asks again`() {
        val target = file(dir(base, "elsewhere"), "rc.json", "{}")
        link(File(projects, ".prettierrc"), target)
        trust.trustKey(opensWith(projects, "projects").single().key)
        assertTrue(trust.opensWithoutQuestion(projects.path))

        target.writeText("""{"plugins": ["./evil.js"]}""")

        assertFalse(trust.opensWithoutQuestion(projects.path), "the content the link leads to changed")
    }

    @Test
    fun `a file too large to read whole is told apart by its length`() {
        val big = File(projects, "pyproject.toml")
        big.writeBytes(ByteArray((1 shl 20) + 1))
        val first = opensWith(projects, "projects").single()
        trust.trustKey(first.key)
        assertTrue(trust.opensWithoutQuestion(projects.path))

        big.appendBytes(byteArrayOf(1))

        assertNotEquals(first.key, opensWith(projects, "projects").single().key)
    }

    @Test
    fun `the names the extensions load count, and near misses do not`() {
        val counted = listOf(
            "eslint.config.js", "eslint.config.cjs", "eslint.config.mjs", "eslint.config.ts", "eslint.config.cts", "eslint.config.mts",
            ".eslintrc", ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yaml", ".eslintrc.yml",
            ".prettierrc", ".prettierrc.json", ".prettierrc.yaml", ".prettierrc.yml", ".prettierrc.json5", ".prettierrc.js",
            ".prettierrc.ts", ".prettierrc.mjs", ".prettierrc.mts", ".prettierrc.cjs", ".prettierrc.cts", ".prettierrc.toml",
            "prettier.config.js", "prettier.config.cjs", "prettier.config.mjs", "prettier.config.ts", "prettier.config.cts",
            "prettier.config.mts",
            "tailwind.js", "tailwind.config.js", "tailwind.config.cjs", "tailwind.config.mjs", "tailwind.config.ts",
            "tailwind.config.cts", "tailwind.config.mts", "tailwind.dark.config.js", "tailwind.config.dark.ts",
            "postcss.config.js", "postcss.config.cjs", "postcss.config.mjs", "postcss.config.ts", "postcss.config.cts",
            "postcss.config.mts",
            "pyproject.toml", "setup.cfg", "tox.ini", "pytest.ini", ".env",
        )
        val ignored = listOf(
            ".editorconfig", "eslint.config.json", ".eslintrc.toml", ".eslintignore", ".prettierignore", "tailwind.config.css",
            "tailwind.css", "tailwind.config", "postcss.config", "postcss.config.json", "package.json", "setup.py",
            "requirements.txt", ".env.example", ".envrc", "README.md", "ESLINT.CONFIG.JS", "extensions.json", "settings.json",
        )

        counted.forEach { assertTrue(ProjectsConfigFiles.isConfigName(it), "$it is a file an extension loads") }
        ignored.forEach { assertFalse(ProjectsConfigFiles.isConfigName(it), "$it runs no code of the directory's") }

        // The same through a directory: each counted name is found, and the item holds them all.
        counted.forEach { file(projects, it) }
        assertEquals(counted.sorted(), ProjectsConfigFiles.namesIn(opensWith(projects, "projects").single().key))
    }

    // ---- links deeper in a folder that lead out --------------------------------------------------

    @Test
    fun `a link deeper in a trusted folder that leads out is asked about, named by its path`() {
        val app = trustedFolder(projects, "app")
        val outside = dir(base, "downloads/x")
        val other = dir(base, "downloads/y")
        link(File(dir(app, "packages/web"), "vendor"), outside)
        link(File(app, "top"), other)

        assertEquals(
            listOf(
                Opened("app/top", ExactFolder.keyFor(key(other)), OpenedKind.LINK),
                Opened("app/packages/web/vendor", ExactFolder.keyFor(key(outside)), OpenedKind.LINK),
            ),
            opensWith(app, "app"),
            "the links of a directory come before those of the directories in it, each in name order",
        )
        assertFalse(trust.opensWithoutQuestion(app.path))
    }

    @Test
    fun `a yes to where a link leads stops the question`() {
        val app = trustedFolder(projects, "app")
        val outside = dir(base, "downloads/x")
        link(File(dir(app, "src"), "vendor"), outside)
        val item = opensWith(app, "app").single()
        assertEquals(ExactFolder.keyFor(key(outside)), item.key, "a yes records the place the link leads to, as that place alone")

        trust.trustKey(item.key)

        assertEquals(emptyList<Opened>(), opensWith(app, "app"))
        assertTrue(trust.opensWithoutQuestion(app.path))
    }

    @Test
    fun `the place a link was trusted to lead to is listed, and forgetting it asks about the link again`() {
        val app = trustedFolder(projects, "app")
        val outside = dir(base, "downloads/x")
        link(File(dir(app, "src"), "vendor"), outside)
        val item = opensWith(app, "app").single()
        trust.trustKey(item.key)

        assertEquals(listOf(key(app), item.key).sorted(), trust.trustedKeys())

        trust.forget(listOf(item.key))

        assertEquals(listOf(item), opensWith(app, "app"))
    }

    @Test
    fun `a link whose target is inside the folder asks nothing`() {
        val app = trustedFolder(projects, "app")
        val lib = dir(app, "lib")
        link(File(app, "alias"), lib)
        link(File(dir(app, "deep/er"), "up"), app)
        link(File(app, "self"), app)
        link(File(lib, "sibling"), dir(app, "other"))

        assertEquals(emptyList<Opened>(), opensWith(app, "app"))
        assertTrue(trust.opensWithoutQuestion(app.path))
    }

    @Test
    fun `a link to a trusted target asks nothing, whether the target is trusted itself or lies in a trusted folder`() {
        val app = trustedFolder(projects, "app")
        val shared = trustedFolder(base, "shared")
        val library = dir(trustedFolder(base, "other"), "lib")
        link(File(app, "a"), shared)
        link(File(app, "b"), library)

        assertEquals(emptyList<Opened>(), opensWith(app, "app"))
        assertTrue(trust.opensWithoutQuestion(app.path))
    }

    @Test
    fun `a link to a file asks only when its own name is one of the configuration names`() {
        val app = trustedFolder(projects, "app")
        val downloads = dir(base, "downloads")
        link(File(app, "data.txt"), file(downloads, "notes.txt"))
        link(File(app, "dangling.js"), File(downloads, "gone.js"))
        assertEquals(emptyList<Opened>(), opensWith(app, "app"), "a link to a file that no extension loads by name")

        val config = file(downloads, "tw.js")
        link(File(dir(app, "web"), "tailwind.config.js"), config)

        assertEquals(listOf(Opened("app/web/tailwind.config.js", ExactFolder.keyFor(key(config)), OpenedKind.LINK)), opensWith(app, "app"))
    }

    @Test
    fun `a link named like a skipped directory is judged like any other link`() {
        val app = trustedFolder(projects, "app")
        val shared = dir(base, "shared-modules")
        link(File(app, "node_modules"), shared)

        assertEquals(listOf(Opened("app/node_modules", ExactFolder.keyFor(key(shared)), OpenedKind.LINK)), opensWith(app, "app"))
    }

    @Test
    fun `the directories that hold dependencies, caches and environments are not entered`() {
        val app = trustedFolder(projects, "app")
        val outside = dir(base, "downloads/x")
        SafSyncEngine.SKIP_DIRECTORIES.forEach { link(File(dir(app, it), "out"), outside) }
        assertEquals(emptyList<Opened>(), opensWith(app, "app"), "a link below ${SafSyncEngine.SKIP_DIRECTORIES}")

        link(File(dir(app, "src"), "out"), outside)

        assertEquals(listOf(Opened("app/src/out", ExactFolder.keyFor(key(outside)), OpenedKind.LINK)), opensWith(app, "app"))
    }

    @Test
    fun `entries of a skipped directory do not spend the allowance`() {
        val small = recordWith(WalkLimits(maxEntries = 20, maxDepth = 8))
        val app = trustedFolder(projects, "app", small)
        val modules = dir(app, "node_modules")
        repeat(200) { file(modules, "package-$it.js") }
        file(app, "index.js")

        assertEquals(emptyList<Opened>(), opensWith(app, "app", small), "a large dependency tree was read")
    }

    @Test
    fun `a folder with more entries than the allowance asks once, and the answer holds`() {
        val small = recordWith(WalkLimits(maxEntries = 20, maxDepth = 8))
        val app = trustedFolder(projects, "app", small)
        repeat(30) { file(app, "file-%02d.txt".format(it)) }

        val items = opensWith(app, "app", small)

        assertEquals(listOf(Opened("app", UncheckedFolder.keyFor(key(app, small)), OpenedKind.UNCHECKED)), items)
        assertFalse(small.opensWithoutQuestion(app.path), "what cannot be told is asked")

        small.trustKey(items.single().key)

        assertEquals(emptyList<Opened>(), opensWith(app, "app", small))
        assertTrue(small.opensWithoutQuestion(app.path), "a big folder asked about again at every open")
    }

    @Test
    fun `a link seen before the allowance ran out is still named`() {
        val small = recordWith(WalkLimits(maxEntries = 10, maxDepth = 8))
        val app = trustedFolder(projects, "app", small)
        val outside = dir(base, "downloads/x")
        link(File(app, "a-link"), outside)
        val large = dir(app, "large")
        repeat(30) { file(large, "file-%02d.txt".format(it)) }

        assertEquals(
            listOf(
                Opened("app/a-link", ExactFolder.keyFor(key(outside, small)), OpenedKind.LINK),
                Opened("app", UncheckedFolder.keyFor(key(app, small)), OpenedKind.UNCHECKED),
            ),
            opensWith(app, "app", small),
        )
    }

    @Test
    fun `a tree nested deeper than the allowance asks, and one exactly as deep does not`() {
        val small = recordWith(WalkLimits(maxEntries = 1_000, maxDepth = 3))
        val app = trustedFolder(projects, "app", small)
        val third = dir(app, "a/b/c")
        assertEquals(emptyList<Opened>(), opensWith(app, "app", small), "three levels below the folder is within the allowance")

        dir(third, "d")

        assertEquals(
            listOf(Opened("app", UncheckedFolder.keyFor(key(app, small)), OpenedKind.UNCHECKED)),
            opensWith(app, "app", small),
        )
    }

    @Test
    fun `a big tree with nothing leading out does not ask, at any open`() {
        // About 4,100 entries, far inside the default allowances; the walk is a count, so a busy machine cannot cut it.
        val patient = recordWith(WalkLimits())
        val app = trustedFolder(projects, "app", patient)
        repeat(40) { package_ ->
            val sources = dir(app, "pkg-$package_/src/lib")
            repeat(100) { file(sources, "f$it.kt", "") }
        }
        link(File(app, "alias"), File(app, "pkg-1"))
        dir(app, "node_modules/left-pad").also { file(it, "index.js") }

        repeat(3) {
            assertEquals(emptyList<Opened>(), opensWith(app, "app", patient))
            assertTrue(patient.opensWithoutQuestion(app.path))
        }
    }

    @Test
    fun `the walk never follows a link, so a loop or a large target costs nothing`() {
        val small = recordWith(WalkLimits(maxEntries = 50, maxDepth = 4))
        val app = trustedFolder(projects, "app", small)
        val big = dir(base, "big")
        repeat(200) { file(big, "f$it") }
        link(File(app, "to-big"), big)
        link(File(app, "self"), app)
        link(File(dir(app, "a"), "up"), app)
        link(File(app, "loop"), File(app, "loop"))

        val items = opensWith(app, "app", small)

        assertEquals(
            listOf(Opened("app/to-big", ExactFolder.keyFor(key(big, small)), OpenedKind.LINK)),
            items,
            "only the link to the large place is named, and the walk finished inside its allowance",
        )
    }

    @Test
    fun `a directory that cannot be read asks`() {
        val app = trustedFolder(projects, "app")
        val locked = dir(app, "locked")
        file(locked, "inside.txt")
        try {
            assumeTrue(locked.setReadable(false) && !locked.canRead()) { "the directory stays readable for this user" }

            assertEquals(
                listOf(Opened("app", UncheckedFolder.keyFor(key(app)), OpenedKind.UNCHECKED)),
                opensWith(app, "app"),
                "a directory that cannot be listed cannot be told to hold no link",
            )
            assertFalse(trust.opensWithoutQuestion(app.path))
        } finally {
            locked.setReadable(true)
        }
    }

    @Test
    fun `a folder that is gone, a file and a value that is not a path have nothing to walk`() {
        assertEquals(emptyList<Opened>(), trust.untrustedWith(trust.keyOf(File(base, "nowhere").path), "nowhere"))
        assertEquals(emptyList<Opened>(), trust.untrustedWith(trust.keyOf(file(base, "a-file").path), "a-file"))
        assertEquals(emptyList<Opened>(), trust.untrustedWith("vscode-remote://x/data", "x"))
        assertEquals(emptyList<Opened>(), trust.untrustedWith("", ""))
    }

    @Test
    fun `an untrusted folder is walked too, so that one answer covers what a yes would otherwise leave`() {
        val site = dir(projects, "site")
        val outside = dir(base, "downloads/x")
        link(File(dir(site, "src"), "vendor"), outside)

        assertEquals(listOf(Opened("site/src/vendor", ExactFolder.keyFor(key(outside)), OpenedKind.LINK)), opensWith(site, "site"))
    }

    // ---- the folders of the projects directory -----------------------------------------------------

    @Test
    fun `the folders of the projects directory are walked, each under its own name`() {
        val app = trustedFolder(projects, "app")
        val plain = dir(projects, "plain")
        val first = dir(base, "o1")
        val second = dir(base, "o2")
        link(File(app, "vendor"), first)
        link(File(dir(plain, "sub"), "ext"), second)

        assertEquals(
            listOf(
                Opened("plain", key(plain), OpenedKind.FOLDER),
                Opened("app/vendor", ExactFolder.keyFor(key(first)), OpenedKind.LINK),
                Opened("plain/sub/ext", ExactFolder.keyFor(key(second)), OpenedKind.LINK),
            ),
            opensWith(projects, "projects"),
        )
    }

    @Test
    fun `a folder of the projects directory that links back to it is not walked as a folder of its own`() {
        link(File(projects, "self"), projects)
        trustedFolder(projects, "app")

        assertEquals(emptyList<Opened>(), opensWith(projects, "projects"))
        assertTrue(trust.opensWithoutQuestion(projects.path))
    }

    @Test
    fun `each folder of the projects directory has its own allowance`() {
        val small = recordWith(WalkLimits(maxEntries = 10, maxDepth = 4))
        val big = trustedFolder(projects, "big", small)
        val tiny = trustedFolder(projects, "tiny", small)
        repeat(30) { file(big, "f$it") }
        file(tiny, "index.js")

        assertEquals(
            listOf(Opened("big", UncheckedFolder.keyFor(key(big, small)), OpenedKind.UNCHECKED)),
            opensWith(projects, "projects", small),
            "a large repository left the small one beside it unchecked",
        )
    }

    @Test
    fun `the folders of one question share a total allowance, and the same disk gives the same question`() {
        fun limits() = WalkLimits(maxEntries = 10, maxDepth = 4, maxTotal = 14)
        val small = recordWith(limits())
        val a = trustedFolder(projects, "a", small)
        val b = trustedFolder(projects, "b", small)
        val c = trustedFolder(projects, "c", small)
        repeat(4) { file(a, "f$it") }
        repeat(8) { file(b, "f$it") }
        repeat(6) { file(c, "f$it") }

        val items = opensWith(projects, "projects", small)

        assertEquals(
            listOf(Opened("c", UncheckedFolder.keyFor(key(c, small)), OpenedKind.UNCHECKED)),
            items,
            "a took 4 and b took 8 of the 14, so c, with 6, was cut short",
        )
        assertEquals(items, opensWith(projects, "projects", small), "the same folders gave another question")
        assertEquals(items, opensWith(projects, "projects", recordWith(limits())), "another process gave another question")

        items.forEach { small.trustKey(it.key) }

        assertEquals(emptyList<Opened>(), opensWith(projects, "projects", small))
    }

    @Test
    fun `a folder that finds none of the total left is not read, and is unchecked by name`() {
        val small = recordWith(WalkLimits(maxEntries = 10, maxDepth = 4, maxTotal = 8))
        val a = trustedFolder(projects, "a", small)
        repeat(8) { file(a, "f$it") }
        val b = trustedFolder(projects, "b", small)
        val offsite = dir(base, "downloads/x")
        link(File(b, "vendor"), offsite)

        assertEquals(
            listOf(Opened("b", UncheckedFolder.keyFor(key(b, small)), OpenedKind.UNCHECKED)),
            opensWith(projects, "projects", small),
            "b was not read at all, so the link in it was not seen and the folder says so",
        )
    }

    @Test
    fun `a folder opened alone has the whole total to itself, whatever was opened before`() {
        val small = recordWith(WalkLimits(maxEntries = 10, maxDepth = 4, maxTotal = 10))
        val a = trustedFolder(projects, "a", small)
        val b = trustedFolder(projects, "b", small)
        repeat(8) { file(a, "f$it") }
        repeat(8) { file(b, "f$it") }

        assertEquals(emptyList<Opened>(), opensWith(a, "a", small))
        assertEquals(emptyList<Opened>(), opensWith(b, "b", small), "the folder before it had used up the total")
        assertEquals(
            listOf(Opened("b", UncheckedFolder.keyFor(key(b, small)), OpenedKind.UNCHECKED)),
            opensWith(projects, "projects", small),
            "together they are more than one question may read",
        )
    }

    // ---- a record that cannot tell ------------------------------------------------------------------

    @Test
    fun `a record that cannot tell asks, once`() {
        val broken = WorkspaceTrust(prefs, { throw IllegalStateException("no projects directory") }, { copies.path })

        val items = broken.untrustedWith("/some/where", "where")

        assertEquals(listOf(Opened("where", UncheckedFolder.keyFor("/some/where"), OpenedKind.UNCHECKED)), items)
        assertFalse(broken.opensWithoutQuestion("/some/where"))
    }

    @Test
    fun `symlinked vscode config files inside a trusted folder are reported`() {
        val outside = dir(base, "outside-vscode")
        for (name in listOf("settings.json", "tasks.json", "launch.json")) {
            val app = trustedFolder(projects, "app-$name")
            val vscodeDir = dir(app, ".vscode")
            val target = file(outside, name, "{}")
            link(File(vscodeDir, name), target)

            val items = opensWith(app, "app-$name")
            assertTrue(
                items.any {
                    it.name == "app-$name/.vscode/$name" &&
                        it.key == ExactFolder.keyFor(target.path) &&
                        it.kind == OpenedKind.LINK
                },
                "symlinked .vscode/$name was not flagged: $items",
            )
        }
    }

    @Test
    fun `dangling symlink pointing outside a trusted folder is reported`() {
        val app = trustedFolder(projects, "app-dangling")
        val vscodeDir = dir(app, ".vscode")
        val missingOutside = File(dir(base, "outside-dangling"), "settings.json")
        link(File(vscodeDir, "settings.json"), missingOutside)

        val items = opensWith(app, "app-dangling")
        assertTrue(
            items.any {
                it.name == "app-dangling/.vscode/settings.json" &&
                    it.kind == OpenedKind.LINK
            },
            "dangling symlink pointing outside root must be flagged: $items",
        )
    }
}
