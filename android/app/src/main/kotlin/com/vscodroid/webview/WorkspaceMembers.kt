package com.vscodroid.webview

import com.vscodroid.setup.commentsBlanked
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Larger than any workspace file a person writes, and small enough to read on the interceptor's thread. */
internal const val MAX_WORKSPACE_FILE_BYTES = 1L shl 20

/** Deeper than any settings a person writes; org.json goes a call deeper for each level, on the interceptor's stack. */
private const val MAX_NESTING = 500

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
 * an object once its comments and trailing commas are taken out, or that the workbench may read another way.
 */
internal fun workspaceMembersOf(text: String, directory: String): List<String>? = try {
    membersIn(JSONObject(jsonOfJsonc(text)), directory)
} catch (_: Exception) {
    null
}

private fun membersIn(root: JSONObject, directory: String): List<String> {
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

/**
 * The path a `file` or `vscode-remote` URI names, made absolute; [uri] itself for any other scheme; null for none.
 * A URI without a scheme is a `file` one, as upstream's `URI.parse` makes it.
 */
private fun memberOfUri(uri: String): String? {
    if (uri.isEmpty()) return null
    val match = URI_PATTERN.find(uri) ?: return uri
    val scheme = match.groupValues[2].lowercase().ifEmpty { "file" }
    if (scheme != "file" && scheme != "vscode-remote") return uri
    val path = percentDecoded(match.groupValues[5])
    return if (path.startsWith('/')) path else "/$path"
}

/**
 * %XX sequences decoded as UTF-8, and any other text left as written. A run of them that is not UTF-8 throws:
 * the workbench keeps a part of such a run as text, and what it opens then is not what this would name.
 */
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
        while (j + 2 < text.length && text[j] == '%' && text[j + 1].isAlphanumeric() && text[j + 2].isAlphanumeric()) {
            bytes.write(text.substring(j + 1, j + 3).toInt(16))
            j += 3
        }
        if (j == i) {
            out.append(text[i++])
        } else {
            out.append(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())))
            i = j
        }
    }
    return out.toString()
}

private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** What upstream's `percentDecode` takes for a sequence after a percent sign, hexadecimal or not. */
private fun Char.isAlphanumeric(): Boolean = this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z'

/**
 * [text] as strict JSON: a leading byte order mark, the comments ([commentsBlanked]) and every comma
 * that only closes a list or an object taken out, which is what upstream's JSONC parser accepts beyond
 * JSON. Strings are walked whole, so a comma or a slash inside one is left as it is. Throws for a document
 * that org.json would read another way than the workbench, or could not read without running out of stack.
 */
internal fun jsonOfJsonc(text: String): String {
    val blanked = commentsBlanked(text.removePrefix("\uFEFF"))
    val out = StringBuilder(blanked.length)
    var i = 0
    var depth = 0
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
        if (c in "{}[]:,") {
            if (c == '{' || c == '[') depth++
            if (c == '}' || c == ']') depth--
            if (depth > MAX_NESTING) throw IllegalArgumentException("Nested too deep")
            out.append(c)
            i++
            continue
        }
        // Android's org.json.JSONTokener accepts single-quoted strings ('...'), `#` line comments, `;`/`=`
        // separators and any bare word, which VS Code's JSONC parser rejects/skips differently: it drops a
        // value that is no literal and keeps the one its key had before.
        // Fail closed on any token outside strict RFC 8259 JSON so folders cannot be hidden.
        var end = i
        while (end < blanked.length && blanked[end] !in "{}[]:,\"" && !isJsoncSpace(blanked[end])) end++
        if (!JSON_LITERAL.matches(blanked.substring(i, end))) {
            throw IllegalArgumentException("Unexpected token outside JSON string")
        }
        out.append(blanked, i, end)
        i = end
    }
    return out.toString()
}

/** A JSON value that is no string, list or object. `[0-9]`, because `\d` takes the digits of every script on Android. */
private val JSON_LITERAL = Regex("true|false|null|-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")

/** What upstream's scanner passes over between tokens (`isWhitespace` and `isLineBreak` in its `json.ts`), and nothing else. */
private fun isJsoncSpace(c: Char): Boolean =
    c in " \t\u000B\u000C\n\r\u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF" || c in '\u2000'..'\u200B'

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
                // Any other escape is dropped by VS Code's scanner, while org.json keeps its letter.
                val digits = if (text[i + 1] == 'u') 4 else 0
                if (text[i + 1] !in "\"\\/bfnrtu" || i + 1 + digits >= text.length || !(1..digits).all { text[i + 1 + it].isHex() }) {
                    throw IllegalArgumentException("Not an escape of JSON")
                }
                i += 1 + digits
            }
            '"' -> return i
        }
        i++
    }
    return -1
}
