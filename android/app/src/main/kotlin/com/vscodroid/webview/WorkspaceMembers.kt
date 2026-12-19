package com.vscodroid.webview

import com.vscodroid.setup.commentsBlanked
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/** Larger than any workspace file a person writes, and small enough to read on the interceptor's thread. */
internal const val MAX_WORKSPACE_FILE_BYTES = 1L shl 20

/**
 * The folders the `.code-workspace` file at [workspaceFile] opens, or null when it cannot be read as one.
 *
 * The question about a workspace has to cover what the workspace opens, and the file is the only place
 * that says so before the workbench runs. A file that is missing, too large, unreadable or not a JSON
 * object is null, which the gate answers by refusing to open it: what it would open cannot be checked.
 */
internal fun workspaceMemberPaths(workspaceFile: String): List<String>? {
    val file = File(workspaceFile)
    val text = try {
        if (!file.isFile || file.length() > MAX_WORKSPACE_FILE_BYTES) return null
        file.readText()
    } catch (_: Exception) {
        return null
    }
    return workspaceMembersOf(text, file.parent ?: "/")
}

/**
 * The members of the workspace document [text] whose file lies in [directory], resolved the way the
 * workbench resolves them (`toWorkspaceFolders` in upstream's `workspaces.ts`): an entry's `path` wins
 * over its `uri`; a relative path is taken from the workspace file's own directory; a `file` or
 * `vscode-remote` URI stands for its path; a URI of any other scheme is kept as it is written, so that
 * it is asked about under that text. A `folders` value that is not a list opens nothing (patch 0042),
 * and an entry that is neither is skipped, as the workbench skips it. Null for a document that is not
 * an object once its comments and trailing commas are taken out.
 */
internal fun workspaceMembersOf(text: String, directory: String): List<String>? {
    val root = try {
        JSONObject(jsonOfJsonc(text))
    } catch (_: Exception) {
        return null
    }
    val folders = root.opt("folders") as? JSONArray ?: return emptyList()
    val members = LinkedHashSet<String>()
    for (i in 0 until folders.length()) {
        val entry = folders.opt(i) as? JSONObject ?: continue
        val path = entry.opt("path")
        val uri = entry.opt("uri")
        when {
            path is String -> if (path.isNotEmpty()) members += resolvedMember(directory, path)
            uri is String -> memberOfUri(uri)?.let(members::add)
        }
    }
    return members.toList()
}

/**
 * [path] taken from [directory] unless it is absolute, with `.` and `..` resolved as text, as upstream's
 * `resolvePath` does. Like its `toPosixPath`, a path with no slash may separate with backslashes, and one
 * that starts with a drive letter is made absolute: `..\other` leaves the directory as `../other` does.
 */
private fun resolvedMember(directory: String, path: String): String {
    val slashed = if ('/' in path) path else path.replace('\\', '/')
    val posix = if (DRIVE_LETTER.containsMatchIn(slashed)) "/$slashed" else slashed
    val joined = if (posix.startsWith('/')) posix else "${directory.trimEnd('/')}/$posix"
    val parts = ArrayDeque<String>()
    for (segment in joined.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> parts.removeLastOrNull()
            else -> parts.addLast(segment)
        }
    }
    return "/" + parts.joinToString("/")
}

/** A drive letter at the start of a path, as upstream's `toPosixPath` tests for it. */
private val DRIVE_LETTER = Regex("^[a-zA-Z]:(/|$)")

/** Upstream's `URI.parse` pattern: scheme, authority, path, query, fragment. */
private val URI_PATTERN = Regex("""^(([^:/?#]+?):)?(//([^/?#]*))?([^?#]*)(\?([^#]*))?(#(.*))?""")

/** The path a `file` or `vscode-remote` URI names, made absolute; [uri] itself for any other scheme; null for none. */
private fun memberOfUri(uri: String): String? {
    if (uri.isEmpty()) return null
    val match = URI_PATTERN.find(uri) ?: return uri
    val scheme = match.groupValues[2].lowercase()
    if (scheme != "file" && scheme != "vscode-remote") return uri
    val path = percentDecoded(match.groupValues[5])
    return if (path.startsWith('/')) path else "/$path"
}

/** %XX sequences decoded as UTF-8, any other text and any malformed sequence left as written. */
private fun percentDecoded(text: String): String {
    if ('%' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (text[i] != '%') {
            out.append(text[i++])
            continue
        }
        val bytes = ByteArrayOutputStream()
        var j = i
        while (j + 2 < text.length && text[j] == '%' && text[j + 1].isHex() && text[j + 2].isHex()) {
            bytes.write(text.substring(j + 1, j + 3).toInt(16))
            j += 3
        }
        if (j == i) {
            out.append(text[i++])
        } else {
            out.append(bytes.toByteArray().toString(Charsets.UTF_8))
            i = j
        }
    }
    return out.toString()
}

private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * [text] as strict JSON: a leading byte order mark, the comments ([commentsBlanked]) and every comma
 * that only closes a list or an object taken out, which is what upstream's JSONC parser accepts beyond
 * JSON. Strings are walked whole, so a comma or a slash inside one is left as it is.
 */
internal fun jsonOfJsonc(text: String): String {
    val blanked = commentsBlanked(text.removePrefix("\uFEFF"))
    val out = StringBuilder(blanked.length)
    var i = 0
    while (i < blanked.length) {
        val c = blanked[i]
        if (c == '"') {
            val end = stringEnd(blanked, i)
            if (end < 0) {
                throw IllegalArgumentException("Unterminated JSON string")
            }
            out.append(blanked, i, end + 1)
            i = end + 1
            continue
        }
        if (c == ',' ) {
            var next = i + 1
            while (next < blanked.length && isJsoncSpace(blanked[next])) next++
            if (next < blanked.length && (blanked[next] == '}' || blanked[next] == ']')) {
                i++
                continue
            }
        }
        if (c == '\u2028' || c == '\u2029') {
            out.append('\n')
            i++
            continue
        }
        if (isJsoncSpace(c)) {
            out.append(if (c == '\n' || c == '\r' || c == '\t') c else ' ')
            i++
            continue
        }
        if (c !in "{}[]:,.-+0123456789eEtrufalsn") {
            // Android's org.json.JSONTokener accepts single-quoted strings ('...'), `#` line
            // comments, and `;`/`=` separators that VS Code's JSONC parser rejects/skips differently.
            // Fail closed on any token outside strict RFC 8259 JSON so folders cannot be hidden.
            throw IllegalArgumentException("Unexpected character outside JSON string")
        }
        out.append(c)
        i++
    }
    return out.toString()
}

private fun isJsoncSpace(c: Char): Boolean =
    c.isWhitespace() || c == '\u00A0' || c == '\u2007' || c == '\u200B' || c == '\u202F' || c == '\uFEFF'

/** The offset of the quote that closes the string opening at [start], or -1 when it never does. */
private fun stringEnd(text: String, start: Int): Int {
    var i = start + 1
    while (i < text.length) {
        val c = text[i]
        if (c.code < 0x20) {
            // RFC 8259 forbids unescaped control characters (including CR/LF) inside strings;
            // VS Code's JSONC scanner terminates strings at CR/LF while org.json spans lines.
            throw IllegalArgumentException("Unescaped control character inside JSON string")
        }
        when (c) {
            '\\' -> {
                if (i + 1 >= text.length) return -1
                if (text[i + 1].code < 0x20) {
                    throw IllegalArgumentException("Unescaped control character in JSON escape")
                }
                i++
            }
            '"' -> return i
        }
        i++
    }
    return -1
}
