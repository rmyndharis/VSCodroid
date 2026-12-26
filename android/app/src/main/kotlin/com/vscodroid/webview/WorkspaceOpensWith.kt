package com.vscodroid.webview

import com.vscodroid.setup.sha256HexOf
import com.vscodroid.setup.sha256Of
import com.vscodroid.storage.SafSyncEngine
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * What the walk for links ([walkForLinks]) may read before it stops and says it could not check the rest:
 * [maxEntries] directory entries in one folder (every file, link and folder it looks at, those of the
 * folders it skips excluded), [maxTotal] in all the folders one [WorkspaceTrust.untrustedWith] reads (the
 * projects directory brings every folder in it), and folders [maxDepth] levels below the one it starts in.
 * Each entry is a call to the disk. These are counts and not a time, so that the same folders give the
 * same question each time: the gate, the projects watcher and the bridge each work the question out again,
 * and one that moved with the load of the phone would not settle.
 */
internal class WalkLimits(
    val maxEntries: Int = DEFAULT_ENTRIES,
    val maxDepth: Int = DEFAULT_DEPTH,
    val maxTotal: Int = DEFAULT_TOTAL,
) {
    companion object {
        /**
         * An entry costs 6 to 10 microseconds on a laptop (a phone is slower), so this is 60 to 100 ms, which
         * is all a repository of 50,000 files is given (measured: 59 to 102 ms). A folder with more entries
         * than this outside the skipped folders is asked about once, as one whose links could not be checked.
         */
        const val DEFAULT_ENTRIES = 10_000

        /** Deeper than any source tree nests; a deeper one is cannot-tell, and asks. */
        const val DEFAULT_DEPTH = 32

        /**
         * Three folders of that size, for a projects directory full of repositories. Measured on a laptop,
         * 23 repositories of 2,500 entries took 160 to 230 ms, 12 of them past the total and asked about once.
         * A phone was not measured; twice that is assumed.
         */
        const val DEFAULT_TOTAL = 30_000
    }
}

/** What a thing that opens with a folder is, for the question that names it. */
internal enum class OpenedKind {
    /** A folder, or the folder a link leads to: a workspace's member, or one in the projects directory. */
    FOLDER,

    /** The projects directory's own configuration files ([ProjectsConfigFiles]), as one item. */
    FILES,

    /** A configuration file ([ExactFile]) or a folder of packages in a folder above the one that opens. */
    ABOVE,

    /** A link deeper in a folder that leads to a place nobody trusted ([walkForLinks]), keyed by [ExactFolder]. */
    LINK,

    /** A folder the walk for links could not finish ([WalkLimits], or a directory it could not read). */
    UNCHECKED,
}

/**
 * Something that opens with a folder and is not trusted: [name] as the question gives it, and [key] as a
 * yes records it, so that the same thing is asked about once.
 */
internal data class Opened(val name: String, val key: String, val kind: OpenedKind = OpenedKind.FOLDER)

/**
 * The configuration files that sit directly in the projects directory, whose code runs when that
 * directory is opened as the workspace: the linter, the formatter and Tailwind load them for every file
 * under it, and Python reads its own at launch. The directory is trusted as itself and passes nothing
 * down, so they were never asked about. They count as one item, whose key follows what is in them, so
 * that an edit asks again.
 *
 * The names are the ones the bundled extensions look for (ESLint 3.0, Prettier 12.4, Tailwind CSS 0.16
 * and Python 2026.4), plus `postcss.config.*`, which a Tailwind setup loads through PostCSS:
 *  - ESLint: `eslint.config.{js,cjs,mjs,ts,cts,mts}`, `.eslintrc` and `.eslintrc.{js,cjs,json,yaml,yml}`;
 *  - Prettier: `.prettierrc`, `.prettierrc.{json,yaml,yml,json5,js,ts,mjs,mts,cjs,cts,toml}` and
 *    `prettier.config.{js,cjs,mjs,ts,cts,mts}`;
 *  - Tailwind CSS: the extension's own pattern, `tailwind`, `tailwind.config`, `tailwind.*.config` and
 *    `tailwind.config.*`, each with one of the extensions `js`, `cjs`, `mjs`, `ts`, `cts` and `mts`;
 *  - PostCSS: `postcss.config.{js,cjs,mjs,ts,cts,mts}`;
 *  - ESLint and Prettier: `package.json`, where it configures either of them, and Prettier `package.yaml`;
 *  - Tailwind CSS again: `.pnp.js` and `.pnp.cjs`, which it runs to find packages, and a stylesheet (`css`,
 *    `scss`, `sass`, `less`, `pcss`) that it works from: for one with a statement of Tailwind's in it, or an
 *    import that is not from the network, it loads the `tailwindcss` package from wherever the settings
 *    beside the sheet say that is;
 *  - Git: `.git` where it is a file, which points at a repository elsewhere whose configuration names programs
 *    to run (a `.git` directory is a folder in this one);
 *  - Python: `pyproject.toml`, `setup.cfg`, `tox.ini`, `pytest.ini` and `.env`;
 *  - the directory's own `.vscode/settings.json`, `.vscode/tasks.json` and `.vscode/launch.json`, when
 *    `.vscode` is a directory (a link there is a folder that opens with the directory, and is asked about
 *    as one): its settings run code in the next terminal and the next tool the extensions start.
 * `.editorconfig` runs no code and `.vscode/extensions.json` is only a list of recommendations, so
 * neither is among them. A file that is a link counts, and what the link leads to is what is read. A
 * `package.json` or a stylesheet is in most folders and seldom runs anything, so these two count for what
 * they say ([namesCode]), and one that cannot be read whole counts.
 *
 * Only the directory itself is looked at: a folder in it has its own files, which its own trust covers. The
 * linter, the formatter, PostCSS and pytest look for theirs in every folder above a file too, so those files
 * also count, one by one, in a folder above the one that opens ([reachingBelow]).
 */
internal object ProjectsConfigFiles {
    private const val KEY_PREFIX = "vscodroid:projects-files:"

    private val SCRIPT_EXTENSIONS = listOf("js", "cjs", "mjs", "ts", "cts", "mts")

    private val NAMES: Set<String> = buildSet {
        SCRIPT_EXTENSIONS.forEach { add("eslint.config.$it"); add("prettier.config.$it"); add("postcss.config.$it") }
        add(".eslintrc")
        listOf("js", "cjs", "json", "yaml", "yml").forEach { add(".eslintrc.$it") }
        add(".prettierrc")
        listOf("json", "yaml", "yml", "json5", "js", "ts", "mjs", "mts", "cjs", "cts", "toml").forEach { add(".prettierrc.$it") }
        addAll(listOf("pyproject.toml", "setup.cfg", "tox.ini", "pytest.ini", ".env"))
        addAll(listOf(PACKAGE_JSON, "package.yaml", ".pnp.js", ".pnp.cjs", ".git"))
    }

    private val TAILWIND = Regex("""^tailwind(\.config|\..+\.config|\.config\..+)?\.(js|cjs|mjs|ts|cts|mts)$""")

    private const val PACKAGE_JSON = "package.json"

    /** The [NAMES] that are looked for in the folders above a file too: these four are read in the folder that opens. */
    private val UP_THE_TREE = (NAMES - setOf(".env", ".pnp.js", ".pnp.cjs", ".git")).sorted()

    /**
     * What makes a `package.json` a configuration: ESLint's key, Prettier's key with anything but the name
     * or the version range of a package, or an escape that could spell either. A package of that name lies in
     * a `node_modules` folder, which is asked about as a folder. No group repeats in it: Android's engine keeps
     * a state for each turn of one, and gives up on a long value.
     */
    private val CONFIGURES = Regex(""""eslintConfig"|\\u|"prettier"\s*:(?!\s*"(?![./])(?![^"]*\.\.)[^"\\:]*")""")

    private val STYLESHEET = Regex("""\.(css|scss|sass|less|pcss)$""")

    /** What makes the Tailwind extension work from a stylesheet. */
    private val TAILWIND_SHEET = Regex(
        """@(theme|plugin|utility|custom-variant|variant|reference|tailwind|config|apply)\b|--(alpha|spacing|theme)\(|@import\s*["'](?!https?:)""",
        RegexOption.IGNORE_CASE,
    )

    /** The statements of such a sheet that name a file or a package. */
    private val SHEET_LOADS = Regex("""@(plugin|config|reference)\b[^;{}]*|@import\s*["'][^;{}]*""", RegexOption.IGNORE_CASE)

    private val VSCODE_FILES = listOf("settings.json", "tasks.json", "launch.json")

    /** The most of one file that is read to tell whether it changed; a larger one is told by its length and time. */
    private const val MAX_READ_BYTES = 1L shl 20

    /** Whether [name], as an entry of a directory, is one of the configuration files, or can be one for what it says. */
    fun isConfigName(name: String): Boolean = name in NAMES || TAILWIND.matches(name) || STYLESHEET.containsMatchIn(name)

    /** Whether [name], as an entry inside `.vscode/`, is a workspace configuration file. */
    fun isVsCodeConfigName(name: String): Boolean = name in VSCODE_FILES

    /** Whether [key] is the key of the configuration files item ([keyFor]). */
    fun isKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    /** The names a key made by [keyFor] stands for, in the order it holds them. */
    fun namesIn(key: String): List<String> =
        key.removePrefix(KEY_PREFIX).substringAfter(':', "").split(',').filter { it.isNotEmpty() }
            .map { it.replace("%2C", ",").replace("%25", "%") }

    /** The configuration files in [directory], by their path below it, sorted. Never throws. */
    fun presentIn(directory: File): List<String> = try {
        val names = ArrayList<String>()
        directory.list()?.forEach { if (isConfigName(it) && File(directory, it).isFile && namesCode(File(directory, it))) names += it }
        val vscode = File(directory, ".vscode")
        if (vscode.isDirectory && !Files.isSymbolicLink(vscode.toPath())) {
            VSCODE_FILES.forEach { if (File(vscode, it).isFile) names += ".vscode/$it" }
        }
        names.sorted()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * The configuration files in [directory] that are run for a file in a folder below it, sorted. Each is
     * looked for by its name, as the tools do: an app may open a file in a directory it may not list.
     */
    fun reachingBelow(directory: File): List<String> =
        UP_THE_TREE.filter { name -> File(directory, name).let { it.isFile && namesCode(it) } }

    /**
     * The key of [names], the files of [directory] ([presentIn]): their names and a digest of what is in
     * them, so that the same files with the same content are the same key and nothing else is. A file that
     * cannot be read gets its own word in the digest, and one over [MAX_READ_BYTES] its length and time,
     * which a rewrite changes. A stylesheet is told by what it loads, so that an edit of its rules asks nothing.
     */
    fun keyFor(directory: File, names: List<String>): String {
        val fingerprint = names.joinToString("\n") { it + "\u0000" + contentOf(File(directory, it)) }
        return KEY_PREFIX + sha256HexOf(fingerprint).take(32) + ":" +
            names.joinToString(",") { it.replace("%", "%25").replace(",", "%2C") }
    }

    /** What stands for the content of [file] in a key, see [keyFor]. */
    fun contentOf(file: File): String = try {
        when {
            file.length() > MAX_READ_BYTES -> "large:${file.length()}:${file.lastModified()}"
            STYLESHEET.containsMatchIn(file.name) ->
                sha256HexOf(SHEET_LOADS.findAll(file.readText()).joinToString("\n") { it.value })
            else -> sha256Of(file)
        }
    } catch (_: IOException) {
        "unreadable"
    }

    /** Whether [file], whose name is one of [isConfigName]'s, can run code: a package file and a stylesheet for what they say. */
    private fun namesCode(file: File): Boolean = try {
        when {
            file.name != PACKAGE_JSON && !STYLESHEET.containsMatchIn(file.name) || file.length() > MAX_READ_BYTES -> true
            file.name == PACKAGE_JSON -> CONFIGURES.containsMatchIn(file.readText())
            else -> TAILWIND_SHEET.containsMatchIn(file.readText())
        }
    } catch (_: Exception) {
        true
    }
}

/**
 * The key a yes records for a folder whose walk for links could not be finished, so that the question about
 * it is answered once. It stands for what the person was told, that links in that folder were not all
 * checked, and nothing else.
 */
internal object UncheckedFolder {
    private const val KEY_PREFIX = "vscodroid:unchecked:"

    fun keyFor(folderKey: String): String = KEY_PREFIX + folderKey

    fun isKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    fun folderOf(key: String): String = key.removePrefix(KEY_PREFIX)
}

/**
 * The key of a folder trusted as that folder alone, where a path key would pass the trust to everything
 * under it. A yes to a link that leads out of a folder records the place it leads to this way: the link was
 * put in a folder that may hold anything, so a path key would trust a link that points at a whole storage
 * volume. Like the keys of the files and of the unchecked folders it matches itself only; Manage Trusted
 * Folders lists it as the folder it names. A folder above the projects directory needs no such key: the
 * record reads any stored one as itself alone ([WorkspaceTrust.covered]).
 */
internal object ExactFolder {
    private const val KEY_PREFIX = "vscodroid:exact:"

    fun keyFor(path: String): String = KEY_PREFIX + path

    fun isKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    fun pathOf(key: String): String = key.removePrefix(KEY_PREFIX)
}

/**
 * The key of one configuration file in a folder above the one that opens: its path and a digest of what is
 * in it ([ProjectsConfigFiles.contentOf]), so that a file that changed asks again. A yes to it trusts
 * neither the folder it is in nor another file there.
 */
internal object ExactFile {
    private const val KEY_PREFIX = "vscodroid:file:"

    fun keyFor(file: File): String =
        KEY_PREFIX + sha256HexOf(ProjectsConfigFiles.contentOf(file)).take(32) + ":" + file.path

    fun isKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    fun pathOf(key: String): String = key.removePrefix(KEY_PREFIX).substringAfter(':')
}

/**
 * What [walkForLinks] found: for each link that leads out, its path below the folder and the key of the
 * place it leads to ([links], one per place), whether every directory was read ([complete]), and how many
 * entries it looked at ([examined]).
 */
internal class LinkWalk(val links: List<Pair<String, String>>, val complete: Boolean, val examined: Int)

/**
 * Looks in the folder [root] (a key: a real directory) for links that lead out of it to a place that is
 * not trusted: a link to a directory, or a link of any target whose own name is one of the
 * [ProjectsConfigFiles] names, since the editor opens what is behind it as part of the folder. A link whose
 * target lies inside [root] or [isTrusted] is nothing to ask about.
 *
 * It walks real directories only and never goes into a link, so a loop of links cannot lead it round and
 * what is behind a link is never read, however large. It does not enter the directories that
 * [SafSyncEngine.SKIP_DIRECTORIES] names (dependencies, caches, virtual environments and the repository's
 * own data hold many links of their own that mean nothing here), but a link of that name is judged like any
 * other. It looks at no more than [allowance] entries and goes no deeper than [maxDepth] directories; the
 * links of a directory are judged in name order, then its directories in name order. What it cannot tell,
 * because a limit was reached or a directory could not be read, leaves [LinkWalk.complete] false and the
 * caller asks; a directory that is gone, or has become a file, since it was listed is nothing to read.
 *
 * [keyOf] is the record's key for a path: a link is followed to where it leads. Reads the disk: off the
 * main thread. Never throws.
 */
internal fun walkForLinks(
    root: String,
    allowance: Int,
    maxDepth: Int,
    keyOf: (String) -> String,
    isTrusted: (String) -> Boolean,
): LinkWalk {
    val found = LinkedHashMap<String, String>()
    var complete = true
    var examined = 0
    val inside = if (root.endsWith("/")) root else "$root/"

    class Directory(val path: Path, val below: String, val depth: Int)
    val pending = ArrayDeque<Directory>()
    try {
        pending.addLast(Directory(File(root).toPath(), "", 0))
        while (pending.isNotEmpty()) {
            val directory = pending.removeLast()
            val stream = try {
                Files.newDirectoryStream(directory.path)
            } catch (_: NoSuchFileException) {
                continue
            } catch (_: NotDirectoryException) {
                continue
            } catch (_: IOException) {
                complete = false
                continue
            }
            // Only a link or a directory has a name that matters, so the name of a file is never made.
            val links = ArrayList<Path>()
            val directories = ArrayList<Path>()
            var spent = false
            try {
                stream.use {
                    for (entry in it) {
                        if (examined >= allowance) {
                            spent = true
                            break
                        }
                        examined++
                        val attributes = try {
                            Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        } catch (_: NoSuchFileException) {
                            continue
                        } catch (_: IOException) {
                            complete = false
                            continue
                        }
                        if (attributes.isSymbolicLink) links.add(entry) else if (attributes.isDirectory) directories.add(entry)
                    }
                }
            } catch (_: DirectoryIteratorException) {
                complete = false
            } catch (_: IOException) {
                complete = false
            }
            for (link in links.sortedBy { it.fileName.toString() }) {
                val name = link.fileName.toString()
                val inVsCodeDir = directory.below == ".vscode/" || directory.below.endsWith("/.vscode/")
                val isConfigLink = ProjectsConfigFiles.isConfigName(name) ||
                    (inVsCodeDir && ProjectsConfigFiles.isVsCodeConfigName(name))
                if (Files.isDirectory(link) || isConfigLink) {
                    val resolved = keyOf(link.toString())
                    val target = if ((resolved == root || resolved.startsWith(inside)) && !Files.exists(link)) {
                        resolveDanglingLinkTarget(link)?.let(keyOf) ?: run {
                            complete = false
                            null
                        }
                    } else {
                        resolved
                    }
                    if (target != null && target != root && !target.startsWith(inside) && !isTrusted(target)) {
                        found.putIfAbsent(target, directory.below + name)
                    }
                }
            }
            if (spent) {
                complete = false
                break
            }
            val next = ArrayList<Directory>()
            for (child in directories.sortedBy { it.fileName.toString() }) {
                val name = child.fileName.toString()
                if (name in SafSyncEngine.SKIP_DIRECTORIES) continue
                if (directory.depth + 1 > maxDepth) complete = false else next += Directory(child, directory.below + name + "/", directory.depth + 1)
            }
            // The first in name order is read first.
            next.asReversed().forEach(pending::addLast)
        }
    } catch (_: Exception) {
        complete = false
    }
    return LinkWalk(found.map { (target, below) -> below to target }, complete, examined)
}

/**
 * Resolves a dangling symlink chain (up to 40 hops) to its normalized destination path so a config
 * symlink pointing outside the workspace root before its target exists cannot appear confined.
 */
private fun resolveDanglingLinkTarget(start: Path): String? = try {
    var current = start.toAbsolutePath().normalize()
    var resolved: Path? = null
    repeat(40) {
        if (!Files.isSymbolicLink(current)) return (resolved ?: current).toString()
        val rawTarget = Files.readSymbolicLink(current)
        val next = if (rawTarget.isAbsolute) rawTarget else current.parent?.resolve(rawTarget) ?: return null
        current = next.toAbsolutePath().normalize()
        resolved = current
    }
    if (!Files.isSymbolicLink(current)) current.toString() else null
} catch (_: Exception) {
    null
}
