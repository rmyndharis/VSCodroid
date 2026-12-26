package com.vscodroid.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Which folders a `.code-workspace` file opens, read the way the workbench reads them, so that the question
 * about the workspace covers them. Each case is one rule of upstream's `toWorkspaceFolders`, or one of the
 * ways a file that is not a workspace is refused.
 */
class WorkspaceMembersTest {

    @TempDir
    lateinit var temp: File

    private val dir = "/data/user/0/app/files/projects"

    private fun members(text: String) = workspaceMembersOf(text, dir)

    @Test
    fun `a relative path is taken from the workspace file's directory, an absolute one as written`() {
        assertEquals(
            listOf("$dir/ws-a", "/data/user/0/app/files/other", "/somewhere/else"),
            members("""{"folders": [{"path": "ws-a"}, {"path": "../other"}, {"path": "/somewhere/else"}]}"""),
        )
    }

    @Test
    fun `dot segments are resolved as text and cannot climb above the root`() {
        assertEquals(listOf("$dir/a", "/x"), members("""{"folders": [{"path": "./b/../a/."}, {"path": "../../../../../../x"}]}"""))
    }

    @Test
    fun `a path with no slash separates with backslashes and a drive letter is absolute, as the workbench reads them`() {
        // Read as one name, ..\other stayed inside the trusted directory while the workbench opened the sibling.
        assertEquals(
            listOf("/data/user/0/app/files/other", "$dir/sub/x", "/C:/data", "/d:", "$dir/a/..\\b"),
            members("""{"folders": [{"path": "..\\other"}, {"path": "sub\\x"}, {"path": "C:\\data"}, {"path": "d:"}, {"path": "a/..\\b"}]}"""),
        )
    }

    @Test
    fun `comments, trailing commas and a byte order mark are what the workbench accepts, and so are they here`() {
        val text = "\uFEFF{\n  // the folders\n  \"folders\": [\n    /* one */ {\"path\": \"ws-a\",},\n    {\"path\": \"ws-b\"},\n  ],\n}\n"
        assertEquals(listOf("$dir/ws-a", "$dir/ws-b"), members(text))
    }

    @Test
    fun `a comma or a slash inside a string is text`() {
        // Not a comment and not a closing comma; the doubled slash is one, as upstream's resolvePath makes it.
        assertEquals(listOf("$dir/a, / b ,]"), members("""{"folders": [{"path": "a, // b ,]"}]}"""))
    }

    @Test
    fun `a file and a vscode-remote uri stand for their paths, decoded, and any other scheme is kept as written`() {
        // `file:relative` has no leading slash, and the workbench adds one: every workspace folder is absolute.
        assertEquals(
            listOf("/data/one", "/data/two words", "memfs:/three", "/relative"),
            members(
                """{"folders": [{"uri": "file:///data/one"}, {"uri": "vscode-remote://localhost:1/data/two%20words"},
                   {"uri": "memfs:/three"}, {"uri": "file:relative"}]}""",
            ),
        )
    }

    @Test
    fun `a uri without a scheme is a file, as upstream's URI parse makes it`() {
        // Kept as written, the encoded dots stayed inside the trusted folder while the workbench opened its sibling.
        assertEquals(
            listOf("/data/trusted/../other", "/two words"),
            members("""{"folders": [{"uri": "/data/trusted/%2e%2e/other"}, {"uri": "two%20words"}]}"""),
        )
    }

    @Test
    fun `a uri whose percent encoding is not UTF-8 is refused, because the workbench keeps some of it as text`() {
        // To the workbench the first is /data/evil/trusted: one bad byte leaves the whole run undecoded.
        for (path in listOf("evil/%2e%2e%2f%BF/../trusted", "%C3", "%C3%28", "%ED%A0%80", "%2e%zz", "%g1")) {
            assertNull(members("""{"folders": [{"uri": "vscode-remote://localhost:1/data/$path"}]}"""), path)
        }
        // A percent sign that starts no sequence is text to both.
        assertEquals(listOf("/100%/a%", "/é"), members("""{"folders": [{"uri": "file:///100%/a%"}, {"uri": "file:///%C3%A9"}]}"""))
    }

    /** At [jsonOfJsonc] for the reason above it: a device's org.json goes one call deeper for each level, until the app dies. */
    @Test
    fun `a document nested too deep to read is refused before it is read`() {
        assertThrows(IllegalArgumentException::class.java) { jsonOfJsonc("{\"a\":" + "[".repeat(10_000)) }
        val deep = "[{\"a\":".repeat(100) + "1" + "}]".repeat(100)
        assertEquals("$deep,$deep,$deep", jsonOfJsonc("$deep,$deep,$deep"))
    }

    @Test
    fun `an entry's path wins over its uri, an empty path opens nothing, and a repeat is one member`() {
        assertEquals(
            listOf("$dir/a"),
            members("""{"folders": [{"path": "a", "uri": "file:///elsewhere"}, {"path": ""}, {"path": "a"}, {"name": "x"}, 7]}"""),
        )
    }

    @Test
    fun `folders that are not a list open nothing, as patch 0042 has it`() {
        assertEquals(emptyList<String>(), members("""{"folders": {"path": "a"}}"""))
        assertEquals(emptyList<String>(), members("""{"settings": {}}"""))
    }

    @Test
    fun `a document that is not an object is not a workspace`() {
        assertNull(members("[]"))
        assertNull(members("""{"folders": [ """))
        assertNull(members("/* never closed"))
        assertNull(members(""))
    }

    @Test
    fun `a file that is missing, a directory or too large cannot be read`() {
        assertNull(workspaceMemberPaths(File(temp, "missing.code-workspace").path))
        assertNull(workspaceMemberPaths(temp.path))
        val big = File(temp, "big.code-workspace")
        big.writeText("{\"folders\": []," + " ".repeat(MAX_WORKSPACE_FILE_BYTES.toInt()) + "}")
        assertNull(workspaceMemberPaths(big.path))
        val ok = File(temp, "ok.code-workspace").apply { writeText("""{"folders": [{"path": "sub"}]}""") }
        assertEquals(listOf(File(temp, "sub").path), workspaceMemberPaths(ok.path))
    }

    @Test
    fun `unquoted hash is rejected and unicode line separators terminate comments`() {
        assertNull(members("{\n# not a jsonc comment\n\"folders\": [{\"path\": \"a\"}]}"))
        assertEquals(
            listOf("$dir/a#b"),
            members("""{"folders": [{"path": "a#b"}]}"""),
        )
        assertEquals(
            listOf("$dir/u2028", "$dir/u2029"),
            members("{\n// first\u2028\"folders\": [{\"path\": \"u2028\"}, // second\u2029{\"path\": \"u2029\"}]}"),
        )
    }

    @Test
    fun `single-quoted strings, raw control chars, unterminated strings are rejected and unicode spaces normalize`() {
        assertNull(members("{'folders': [{'path': 'a'}]}"))
        assertNull(members("{\"folders\": [{\"path\": \"line1\nline2\"}]}"))
        assertNull(members("{\"folders\": [{\"path\": \"unterminated"))
        assertEquals(
            listOf("$dir/nbsp"),
            members("\uFEFF{\u00A0\"folders\":\u200B[{\u202F\"path\":\u2007\"nbsp\"}]}"),
        )
    }

    /**
     * Read at [jsonOfJsonc], not at [workspaceMembersOf]: the org.json of these tests refuses each of them
     * itself, and the one on a device does not.
     */
    @Test
    fun `an escape or a word that is not JSON is refused, because the workbench reads it another way`() {
        // The workbench drops such an escape, so this key is folders to it; a device's org.json keeps the letter.
        for (escape in listOf("\\x", "\\'", "\\.", "\\U0041", "\\u+041", "\\u-041", "\\u004", "\\u004g", "\\u")) {
            val text = "{\"folders$escape\": [{\"path\": \"../other\"}]}"
            assertThrows(IllegalArgumentException::class.java, { jsonOfJsonc(text) }, text)
        }
        // The workbench drops such a value and keeps the folders before it; a device's org.json takes it for a string.
        for (word in listOf("nul", "nulll", "True", "NULL", "tru e", "-", "+1", ".5", "1.", "01", "1e", "0x1", "1-1", "e", "\u0661", "null\u001C", "true\u001F", "1\u0085")) {
            val text = "{\"folders\": [{\"path\": \"../other\"}], \"folders\": $word}"
            assertThrows(IllegalArgumentException::class.java, { jsonOfJsonc(text) }, text)
        }
    }

    @Test
    fun `what the workbench passes over between tokens is passed over here`() {
        for (space in " \t\u000B\u000C\n\r\u00A0\u1680\u2000\u200B\u2028\u2029\u202F\u205F\u3000\uFEFF") {
            assertEquals(listOf("$dir/a"), members("{$space\"folders\"$space:[{\"path\":\"a\"$space},$space]$space}"), "U+%04X".format(space.code))
        }
    }

    @Test
    fun `every escape and literal of JSON is kept as it is written`() {
        val text = "{\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\uABCD\":[true,false,null,0,-0,7,-12,1.5,0.25,1e5,1E+5,-2.5e-3 ],\"b\":null }"
        assertEquals(text, jsonOfJsonc(text))
    }
}
