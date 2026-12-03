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
 *    in the terminal) are exactly the ones to ask about;
 *  - what an earlier release already had in use, put in once by [seedOnce];
 *  - a folder under one that is trusted (inheritance);
 *  - the file of an untitled workspace ([isUntitledWorkspaceFile]), never the folders it opens.
 *
 * A trust is kept per canonical path ([keyOf]), in the preferences file the rest of the workspace
 * state shares, which a backup leaves out, so a restore onto another phone starts asking again. It is
 * taken back by [forget], which Manage Trusted Folders calls, or by clearing the app's data.
 */
internal class WorkspaceTrust(
    private val prefs: SharedPreferences,
    private val projectsRoot: () -> String,
    private val mirrorsRoot: () -> String,
    private val untitledRoot: () -> String? = { null },
) {
    private val lock = Any()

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
            val written = ownSpelling(File(mirrorsRoot()).toPath().normalize().toString())
            val canonical = ownSpelling(File(mirrorsRoot()).canonicalPath)
            SafStorageManager.mirrorSpelling(SafStorageManager.mirrorSpelling(real, canonical), written)
        } catch (_: Exception) {
            // A path the platform cannot spell (a NUL, a loop): its own text, which only ever asks
            // more often than it should.
            path
        }
    }

    /**
     * Whether [path] itself needs no question: it is trusted, or it is an untitled workspace's file
     * ([isUntitledWorkspaceFile]). The folders a workspace file opens are the gate's to check. Never
     * throws: a failure to tell asks.
     */
    fun isTrusted(path: String): Boolean = try {
        val key = keyOf(path)
        isTrustedKey(key) || isUntitledWorkspaceFile(key)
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

    /** Remembers [path], and everything under it. */
    fun trust(path: String) = trustKey(keyOf(path))

    /** [trust] for a path whose [keyOf] is already [key]. */
    fun trustKey(key: String) {
        // Not the projects root: see the class comment.
        if (key == projectsKey()) return
        synchronized(lock) {
            prefs.edit { putStringSet(KEY_TRUSTED, stored() + key) }
        }
    }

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

    internal fun projectsKey(): String = projectsKeyCache ?: keyOf(projectsRoot()).also { projectsKeyCache = it }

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
        // everything under that. It asks, once, when it is opened.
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

    /** [key] is stored, or lies under a key that is. */
    private fun covered(key: String): Boolean {
        val trusted = stored()
        if (trusted.isEmpty()) return false
        var current: String? = key
        while (current != null) {
            if (current in trusted) return true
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
     * stays trusted by that one, and is listed once that one is forgotten. The projects directory is
     * never among them, since it is trusted without being stored.
     */
    fun trustedKeys(): List<String> = stored().let { all -> all.filter { key -> generateSequence(parentOf(key), ::parentOf).none { it in all } } }.sorted()

    /**
     * Takes back the trust of [keys], spelled as [trustedKeys] answers them and never resolved again: a
     * key names what was trusted, wherever its path leads now. A folder under one of them asks again
     * unless another trusted folder still holds it, and the projects directory stays trusted.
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
            )
        }
    }
}
