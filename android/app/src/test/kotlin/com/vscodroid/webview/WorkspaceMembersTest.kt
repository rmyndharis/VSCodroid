package com.vscodroid.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
}
