package com.vscodroid.webview

import com.vscodroid.WorkbenchSelection
import com.vscodroid.workbenchSelection

/**
 * A folder waiting for the person's answer. [url] is the address the workbench asked for, token
 * and all: kept in memory for the load that follows a yes, never logged.
 *
 * [key] names the question: the address's own folder or workspace file. [untrusted] is every key a yes
 * records, worked out off the main thread: the target when it is not trusted, and what opens with it and
 * is not ([WorkspaceTrust.untrustedWith]): a workspace's members, the folders in the projects directory,
 * the projects directory's configuration files, what is run from the folders above, the links that lead
 * out of a folder, and the folders the walk for links could not finish. [members], [files], [above],
 * [links] and [unchecked] are the names of those, for the question to say what a yes trusts: at most
 * [MAX_QUESTION_FOLDERS] of them in all, and the load that a yes permits asks about the rest. What lies
 * above is named by its path. A link is named by its path in the folder and the place it leads to
 * (`app/vendor -> /storage/emulated/0/Download`), which is what a yes trusts and nothing under it. A
 * workspace file that cannot be read ([readable] false) cannot be checked and is not offered: the only
 * answer is no.
 */
internal class WorkspaceQuestion(
    val key: String,
    val path: String,
    val name: String,
    val url: String,
    val untrusted: List<String> = listOf(key),
    val members: List<String> = emptyList(),
    val workspace: Boolean = false,
    val readable: Boolean = true,
    val files: List<String> = emptyList(),
    val above: List<String> = emptyList(),
    val links: List<String> = emptyList(),
    val unchecked: List<String> = emptyList(),
) {
    /** Stable signature of the dialog's visible content so refreshed details update the dialog. */
    fun dialogSignature(): String = buildString {
        append(key).append('\u0000')
        append(name).append('\u0000')
        append(readable).append('\u0000')
        append(workspace).append('\u0000')
        append(untrusted.joinToString("\u0001")).append('\u0000')
        append(members.joinToString("\u0001")).append('\u0000')
        append(files.joinToString("\u0001")).append('\u0000')
        append(above.joinToString("\u0001")).append('\u0000')
        append(links.joinToString("\u0001")).append('\u0000')
        append(unchecked.joinToString("\u0001"))
    }
}

/**
 * Holds the load of a folder the person has not trusted, asks, and acts on the answer.
 *
 * The place for this is the request, not the page. `VSCodroidWebViewClient.shouldInterceptRequest`
 * sees the main-frame request of every route that opens a folder (a navigation of the app, the
 * workbench's own Open Folder and Open Recent, a clone opened afterwards, the command line tool, a
 * workspace file, a reload) before one byte of the workbench is served: answered with a bare page, the
 * workbench never starts and never receives the connection token. A hook on the page's start would race
 * the first scripts of the page it is meant to stop.
 *
 * The decision is a function of the address, the record ([WorkspaceTrust]) and, for a workspace, the
 * folders its file lists ([workspaceMemberPaths]), so a request that is
 * seen twice, as a redirect or a reload is, gets the same answer both times, and the one question is
 * kept: a second request for the same folder changes nothing on screen, except that the question then
 * carries the newest address (a restart of the server has replaced the token meanwhile).
 *
 * A question belongs to the bare page that was answered for it. It ends with that page: when the
 * person answers, when a request that goes through replaces the page, and when the screen drops it
 * (an error page, the loading page, the screen going away). A process that ends takes it with the
 * page, and the folder is asked about again when the person opens it again.
 *
 * Which thread: [hold] runs on the interceptor's thread; everything else, including the effects of an
 * answer, on the main thread.
 *
 * Public, with all but [isHeldDocument] internal, and not by preference: it is the type of a parameter
 * of the public constructor of the client, and Kotlin refuses an internal type in a public signature.
 */
class WorkspaceGate internal constructor(
    private val trust: WorkspaceTrust,
    private val nameOf: (String) -> String,
    private val host: Host,
    private val membersOf: (String) -> List<String>? = ::workspaceMemberPaths,
) {
    /** What the screen does for the gate. */
    internal interface Host {
        /** A question is waiting, changed or gone: show, keep or take down its dialog. Any thread. */
        fun raise()

        /** Loads [url], whose folder is trusted now. Main thread. */
        fun load(url: String)

        /** The person said no: the empty window, with no folder recorded as open. Main thread. */
        fun openEmptyWindow()
    }

    private val lock = Any()
    private var pending: WorkspaceQuestion? = null

    /** The address, without its fragment, of the bare page this gate last served, while it is the page. */
    @Volatile
    private var held: String? = null

    /**
     * Whether the request for [url], which opens [target] (null: not a folder or a workspace), must
     * wait for an answer. True means the caller answers it with the bare page; the question is raised.
     * Never throws: this runs on the interceptor's thread, where a throw takes the app down.
     */
    internal fun hold(url: String, target: WorkbenchSelection?): Boolean {
        val question = target?.let { questionFor(url, it) }
        if (question == null) {
            // A request that goes through is a document that is not the bare page, which is also the
            // load that follows a yes. A question still waiting belonged to the page it replaced.
            val stale = synchronized(lock) {
                held = null
                (pending != null).also { pending = null }
            }
            if (stale) host.raise()
            return false
        }
        synchronized(lock) {
            held = url.substringBefore('#')
            pending = question
        }
        host.raise()
        return true
    }

    /**
     * The question opening [target] needs, or null when it needs none.
     *
     * A folder needs one when it is not trusted, or when something that opens with it is not
     * ([WorkspaceTrust.untrustedWith]: the projects directory, which is trusted as itself, opens every
     * folder in it and runs its configuration files, and a link deeper in any folder that leads out of it
     * opens what it leads to): exactly when [WorkspaceTrust.opensWithoutQuestion] is false. A workspace
     * needs one when its file (unless it is an untitled workspace's, [WorkspaceTrust.isUntitledWorkspaceFile])
     * or any folder it opens is not trusted, each member counting what opens with it: the workbench
     * starts every member with the page, so answering for the file alone would let a folder nobody was
     * asked about run its configuration. A workspace file that cannot be read needs one whatever the
     * record says, and that question has no yes. Works out every key here, on the interceptor's thread,
     * so that neither the screen nor the answer follows a link on the main thread.
     */
    private fun questionFor(url: String, target: WorkbenchSelection): WorkspaceQuestion? {
        val key = trust.keyOf(target.value)
        val workspace = target.kind == "workspace"
        val untrusted = mutableListOf<String>()
        // An untitled workspace's file is the workbench's own; the folders it opens are still asked about.
        if (!trust.isTrustedKey(key) && !trust.isUntitledWorkspaceFile(key)) untrusted += key
        // What opens with the target and is not trusted, by the name the question gives it and its key.
        var opened = emptyList<Opened>()
        var readable = true
        if (workspace) {
            val members = try {
                membersOf(target.value)
            } catch (_: Exception) {
                null
            }
            if (members == null) {
                readable = false
            } else {
                opened = members.flatMap { member ->
                    val memberKey = trust.keyOf(member)
                    val memberName = displayName(member)
                    val itself = if (trust.isTrustedKey(memberKey)) emptyList() else listOf(Opened(memberName, memberKey))
                    itself + trust.untrustedWith(memberKey, memberName, member)
                }
            }
        } else {
            opened = trust.untrustedWith(key, displayName(target.value), target.value)
        }
        // A yes records what the question names and nothing more, so everything is named in full, up to a
        // number that keeps the dialog a dialog; the load the yes permits asks about the rest.
        val named = opened.distinctBy { it.key }.filter { it.key !in untrusted }.take(MAX_QUESTION_FOLDERS)
        untrusted += named.map { it.key }
        if (readable && untrusted.isEmpty()) return null
        fun namesOf(kind: OpenedKind) = named.filter { it.kind == kind }
        return WorkspaceQuestion(
            key = key,
            path = target.value,
            name = displayName(target.value),
            url = url,
            untrusted = untrusted,
            members = namesOf(OpenedKind.FOLDER).map { it.name },
            workspace = workspace,
            readable = readable,
            files = namesOf(OpenedKind.FILES).flatMap { ProjectsConfigFiles.namesIn(it.key) },
            above = namesOf(OpenedKind.ABOVE).map { it.name },
            // The folder's names are cut so that they cannot push the place the link leads to out of sight.
            links = namesOf(OpenedKind.LINK).map { "${questionName(it.name, it.name)} -> ${ExactFolder.pathOf(it.key)}" },
            unchecked = namesOf(OpenedKind.UNCHECKED).map { it.name },
        )
    }

    /**
     * Whether the page at [url], which opens [target], would be asked about if it loaded now: the rule of
     * [hold], with nothing held or raised. A page that is open does not go through [hold] again when a folder
     * arrives in the projects directory, so the screen asks this then, and reloads the page when it is true.
     * Reads the disk: off the main thread. Never throws.
     */
    internal fun asksAbout(url: String, target: WorkbenchSelection): Boolean = questionFor(url, target) != null

    /**
     * Whether a folder above one that [target] opens holds something [asksAbout] would name
     * ([WorkspaceTrust.untrustedAbove]). It reads neither the folder nor its links, so the screen asks this
     * each time its window gets the focus. Reads the disk: off the main thread. Never throws.
     */
    internal fun asksAboutAbove(target: WorkbenchSelection): Boolean = try {
        val folders = if (target.kind == "workspace") membersOf(target.value).orEmpty() else listOf(target.value)
        folders.any { trust.untrustedAbove(it).isNotEmpty() }
    } catch (_: Exception) {
        false
    }

    private fun displayName(path: String): String = try {
        nameOf(path)
    } catch (_: Exception) {
        path
    }

    /**
     * Whether [url] is the page this gate answered a request with. Its load must not be taken for the
     * workbench: no folder is recorded from it, and nothing of the bridge is handed to it. Compared
     * without the fragment, which the interceptor's address may not carry and the page's does.
     */
    fun isHeldDocument(url: String?): Boolean = url != null && url.substringBefore('#') == held

    /** The question waiting, if any. */
    internal fun question(): WorkspaceQuestion? = synchronized(lock) { pending }

    /**
     * The answer to [shown], the question the dialog put on screen: ignored when no question about its key
     * is waiting (an answer from a dialog that another question has replaced, or a second tap). A yes is
     * recorded before the load it permits, for what [shown] named, by the keys worked out when it was
     * asked, and loads the newest address waiting. A question asked again meanwhile with more to trust (its
     * workspace file changed under the dialog) gets nothing more from that yes: its load asks about the
     * rest. A yes to a workspace that could not be read is a no: nothing was offered to say yes to.
     */
    internal fun answer(shown: WorkspaceQuestion, trusted: Boolean) {
        val question = synchronized(lock) {
            pending?.takeIf { it.key == shown.key }?.also {
                pending = null
                held = null
            }
        } ?: return
        if (trusted && shown.readable) {
            shown.untrusted.forEach { if (!trust.isTrustedKey(it)) trust.trustKey(it) }
            host.load(question.url)
        } else {
            host.openEmptyWindow()
        }
    }

    /** Whether everything [question] asks about is trusted meanwhile, by the keys it carries: no disk. */
    internal fun answeredMeanwhile(question: WorkspaceQuestion): Boolean =
        question.readable && question.untrusted.all(trust::isTrustedKey)

    /** The question and the bare page are no longer the screen's: an error page replaced them, or the screen is leaving. */
    internal fun drop() {
        synchronized(lock) {
            pending = null
            held = null
        }
    }

    companion object {
        /**
         * The folder or workspace a main-frame address opens, from its still-encoded query, or null when
         * it opens neither: the empty window and a bare address are not workspaces. The workbench reads
         * the last of `folder`, `workspace` and `ew`, and so does [workbenchSelection].
         */
        internal fun targetOf(encodedQuery: String?): WorkbenchSelection? =
            workbenchSelection(encodedQuery)?.takeIf { it.kind == "folder" || it.kind == "workspace" }
    }
}

/** What a screen does about the question the gate is holding. */
internal enum class QuestionAction {
    /** Leave the screen as it is. */
    NOTHING,

    /** Put the dialog up, taking down one about another folder. */
    SHOW,

    /** The folder was trusted meanwhile: answer yes, which loads the held address. */
    PROCEED,

    /** There is no question any more: take the dialog down. */
    DROP,
}

/**
 * Decides what the screen does with [question], as a value, so that the rules the dialog follows are
 * ones a test can name.
 *
 * With no question, a dialog still up ([shownKey]) goes, and otherwise nothing is done. A question for
 * a folder that is [trusted] meanwhile (a second route to it was answered first) is answered yes: the
 * bare page waiting for it has to go on. Nothing is shown while the screen cannot show a dialog
 * ([canShow] false: it is stopped or leaving, and the question waits for `onStart`), nor while
 * [otherDialogUp] (one dialog at a time: the question waits and is raised again when that one
 * closes), nor while the dialog on screen is already about this folder, which is what keeps a request
 * seen twice from putting up two. Otherwise it is shown.
 */
internal fun questionAction(
    question: WorkspaceQuestion?,
    trusted: Boolean,
    canShow: Boolean,
    shownKey: String?,
    otherDialogUp: Boolean = false,
    shownSignature: String? = null,
): QuestionAction = when {
    question == null -> if (shownKey != null) QuestionAction.DROP else QuestionAction.NOTHING
    trusted -> QuestionAction.PROCEED
    !canShow || otherDialogUp -> QuestionAction.NOTHING
    shownKey == question.key && (shownSignature == null || shownSignature == question.dialogSignature()) -> QuestionAction.NOTHING
    else -> QuestionAction.SHOW
}

/** The longest folder name a question carries, in characters. */
internal const val MAX_QUESTION_NAME = 80

/**
 * The most things one question names (folders, files, links and unchecked folders together), and so the
 * most one yes trusts besides its target.
 */
internal const val MAX_QUESTION_FOLDERS = 20

/**
 * The folders a question names, as its message lists them: each name cleaned and cut on its own
 * ([questionName]), the list never, since a yes trusts every folder in it.
 */
internal fun questionFolderList(names: List<String>): String = names.joinToString(", ") { questionName(it, it) }

/** The paths a question names, each cleaned like a name and never cut: what tells two paths apart is often their end. */
internal fun questionPathList(paths: List<String>): String = paths.joinToString(", ", transform = ::cleaned)

/** [raw] on one line, and without the characters that turn the text around, see [questionName]. */
private fun cleaned(raw: String): String = raw
    .filterNot { it.code in 0x202A..0x202E || it.code in 0x2066..0x2069 || it.code in 0x200E..0x200F || it.code == 0x061C }
    .map { if (it.isISOControl() || it.code in 0x2028..0x2029) ' ' else it }
    .joinToString("")
    .trim()

/**
 * [raw] as the question calls a folder: the folder chooses its own name, and a dialog's title is no
 * place for a page. A control character or a line separator becomes a space; the characters that turn
 * the text around (the bidirectional embeddings, overrides, isolates and marks) are taken out, so that a
 * name cannot read as another; a name too long is cut and ends in an ellipsis. [fallback] stands for a
 * name that is nothing once cleaned.
 */
internal fun questionName(raw: String, fallback: String): String {
    val name = cleaned(raw).ifEmpty { fallback }
    return if (name.codePointCount(0, name.length) > MAX_QUESTION_NAME) {
        name.substring(0, name.offsetByCodePoints(0, MAX_QUESTION_NAME)) + "…"
    } else {
        name
    }
}
