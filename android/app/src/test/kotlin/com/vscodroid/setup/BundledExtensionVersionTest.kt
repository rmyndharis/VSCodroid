package com.vscodroid.setup

import android.content.Context
import android.content.res.AssetManager
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * A bundled extension's directory name and its own manifest must agree on
 * publisher, name and version.
 *
 * The directory name is not decoration. [supersededExtensionDirs] decides what
 * to delete from it, [bundledDirsToExtract] decides what to unpack by it, and
 * `reconcileExtensionsManifest` writes it into `extensions.json` as
 * `relativeLocation` beside a version it reads from `package.json`. Let those
 * two disagree and the manifest claims one version lives in another version's
 * directory, while the sweep that removes the previous copy is keyed on the
 * name nobody updated.
 *
 * The reason this is worth a test rather than care: editing one of our own
 * extensions and forgetting the version has already cost this project a
 * release. The process-monitor extension's code was rewritten while its
 * manifest stayed at 1.0.0, extraction skipped the directory because a
 * directory of that name was already on disk, and the fix reached clean
 * installs and nobody who upgraded.
 *
 * That half is fixed, and reading this as "our edits never reach upgraders"
 * would be reading it backwards. [bundledDirsToExtract] re-unpacks every
 * `vscodroid.` directory unconditionally, so an upgrader does receive the
 * edited bytes, and restoring a blanket re-copy of the fetched ones to be safe
 * would undo the split that keeps 57 MB off every update and preserves state a
 * fetched extension regenerates inside its own directory.
 *
 * What a same-named edit still does not deliver is the editor's re-read of
 * `package.json`. The server caches its scan of the user extensions under the
 * modification time of `extensions.json` (with the product version, date and
 * commit), not of anything inside an extension's directory, so rewriting a
 * manifest in place leaves the cached scan standing. A new directory name is
 * what moves it: the superseded directory is swept and
 * `reconcileExtensionsManifest` rewrites `extensions.json` to list the new one.
 * So the bump is the delivery mechanism for a change to a manifest, which is
 * the only kind that needs one, and half a bump, the name moved or the manifest
 * moved but not both, is what this file refuses.
 *
 * `scripts/check-extension-updates.py` separately compares manifests, translations
 * and browser entries with the commit that introduced their directory. It requires
 * a new directory for changed content while accepting JSON formatting changes.
 */
class BundledExtensionVersionTest {

    private val extensionsDir = File("src/main/assets/extensions")

    @TempDir
    lateinit var tempDir: File

    private lateinit var context: Context

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        context = mockk(relaxed = true)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `every bundled extension directory is named for the manifest inside it`() {
        val dirs = extensionsDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()

        // The positive control. The assertion below reports success when it sees
        // no disagreement, so a wrong directory or a renamed asset path would
        // turn this into a scan of nothing that passes.
        assertTrue(
            dirs.isNotEmpty(),
            "no bundled extension directories under ${extensionsDir.absolutePath}, so this " +
                "test checked nothing. Paths here resolve from the Gradle test working " +
                "directory, which is the module directory (android/app).",
        )

        val disagreements = dirs.mapNotNull { dir ->
            val manifest = File(dir, "package.json")
            if (!manifest.isFile) return@mapNotNull "${dir.name}: no package.json"
            val pkg = JSONObject(manifest.readText())
            val expected = "${pkg.optString("publisher")}.${pkg.optString("name")}-" +
                pkg.optString("version")
            if (dir.name == expected) null else "${dir.name}: manifest says $expected"
        }

        assertEquals(
            emptyList<String>(), disagreements,
            "a bundled extension's directory name and its own package.json disagree. The " +
                "directory name is what the superseded sweep and the extraction split read, " +
                "and the manifest is what the version in extensions.json comes from, so a " +
                "mismatch ships a manifest pointing at the wrong copy. Rename the directory " +
                "and edit the manifest together. Checked ${dirs.size} directories.",
        )
    }

    /**
     * `MILESTONES.md` holds the one prose inventory of these directories, and a
     * rename moves the directory without touching it. It was left naming a
     * welcome directory that no longer existed, which sends a reader following
     * it to a path nothing on disk matches. Both directions, because an
     * inventory that omits a directory is as wrong as one that invents it.
     *
     * Scoped to that one file on purpose. `docs/12-IMPLEMENTATION_PLAN.md`
     * draws the same names at 1.0.0 inside a planned layout, which records what
     * was intended rather than claiming what ships; a rule sweeping every
     * document would fail on it, and a gate that fails on correct text is one
     * people edit rather than obey.
     */
    @Test
    fun `the milestones inventory names the directories that ship`() {
        val milestones = File("../../MILESTONES.md")
        assertTrue(
            milestones.isFile,
            "${milestones.absolutePath} not found. Paths here resolve from the Gradle test " +
                "working directory, which is the module directory (android/app).",
        )

        val named = Regex("""${Regex.escape(OWN_EXTENSION_PREFIX)}[a-z0-9-]+-\d+(?:\.\d+)*""")
            .findAll(milestones.readText()).map { it.value }.toSet()
        // The positive control, for the same reason as above: the inventory
        // moving to another heading, or the naming scheme changing, would leave
        // two empty sets agreeing with each other.
        assertTrue(
            named.isNotEmpty(),
            "MILESTONES.md names no $OWN_EXTENSION_PREFIX directory at all, so this test " +
                "compared nothing. The inventory moved or was dropped; point this at where it " +
                "lives now.",
        )

        val onDisk = extensionsDir.listFiles { f -> f.isDirectory }
            ?.map { it.name }.orEmpty()
            .filter { it.startsWith(OWN_EXTENSION_PREFIX) }
            .toSet()

        assertEquals(
            emptyList<String>(), (named - onDisk).sorted(),
            "MILESTONES.md names a bundled extension directory that is not in " +
                "${extensionsDir.absolutePath}. A rename left the inventory behind; update it " +
                "in the same change. Found ${named.size} named, ${onDisk.size} on disk.",
        )
        assertEquals(
            emptyList<String>(), (onDisk - named).sorted(),
            "a bundled extension directory is missing from the MILESTONES.md inventory, which " +
                "is the only prose list of them. Add it there, and check the count on the line " +
                "above the list. Found ${named.size} named, ${onDisk.size} on disk.",
        )
    }

    @Test
    fun `vsixInstalledDirs selects vsix, resource, and gallery entries and fails closed on unreadable files`() {
        val setup = FirstRunSetup(context, 0, 0, 0, 0)

        val missing = File(tempDir, "missing-extensions.json")
        assertEquals(UserInstalledExtensions(), setup.vsixInstalledDirs(missing))

        val dirAtManifest = File(tempDir, "dir-manifest").apply { mkdirs() }
        assertNull(setup.vsixInstalledDirs(dirAtManifest))

        val dangling = File(tempDir, "dangling-extensions.json")
        Files.createSymbolicLink(dangling.toPath(), File(tempDir, "does-not-exist").toPath())
        assertNull(setup.vsixInstalledDirs(dangling))

        val invalidJson = File(tempDir, "corrupt-extensions.json").apply { writeText("{not-json") }
        assertNull(setup.vsixInstalledDirs(invalidJson))

        val extDir = File(tempDir, "extensions").apply { mkdirs() }
        val vsixDir = File(extDir, "ms-python.python-2025.1.0").apply { mkdirs() }
        File(vsixDir, "package.json").writeText("""{"publisher":"ms-python","name":"python","version":"2025.1.0"}""")
        val localResourceDir = File(extDir, "foo.bar-1.2.3").apply { mkdirs() }
        File(localResourceDir, "package.json").writeText("""{"publisher":"foo","name":"bar","version":"1.2.3"}""")
        val externalResourceDir = File(tempDir, "external/ext.outside-1.0.0").apply { mkdirs() }
        File(externalResourceDir, "package.json").writeText("""{"publisher":"ext","name":"outside","version":"1.0.0"}""")
        val galleryDir = File(extDir, "gallery.ext-1.0.0-universal").apply { mkdirs() }
        File(galleryDir, "package.json").writeText("""{"publisher":"gallery","name":"ext","version":"1.0.0"}""")
        val abandonedVsixDir = File(extDir, "abandoned.vsix-1.0.0").apply { mkdirs() }
        File(abandonedVsixDir, "package.json").writeText("""{"publisher":"abandoned","name":"vsix","version":"1.0.0"}""")
        File(abandonedVsixDir, UNPACK_MARKER_NAME).writeText("")
        val noPkgDir = File(extDir, "nopkg.vsix-1.0.0").apply { mkdirs() }

        val entries = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "ms-python.python"))
                    put("relativeLocation", "ms-python.python-2025.1.0")
                    put("metadata", JSONObject().put("source", "vsix"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "foo.bar"))
                    put("location", JSONObject().put("path", localResourceDir.absolutePath))
                    put("metadata", JSONObject().put("source", "resource"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "ext.outside"))
                    put("location", JSONObject().put("path", externalResourceDir.absolutePath))
                    put("metadata", JSONObject().put("source", "resource"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "gallery.ext"))
                    put("relativeLocation", "gallery.ext-1.0.0-universal")
                    put("metadata", JSONObject().put("source", "gallery"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "dead.vsix"))
                    put("relativeLocation", "dead.vsix-1.0.0")
                    put("metadata", JSONObject().put("source", "vsix"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "abandoned.vsix"))
                    put("relativeLocation", abandonedVsixDir.name)
                    put("metadata", JSONObject().put("source", "vsix"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "nopkg.vsix"))
                    put("location", JSONObject().put("path", noPkgDir.absolutePath))
                    put("metadata", JSONObject().put("source", "resource"))
                },
            )
            put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "bundled.ext"))
                    put("relativeLocation", "bundled.ext-1.0.0")
                    put("metadata", JSONObject().put("source", "bundled"))
                },
            )
            put(
                JSONObject().apply {
                    put("relativeLocation", "no.metadata-1.0.0")
                },
            )
            put(
                JSONObject().apply {
                    put("relativeLocation", "")
                    put("metadata", JSONObject().put("source", "vsix"))
                },
            )
        }
        val manifestFile = File(extDir, "extensions.json").apply { writeText(entries.toString(2)) }
        assertEquals(
            UserInstalledExtensions(
                dirs = setOf(
                    "ms-python.python-2025.1.0",
                    "foo.bar-1.2.3",
                    "gallery.ext-1.0.0-universal",
                    "dead.vsix-1.0.0",
                    abandonedVsixDir.name,
                    noPkgDir.name,
                ),
                ids = setOf(
                    "ms-python.python",
                    "foo.bar",
                    "ext.outside",
                    "gallery.ext",
                ),
            ),
            setup.vsixInstalledDirs(manifestFile),
        )
    }

    @Test
    fun `extractBundledExtensionsImpl extracts and relists bundled extension over dead or abandoned user entry`() {
        val filesDir = File(tempDir, "app/files").apply { mkdirs() }
        val prefs = InMemoryPreferences()
        val assets = mockk<AssetManager>()
        val bundledDir = "ms-python.python-2026.4.0"
        val bundledPkg = """{"publisher":"ms-python","name":"python","version":"2026.4.0"}"""
        val bundledJs = "// bundled python entry\n"

        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws IOException("absent")
        every { assets.list("extensions") } returns arrayOf(bundledDir)
        every { assets.list("extensions/$bundledDir") } returns arrayOf("package.json", "extension.js")
        every { assets.list("extensions/$bundledDir/package.json") } returns emptyArray()
        every { assets.list("extensions/$bundledDir/extension.js") } returns emptyArray()
        every { assets.open("extensions/$bundledDir/package.json") } answers {
            ByteArrayInputStream(bundledPkg.toByteArray())
        }
        every { assets.open("extensions/$bundledDir/extension.js") } answers {
            ByteArrayInputStream(bundledJs.toByteArray())
        }

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.filesDir } returns filesDir
        every { appContext.assets } returns assets
        every { appContext.getSharedPreferences(any(), any()) } returns prefs
        every { appContext.getString(any()) } returns "Extracting extensions"

        val extDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        // Abandoned older user VSIX directory (present on disk without package.json) + dead gallery entry.
        val abandonedUserDir = File(extDir, "ms-python.python-2025.1.0").apply { mkdirs() }
        val manifestFile = File(extDir, "extensions.json")
        manifestFile.writeText(
            JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "ms-python.python"))
                        put("relativeLocation", abandonedUserDir.name)
                        put("metadata", JSONObject().put("source", "vsix"))
                    },
                )
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "ms-python.python"))
                        put("relativeLocation", "ms-python.python-2026.9.0-universal")
                        put("metadata", JSONObject().put("source", "gallery"))
                    },
                )
            }.toString(2),
        )

        FirstRunSetup(appContext, 0, 0, 0, 0).extractBundledExtensionsImpl()

        assertTrue(File(extDir, "$bundledDir/package.json").isFile)
        assertEquals(bundledJs, File(extDir, "$bundledDir/extension.js").readText())
        val reconciled = JSONArray(manifestFile.readText())
        assertEquals(1, reconciled.length())
        assertEquals(bundledDir, reconciled.getJSONObject(0).getString("relativeLocation"))
        assertEquals("ms-python.python", reconciled.getJSONObject(0).getJSONObject("identifier").getString("id"))
    }

    @Test
    fun `extractBundledExtensionsImpl extracts and relists when user entry directory carries unpack marker`() {
        val filesDir = File(tempDir, "app2/files").apply { mkdirs() }
        val prefs = InMemoryPreferences()
        val assets = mockk<AssetManager>()
        val bundledDir = "pkief.material-icon-theme-5.37.0"
        val bundledPkg = """{"publisher":"PKief","name":"material-icon-theme","version":"5.37.0"}"""

        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws IOException("absent")
        every { assets.list("extensions") } returns arrayOf(bundledDir)
        every { assets.list("extensions/$bundledDir") } returns arrayOf("package.json")
        every { assets.list("extensions/$bundledDir/package.json") } returns emptyArray()
        every { assets.open("extensions/$bundledDir/package.json") } answers {
            ByteArrayInputStream(bundledPkg.toByteArray())
        }

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.filesDir } returns filesDir
        every { appContext.assets } returns assets
        every { appContext.getSharedPreferences(any(), any()) } returns prefs
        every { appContext.getString(any()) } returns "Extracting extensions"

        val extDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val markedUserDir = File(extDir, "pkief.material-icon-theme-5.40.0-universal").apply { mkdirs() }
        File(markedUserDir, "package.json").writeText(
            """{"publisher":"PKief","name":"material-icon-theme","version":"5.40.0"}""",
        )
        File(markedUserDir, UNPACK_MARKER_NAME).writeText("")

        val manifestFile = File(extDir, "extensions.json")
        manifestFile.writeText(
            JSONArray().put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "pkief.material-icon-theme"))
                    put("relativeLocation", markedUserDir.name)
                    put("metadata", JSONObject().put("source", "gallery"))
                },
            ).toString(2),
        )

        FirstRunSetup(appContext, 0, 0, 0, 0).extractBundledExtensionsImpl()

        assertTrue(File(extDir, "$bundledDir/package.json").isFile)
        val reconciled = JSONArray(manifestFile.readText())
        assertEquals(1, reconciled.length())
        assertEquals(bundledDir, reconciled.getJSONObject(0).getString("relativeLocation"))
    }
}
