package com.vscodroid.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.vscodroid.MainActivity
import com.vscodroid.WORKSPACE_FILE_SUFFIX
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import java.io.File
import java.nio.file.Files

/**
 * Which folders the person has let the app open as the workspace.
 *
 * The editor server runs without VS Code's own Workspace Trust (`--disable-workspace-trust`: the
 * server reads it once at spawn, one server serves every folder, and ESLint and Python refuse to
 * activate without it), so opening a folder runs code from its files: the linter loads
 * `eslint.config.js`, Tailwind loads `tailwind.config.js`, Python reads the folder's settings, tasks
 * and launch configurations. This record is the app's own answer, asked on the Android side where
 * both the folder and a person to ask are at hand. It is not VS Code's feature and does not feed it.
 *
 * Trusted without asking, in this order:
 *  - the default projects directory, as that exact path. It is never stored: stored, every folder
 *    under it would inherit the trust, and the folders that arrive there later (a repository cloned
 *    in the terminal) are exactly the ones to ask about. A folder above it ([holdsProjects]), which a
 *    link or a workspace file can lead to, would pass the same trust down, so it is trusted as that
 *    folder alone, however it was stored ([covered]). Opening the projects directory opens them all the
 *    same, and runs the configuration files that sit directly in it, so the gate asks about the folders
 *    that are not trusted and about those files when it opens it, or a folder that holds it, or a link
 *    to either ([untrustedWith]);
 *  - what an earlier release already had in use, put in once by [seedOnce];
 *  - a folder under one that is trusted (inheritance);
 *  - the file of an untitled workspace ([isUntitledWorkspaceFile]), never the folders it opens.
 *
 * Trust passes down to what a folder holds, and a link inside it that leads out is not held by it, so
 * what opens with a folder besides the folder is asked about too ([untrustedWith]): the folders of the
 * projects directory, the directory's own configuration files ([ProjectsConfigFiles], one item that
 * follows what is in them), the configuration files and packages in the folders above, which the tools
 * find for the files of this one ([untrustedAbove]), and each link deeper in the folder that leads to a
 * place nobody trusted ([walkForLinks]), or the folder itself as one that could not be checked
 * ([UncheckedFolder]).
 *
 * A file can open without its folder, and the tools then run what they find around it, so a file is asked
 * about too, for that alone ([fileOpensWithoutQuestion]).
 *
 * A trust is kept per canonical path ([keyOf]), in the preferences file the rest of the workspace
 * state shares, which a backup leaves out, so a restore onto another phone starts asking again. It is
 * taken back by [forget], which Manage Trusted Folders calls, or by clearing the app's data. The files
 * (those above a folder too), the unchecked folders and the places links lead to are kept under keys of
 * their own (see [Opened.key]), which match themselves only and are listed there beside the folders.
 */
internal class WorkspaceTrust(
    private val prefs: SharedPreferences,
    private val projectsRoot: () -> String,
    private val mirrorsRoot: () -> String,
    private val untitledRoot: () -> String? = { null },
    private val walkLimits: WalkLimits = WalkLimits(),
    private val ownTrees: () -> List<String> = { emptyList() },
) {
    private val lock = Any()

    internal data class PreparedPathTrust(
        val key: String,
        val untitledWorkspaceFile: Boolean,
    )

    @Volatile
    private var mirrorsSpellingsCache: Pair<String, String>? = null

    private val activePrepared = ThreadLocal<Pair<String, PreparedPathTrust>>()

    /**
     * The identity of [path] for this record, the same whichever way it is spelled.
     *
     * Every link is followed ([File.getCanonicalPath], which is the system's own resolution: a link
     * followed before a `..` leads where the system takes it, and the text of the path is not
     * tidied first), so that a link inside a trusted folder that leads out of it does not carry the
     * trust along. Both spellings of the data directory (`/data/user/0` and `/data/data`: the
     * platform's canonical form differs between releases, see [dataDirectorySpellings]) are one, and
     * a device folder's named path is read as the copy it stands for
     * ([SafStorageManager.mirrorSpelling]), after the links: a named path whose link leads to another
     * copy is that other copy, which is what the workbench opens, and the text of the name only
     * stands for the copy where there is no link to follow (one a person deleted, or one this app
     * has not made yet), which opens nothing either.
     *
     * A value that is not an absolute path (`file:` and `vscode-remote:` addresses, a relative or
     * empty one) is kept as written. The workbench turns some of those into server paths and the
     * mapping is not something to rely on, so they are never implicit, never inherit, and are
     * remembered under their exact text.
     */
    fun keyOf(path: String): String {
        if (!path.startsWith('/')) return path
        return try {
            val real = ownSpelling(File(path).canonicalPath)
            // Under the copies' directory as it is written and as it canonicalises: they differ where
            // the data directory is behind a link, and a path still in its named form (a link that
            // leads nowhere is returned as it stands) is read against whichever it was spelled with.
            val (written, canonical) = mirrorsSpellingsCache ?: run {
                val gen = rootCacheGeneration.get()
                val root = File(mirrorsRoot())
                val resolved = ownSpelling(root.toPath().normalize().toString()) to ownSpelling(root.canonicalPath)
                if (rootCacheGeneration.get() == gen) mirrorsSpellingsCache = resolved
                resolved
            }
            SafStorageManager.mirrorSpelling(SafStorageManager.mirrorSpelling(real, canonical), written)
        } catch (_: Exception) {
            // A path the platform cannot spell (a NUL, a loop): its own text, which only ever asks
            // more often than it should.
            path
        }
    }

    /**
     * Resolves the canonical trust key and untitled-workspace status for [path] on an I/O thread
     * and returns a one-shot snapshot so the caller can evaluate [isTrustedPrepared] on the UI
     * thread without disk I/O. Never cached across navigations so retargeted symlinks cannot
     * inherit a previous trust resolution.
     */
    internal fun resolveOnIo(path: String): PreparedPathTrust {
        projectsKey()
        val key = keyOf(path)
        val untitled = isUntitledWorkspaceFile(key)
        return PreparedPathTrust(key, untitled)
    }

    /**
     * Evaluates trust for a one-shot [PreparedPathTrust] resolved by [resolveOnIo] without
     * touching the filesystem again.
     */
    internal fun isTrustedPrepared(prepared: PreparedPathTrust): Boolean = try {
        isTrustedKey(prepared.key) || prepared.untitledWorkspaceFile
    } catch (_: Exception) {
        false
    }

    /**
     * Binds [prepared] on the current thread for the duration of [block] so synchronous
     * [isTrusted] calls inside [block] incur zero disk I/O without caching across navigations.
     */
    internal fun <T> withPrepared(path: String, prepared: PreparedPathTrust, block: () -> T): T {
        val previous = activePrepared.get()
        activePrepared.set(path to prepared)
        return try {
            block()
        } finally {
            if (previous == null) activePrepared.remove() else activePrepared.set(previous)
        }
    }

    /**
     * Whether [path] itself needs no question: it is trusted, or it is an untitled workspace's file
     * ([isUntitledWorkspaceFile]). The folders a workspace file opens, and what opens with a folder
     * ([untrustedWith]), are the gate's to check. Always resolves [path] live outside an active
     * [withPrepared] call so symlink changes take effect immediately. Never throws: a failure to tell asks.
     */
    fun isTrusted(path: String): Boolean = try {
        val prepared = activePrepared.get()?.takeIf { it.first == path }?.second
        if (prepared != null) {
            isTrustedKey(prepared.key) || prepared.untitledWorkspaceFile
        } else {
            val key = keyOf(path)
            isTrustedKey(key) || isUntitledWorkspaceFile(key)
        }
    } catch (_: Exception) {
        false
    }

    /**
     * [isTrusted] for a path whose [keyOf] is already [key], without resolving it again: the gate works
     * the keys out on the interceptor's thread, and the screen asks again on the main thread, where
     * following links is a read of the disk. Never throws: a failure to tell asks.
     */
    fun isTrustedKey(key: String): Boolean = try {
        key == projectsKey() || covered(key)
    } catch (_: Exception) {
        false
    }

    /**
     * Whether [key] is an untitled workspace: a workspace file directly in the directory the workbench
     * keeps them in ([Environment.getUntitledWorkspacesDir]). The workbench wrote that file in the app's
     * own storage, so the gate asks about the folders it opens and not about the file. Only a regular
     * file counts, and only in that directory as it is written: a link put in its place, or one inside
     * it, leads elsewhere, and what it leads to is asked about. Never stored, so nothing inherits it.
     * Reads the disk, on the main thread too when [isTrusted] asks at a folder load (see `MainThreadWatch`).
     */
    fun isUntitledWorkspaceFile(key: String): Boolean = try {
        val root = untitledRoot()?.let(::File)
        root != null && key.endsWith(WORKSPACE_FILE_SUFFIX) && !Files.isSymbolicLink(root.toPath()) &&
            parentOf(key) == ownSpelling(root.canonicalPath) && File(key).isFile
    } catch (_: Exception) {
        false
    }

    /**
     * The folders that open with the folder whose key is [key] and are not trusted, each as the name
     * the question gives it and its key, one per key, in name order. The folders part of [untrustedWith].
     *
     * Only the projects directory has any. It is trusted as that exact path and passes nothing down,
     * yet opening it opens every folder in it, and the editor then runs their configuration (Tailwind
     * runs every configuration in the tree at the first file opened, through links too). So each
     * folder in it, and each folder a link there leads to, counts unless it is trusted. Its own
     * `.vscode` holds the directory's settings and is not a folder that opens with it, so it is left
     * out where it is a directory of its own, never where it is a link. A folder whose identity cannot
     * be told counts: [keyOf] answers with its own text, which nothing trusts. A link directly in
     * [key] that leads to the projects directory brings the same folders along, named under the link:
     * the app makes one, `~/projects` in the home directory. So does a folder that holds the projects
     * directory ([holdsProjects]), named under the way down to it. Any other folder passes its trust
     * down to what it holds.
     *
     * Reads the disk: off the main thread. A directory that cannot be listed opens nothing in the
     * editor either, which runs as the same user. Never throws.
     */
    fun untrustedIn(key: String): List<Pair<String, String>> = try {
        val projects = projectsKey()
        projectsLabel(key, projects)?.let { under -> projectsFolders(projects, under).filterNot { isTrustedKey(it.second) } }.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Everything that opens with the folder whose key is [key], besides the folder itself, and is not
     * trusted: [untrustedIn]'s folders, and then
     *  - the configuration files directly in the projects directory ([ProjectsConfigFiles]), as one
     *    [OpenedKind.FILES] item, where the projects directory opens with [key];
     *  - what the folders above the one at [path], which is [key] as the editor is given it, hold that is
     *    run for the files in it ([untrustedAbove]), as [OpenedKind.ABOVE];
     *  - each link deeper in the folder, or in a folder of the projects directory, that leads out of it
     *    to a place nobody trusted ([walkForLinks]), named by its path under [name] and kept under the key of
     *    the place it leads to ([OpenedKind.LINK], [ExactFolder]): that place alone, and not what is under it;
     *    a link that leads to the projects directory, or to a folder that holds it, is also what opens with
     *    that directory (the folders and files above, named under the link), trusted or not, since the
     *    directory is trusted as that path alone and what arrives in it is asked about;
     *  - each folder the walk could not finish, a directory it could not read or one over the limits
     *    ([walkLimits]), as [OpenedKind.UNCHECKED]: what cannot be told is asked about, like a path that
     *    [keyOf] cannot resolve. A failure of any kind in all this is the same item for [key].
     *
     * In that order, and a key may come twice (a link into a folder that is listed as one): the gate keeps
     * the first. Not the folder itself: the gate asks about it separately, and a workspace file's members
     * are its own. [name] is what the question calls the folder.
     *
     * Reads the disk, a good part of a repository when it is large: off the main thread, and the walk
     * is bounded ([WalkLimits]). Never throws.
     */
    fun untrustedWith(key: String, name: String, path: String = key): List<Opened> = try {
        val projects = projectsKey()
        val folders = ArrayList<Opened>()
        val files = ArrayList<Opened>()
        val links = ArrayList<Opened>()
        val unchecked = ArrayList<Opened>()
        // The folders to read for links, each once and on its own allowance, with the name it goes under.
        val pending = ArrayDeque<Pair<String, String>>()
        var projectsOpen = false

        // The projects directory is trusted as that path alone, so a link that leads to it, or to a folder
        // that holds it, is a link to a place that opens everything in it, never to a trusted one: its
        // folders and files are asked about once, named under the link, and each folder is read as the
        // folder it is.
        fun openProjects(under: String) {
            projectsOpen = true
            val inside = projectsFolders(projects, under)
            inside.filterNot { isTrustedKey(it.second) }.mapTo(folders) { Opened(it.first, it.second) }
            projectsFilesItem(projects)?.let(files::add)
            inside.forEach { (label, folderKey) -> if (folderKey != projects) pending.addLast(folderKey to label) }
        }

        projectsLabel(key, projects)?.let(::openProjects)
        if (key.startsWith('/') && key != projects) pending.addFirst(key to name)
        val read = HashSet<String>()
        var left = walkLimits.maxTotal
        while (pending.isNotEmpty()) {
            val (root, label) = pending.removeFirst()
            if (!read.add(root)) continue
            // A folder that finds none of the total left is not read at all, and is unchecked like one that ran out.
            val walk = if (left <= 0) null else walkForLinks(root, minOf(walkLimits.maxEntries, left), walkLimits.maxDepth, ::keyOf) {
                it != projects && !holdsProjects(it) && isTrustedKey(it)
            }
            left -= walk?.examined ?: 0
            walk?.links?.forEach { (below, target) ->
                val down = if (target == projects) "" else wayDownTo(projects, target)
                if (down != null && !projectsOpen) openProjects("$label/$below/$down")
                if (target != projects && !isTrustedKey(target)) {
                    links += Opened("$label/$below", ExactFolder.keyFor(target), OpenedKind.LINK)
                }
            }
            val marker = UncheckedFolder.keyFor(root)
            if ((walk == null || !walk.complete) && !isTrustedKey(marker)) unchecked += Opened(label, marker, OpenedKind.UNCHECKED)
        }
        folders + files + untrustedAbove(path, key) + links + unchecked
    } catch (_: Exception) {
        listOf(Opened(name, UncheckedFolder.keyFor(key), OpenedKind.UNCHECKED)).filterNot { isTrustedKey(it.key) }
    }

    /**
     * Whether opening the folder [path] asks nothing: it [isTrusted] and nothing that opens with it is
     * untrusted ([untrustedWith]). The gate asks about a folder exactly when this is false, and patch
     * 0056 asks it through the bridge before a folder joins an open workspace in place. Reads the
     * disk: off the main thread. Never throws: a failure to tell asks.
     */
    fun opensWithoutQuestion(path: String): Boolean = try {
        val key = keyOf(path)
        (isTrustedKey(key) || isUntitledWorkspaceFile(key)) && untrustedWith(key, File(path).name, path).isEmpty()
    } catch (_: Exception) {
        false
    }

    /**
     * The label the folders of the projects directory go under in a question about [key]: empty for the
     * directory itself, `<link name>/` for a folder with a link to it directly in it, and the way down to
     * it (`projects/`) for a folder that holds it. Null where none of them opens with [key].
     */
    private fun projectsLabel(key: String, projects: String): String? = when {
        key == projects -> ""
        !key.startsWith('/') -> null
        else -> wayDownTo(projects, key) ?: listed(key).firstOrNull { leadsToProjects(it, projects) }?.let { it.name + "/" }
    }

    /** The path from the folder [key] down to [projects], ending in a slash, or null where [key] does not hold it. */
    private fun wayDownTo(projects: String, key: String): String? {
        val prefix = if (key.endsWith('/')) key else "$key/"
        return if (key.startsWith('/') && projects.startsWith(prefix)) projects.removePrefix(prefix) + "/" else null
    }

    /** An entry that cannot be told from a link is followed too: [keyOf] is the system's own resolution. */
    private fun leadsToProjects(entry: File, projects: String) =
        runCatching { isLink(entry) }.getOrDefault(true) && keyOf(entry.path) == projects

    /**
     * The folders that open with the projects directory, trusted or not, each as its name under [under] and
     * its key, one per key, in name order: its entries that are directories, links to directories included,
     * and not its own `.vscode` where that is a directory of its own.
     */
    private fun projectsFolders(projects: String, under: String): List<Pair<String, String>> {
        val found = LinkedHashMap<String, String>()
        for (child in listed(projects)) {
            if (child.name == ".vscode" && !isLink(child)) continue
            if (!child.isDirectory) continue
            found.putIfAbsent(keyOf(child.path), under + child.name)
        }
        return found.map { (folderKey, name) -> name to folderKey }
    }

    /** The configuration files directly in the projects directory, as one item, unless there are none or they are trusted as they are. */
    private fun projectsFilesItem(projects: String): Opened? {
        val directory = File(projects)
        val names = ProjectsConfigFiles.presentIn(directory)
        if (names.isEmpty()) return null
        val filesKey = ProjectsConfigFiles.keyFor(directory, names)
        return if (isTrustedKey(filesKey)) null else Opened(names.joinToString(", "), filesKey, OpenedKind.FILES)
    }

    /**
     * What lies in the folders above the one at [path], whose key is [key], and is run for the files in it,
     * the nearest first: the configuration files the tools look for up the tree
     * ([ProjectsConfigFiles.reachingBelow]), each for what is in it ([ExactFile]), and a folder of packages,
     * where they find themselves. The folders above [path] as it is written count, which is how the editor
     * names the files it hands the tools, and those above the place it leads to. A folder that is trusted
     * answers for what is in it, and so does one of the app's own ([ownTrees]), whose files the editor opens as
     * the definitions of a language. The projects directory is trusted as that path alone, so the answer for its
     * own files counts there ([projectsFilesItem]), or the one for the file. [alone] adds what belongs to a file
     * only while no folder is open ([projectOf]).
     *
     * Reads a few names in each folder above, so it is cheap enough to ask often. Off the main thread all the same.
     */
    fun untrustedAbove(path: String, key: String = keyOf(path), alone: Boolean = false): List<Opened> {
        if (!path.startsWith('/')) return emptyList()
        val projects = projectsKey()
        val found = ArrayList<Opened>()
        val read = HashSet<String>()
        for (start in listOf(File(path).toPath().normalize().toString(), key)) {
            for (above in generateSequence(parentOf(start), ::parentOf)) {
                val directory = File(keyOf(above))
                val isProjects = directory.path == projects
                if (!read.add(directory.path) || !isProjects && (isTrustedKey(directory.path) || isOwn(directory.path))) continue
                val under = if (isProjects) "~/projects" else above.trimEnd('/')
                if (!isProjects || projectsFilesItem(projects) != null) {
                    ProjectsConfigFiles.reachingBelow(directory)
                        .mapTo(found) { Opened("$under/$it", ExactFile.keyFor(File(directory, it)), OpenedKind.ABOVE) }
                }
                val packages = File(directory, "node_modules")
                if (packages.isDirectory) found += Opened("$under/node_modules", keyOf(packages.path), OpenedKind.ABOVE)
                if (alone) found += projectOf(directory, under)
            }
        }
        return found.filterNot { isTrustedKey(it.key) }
    }

    /**
     * What [directory], named [under], makes of a file below it while no folder is open: Git then opens the
     * repository the file is in and runs the programs its configuration names, where it only offers to with a
     * folder open, and Python starts the interpreter that a `.jedi/project.json` names. A repository is a
     * `.git` directory, a `.git` file that points at one, or a directory laid out like one, which Git takes for
     * a repository without any `.git`. Each counts, not the nearest alone: Git passes over one that is not valid.
     */
    private fun projectOf(directory: File, under: String): List<Opened> {
        val found = ArrayList<Opened>()
        fun has(name: String) = File(directory, name).let { it.exists() || isLink(it) }
        val git = File(directory, ".git")
        if (git.isDirectory) found += Opened("$under/.git", keyOf(git.path), OpenedKind.ABOVE)
        if (git.isFile) found += Opened("$under/.git", ExactFile.keyFor(git), OpenedKind.ABOVE)
        if (has("HEAD") && (has("refs") || has("commondir"))) {
            found += Opened(under.ifEmpty { "/" }, ExactFolder.keyFor(directory.path), OpenedKind.ABOVE)
        }
        val python = File(directory, ".jedi/project.json")
        if (python.isFile) found += Opened("$under/.jedi/project.json", ExactFile.keyFor(python), OpenedKind.ABOVE)
        return found
    }

    private val ownKeys by lazy { ownTrees().map(::keyOf) }

    /** [key] is a folder of the app's own, or lies in one: what is in them runs whatever is open. */
    private fun isOwn(key: String): Boolean = ownKeys.any { key == it || key.startsWith("$it/") }

    /**
     * Whether the file at [path] opens with nothing to ask about: nothing that is run for it is untrusted
     * ([untrustedAbove]). [alone] while no folder is open. A folder that is open and trusted answers for the
     * files in it. Never throws: a failure to tell is a no.
     */
    fun fileOpensWithoutQuestion(path: String, alone: Boolean): Boolean = try {
        untrustedAbove(path, alone = alone).isEmpty()
    } catch (_: Exception) {
        false
    }

    /** The entries of the directory [path] in name order, and none for one that cannot be listed. */
    private fun listed(path: String): List<File> = File(path).listFiles()?.sortedBy { it.name }.orEmpty()

    /** Remembers [path], and everything under it. */
    fun trust(path: String) = trustKey(keyOf(path))

    /**
     * [trust] for a path whose [keyOf] is already [key], or for a key of the other kinds an answer is
     * kept under. The answer for a set of files ([ProjectsConfigFiles.isKey]), or for one file
     * ([ExactFile]), replaces the one for them as they were: it is for what is in them, and an edit asks again.
     */
    fun trustKey(key: String) {
        // Not the projects root: see the class comment.
        if (key == projectsKey()) return
        synchronized(lock) {
            val kept = stored().filterNot {
                ProjectsConfigFiles.isKey(key) && ProjectsConfigFiles.isKey(it) ||
                    ExactFile.isKey(key) && ExactFile.isKey(it) && ExactFile.pathOf(it) == ExactFile.pathOf(key)
            }
            prefs.edit { putStringSet(KEY_TRUSTED, kept.toSet() + key) }
        }
    }

    /** [key] is a folder that holds the projects directory, one whose trust would pass down to every folder in it. */
    private fun holdsProjects(key: String): Boolean = wayDownTo(projectsKey(), key) != null

    /**
     * The key of the projects directory, resolved once: the directory is the app's own and does not
     * move while the process lives, and resolving it is a read of the disk that [isTrustedKey] must not
     * make on the main thread. Its first caller is off that thread: the gate on the interceptor's
     * thread, the device folder picker on an I/O thread, or, on a cold start, where `navigateToFolder`
     * asks on the main thread before any request has reached the gate, the I/O step of
     * `MainActivity.loadVSCode` that finds the folder to open.
     */
    @Volatile
    private var projectsKeyCache: String? = null

    private val rootCacheGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    internal fun projectsKey(): String = projectsKeyCache ?: run {
        val gen = rootCacheGeneration.get()
        val resolved = keyOf(projectsRoot())
        if (rootCacheGeneration.get() == gen) projectsKeyCache = resolved
        resolved
    }

    /** Clears cached root canonical spellings after the projects or mirrors directory is recreated. */
    internal fun invalidateRootCaches() {
        rootCacheGeneration.incrementAndGet()
        projectsKeyCache = null
        mirrorsSpellingsCache = null
    }

    /**
     * Re-resolves root canonical spellings off the main thread and swaps them atomically so
     * UI-thread trust checks never fall back to synchronous disk I/O after directory recreation.
     */
    internal fun refreshRootCachesOnIo() {
        val gen = rootCacheGeneration.incrementAndGet()
        val root = File(mirrorsRoot())
        val resolvedMirrors = runCatching {
            ownSpelling(root.toPath().normalize().toString()) to ownSpelling(root.canonicalPath)
        }.getOrNull()
        val resolvedProjects = runCatching { keyOf(projectsRoot()) }.getOrNull()
        if (rootCacheGeneration.get() == gen) {
            if (resolvedMirrors != null) mirrorsSpellingsCache = resolvedMirrors
            if (resolvedProjects != null) projectsKeyCache = resolvedProjects
        }
    }

    /**
     * Puts in what an earlier release already had in use, once, so that an update asks about nothing
     * the person was working in: the folders directly under the projects directory (and workspace
     * files there, which have no folder that would pass the trust down to them), every copy of a
     * device folder, and the folder that was open last; and the folders that each workspace file among
     * them opens ([workspaceMemberPaths]).
     *
     * Run from the launch repairs of the splash screen, which come before any editor and before
     * anything the person can make: lazily, at the first question, a repository cloned in the
     * terminal on a fresh install would count as already in use. On a fresh install there is nothing
     * to find, so nothing is trusted but what the app itself makes.
     *
     * The list and the mark are one transaction, written to the disk before this returns: all of it or
     * none, so a run that is interrupted does it again, and one that finds the mark does nothing. A
     * write that fails (a full disk) leaves the answer in memory for this process and the file as it
     * was, so the next launch does it again. Answers whether it seeded.
     */
    fun seedOnce(): Boolean = synchronized(lock) {
        if (prefs.getBoolean(KEY_SEEDED, false)) return@synchronized false
        val found = mutableSetOf<String>()
        // A link among them is left out: it leads somewhere this directory does not own, a whole
        // storage volume or a folder of downloads for one, and trusting what it leads to would trust
        // everything under that. It asks, once, when it or the projects directory is opened.
        // A workspace file opens its members, and the question about it now covers them, so a workspace that
        // was in use passes its members on too: otherwise the first open after the update would ask about
        // folders the person was working in.
        fun withMembers(path: String) {
            found += keyOf(path)
            if (path.endsWith(WORKSPACE_FILE_SUFFIX)) workspaceMemberPaths(path)?.forEach { found += keyOf(it) }
        }
        File(projectsRoot()).listFiles()?.filterNot(::isLink)?.forEach { child ->
            if (child.isDirectory || (child.name.endsWith(WORKSPACE_FILE_SUFFIX) && child.isFile)) {
                withMembers(child.path)
            }
        }
        File(mirrorsRoot()).listFiles()?.filterNot(::isLink)?.forEach { copy ->
            if (SafStorageManager.isMirrorDirectoryName(copy.name) && copy.isDirectory) found += keyOf(copy.path)
        }
        prefs.getString(MainActivity.KEY_LAST_FOLDER, null)?.takeIf { it.startsWith('/') }?.let(::withMembers)
        // The folder open last is very often the projects directory itself.
        found -= keyOf(projectsRoot())
        prefs.edit(commit = true) {
            putStringSet(KEY_TRUSTED, stored() + found)
            putBoolean(KEY_SEEDED, true)
        }
        // A count, never a path: this level is not gated on a debuggable build.
        Logger.i(TAG, "Trusted ${found.size} folder(s) the earlier release already had in use")
        true
    }

    private fun isLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    private fun stored(): Set<String> = prefs.getStringSet(KEY_TRUSTED, null) ?: emptySet()

    /**
     * [key] is stored, or lies under a key that is, or is a place trusted as itself alone ([ExactFolder]).
     * A stored folder that holds the projects directory covers itself and nothing under it ([holdsProjects]),
     * whoever stored it: an earlier release and the seed wrote such a key as any other.
     */
    private fun covered(key: String): Boolean {
        val trusted = stored()
        if (trusted.isEmpty()) return false
        if (key.startsWith('/') && ExactFolder.keyFor(key) in trusted) return true
        var current: String? = key
        while (current != null) {
            if (current in trusted && (current == key || !holdsProjects(current))) return true
            current = parentOf(current)
        }
        return false
    }

    private fun parentOf(key: String): String? {
        if (!key.startsWith('/') || key == "/") return null
        val cut = key.lastIndexOf('/')
        return if (cut <= 0) "/" else key.substring(0, cut)
    }

    /** The spelling of the data directory this record keeps, `/data/user/<n>/<package>`. */
    @SuppressLint("SdCardPath")
    private fun ownSpelling(path: String): String =
        dataDirectorySpellings(path).firstOrNull { it.startsWith("/data/user/") } ?: path

    /**
     * The keys of the folders trusted on their own that no other stored key holds, sorted: what Manage
     * Trusted Folders lists, so that forgetting any of them makes it ask again. A key under another
     * stays trusted by that one, and is listed once that one is forgotten, unless that one holds the
     * projects directory and passes nothing down. The projects directory is never among them, since it
     * is trusted without being stored.
     */
    fun trustedKeys(): List<String> = stored().let { all ->
        all.filter { key -> generateSequence(parentOf(key), ::parentOf).none { it in all && !holdsProjects(it) } }
    }.sorted()

    /**
     * Takes back the trust of [keys], spelled as [trustedKeys] answers them and never resolved again: a
     * key names what was trusted, wherever its path leads now. A folder under one of them asks again
     * unless another trusted folder still holds it. The projects directory stays trusted as itself,
     * and its next open asks about a folder in it that was forgotten.
     */
    fun forget(keys: Collection<String>) {
        synchronized(lock) {
            prefs.edit { putStringSet(KEY_TRUSTED, stored() - keys.toSet()) }
        }
    }

    companion object {
        private const val TAG = "WorkspaceTrust"

        /** The preferences file the workspace state, the port and the page colour share. */
        private const val PREFS = "vscodroid"

        private const val KEY_TRUSTED = "workspace_trusted_paths"
        private const val KEY_SEEDED = "workspace_trust_seeded"

        fun forApp(context: Context): WorkspaceTrust {
            val app = context.applicationContext ?: context
            return WorkspaceTrust(
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                { Environment.getProjectsDir(app) },
                { Environment.getSafMirrorsDir(app) },
                { Environment.getUntitledWorkspacesDir(app) },
                ownTrees = {
                    listOf(
                        Environment.getServerDir(app),
                        "${app.filesDir}/usr",
                        Environment.getExtensionsDir(app),
                        // Where TypeScript keeps the definitions it fetches for a JavaScript project's packages.
                        "${Environment.getHomeDir(app)}/.cache/typescript",
                    )
                },
            )
        }
    }
}
