package com.vscodroid.termux

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * That a command for Termux can only come from the person at the Run in Termux
 * screen: the page and the extensions can open the screen and pass nothing to
 * it, and the screen sends from one place, the Run button of the question that
 * shows the command.
 *
 * Read out of the source, because no JVM test here can build the screen. What
 * is sent for a command is `TermuxCommandTest`; what the device does with it is
 * the checklist's Termux rows.
 */
class TermuxCommandWiringTest {

    private fun code(path: String) = SourceScan.withoutComments(SourceScan.read(path))

    private val screen = code("src/main/kotlin/com/vscodroid/TermuxCommandActivity.kt")
    private val bridge = code("src/main/kotlin/com/vscodroid/bridge/AndroidBridge.kt")
    private val pageScripts = code("src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt")

    @Test
    fun `the bridge opens the screen with the session token and nothing else`() {
        val signature = Regex("""fun openTermuxCommand\(([^)]*)\)""").find(bridge)?.groupValues?.get(1)
        assertEquals("authToken: String", signature?.trim(), "openTermuxCommand takes more than the session token")

        val body = SourceScan.body(bridge, "fun openTermuxCommand(")
        assertTrue(body.trimStart('{').trimStart().startsWith("if (!security.validateToken(authToken)) return")) {
            "openTermuxCommand does not start by checking the session token:\n$body"
        }
        assertFalse("putExtra" in body) { "openTermuxCommand passes something to the screen:\n$body" }
    }

    @Test
    fun `the relay forwards the token only`() {
        val branch = pageScripts.substringAfter("d.cmd === 'openTermuxCommand'").substringBefore("} else if")
        assertTrue("AndroidBridge.openTermuxCommand(token);" in branch) {
            "the relay does not call openTermuxCommand with the session token alone:\n$branch"
        }
    }

    @Test
    fun `the screen reads nothing from the intent that started it`() {
        assertFalse(Regex("""\bintent\s*(\?\.|!!\.|\.)""").containsMatchIn(screen)) {
            "the Run in Termux screen reads intent, so a caller could fill it"
        }
        listOf("getIntent()", "savedInstanceState?.get", "onNewIntent").forEach {
            assertFalse(it in screen) { "the Run in Termux screen reads $it, so a caller could fill it" }
        }
    }

    @Test
    fun `a command is sent from the confirmation's Run button and from nowhere else`() {
        val main = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
            .map { it.path to SourceScan.withoutComments(it.readText()) }.toList()

        val senders = main.filter { (_, text) -> "TermuxSender.send(" in text }.map { it.first }
        assertEquals(listOf("src/main/kotlin/com/vscodroid/TermuxCommandActivity.kt"), senders)
        assertEquals(1, Regex("""TermuxSender\.send\(""").findAll(screen).count())

        // The one caller of TermuxSender.send is send(), and the one caller of send() is the question's Run button.
        assertTrue("TermuxSender.send(" in SourceScan.body(screen, "private fun send("))
        val calls = Regex("""(?<![.\w])send\(command\)""").findAll(screen).count()
        assertEquals(1, calls, "send(command) is called from more than one place")
        val confirm = SourceScan.body(screen, "private fun confirm(")
        assertTrue(".setPositiveButton(R.string.termux_run) { _, _ -> send(command) }" in confirm) {
            "the command is not sent by the Run button of the question that shows it:\n$confirm"
        }

        // Nothing else starts Termux's service or builds its intent.
        val starters = main.filter { (_, text) -> "RUN_COMMAND_SERVICE" in text || "ACTION_RUN_COMMAND" in text }
            .map { it.first }.sorted()
        assertEquals(
            listOf(
                "src/main/kotlin/com/vscodroid/termux/TermuxCommand.kt",
                "src/main/kotlin/com/vscodroid/termux/TermuxSender.kt",
            ),
            starters,
        )
    }

    @Test
    fun `Termux's service is named outright and its answer comes to a receiver that is not exported`() {
        val sender = code("src/main/kotlin/com/vscodroid/termux/TermuxSender.kt")
        assertTrue("setClassName(TermuxCommand.TERMUX_PACKAGE, TermuxCommand.RUN_COMMAND_SERVICE)" in sender)
        assertTrue("PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT" in sender) {
            "the answer's PendingIntent is not good once only, or one left by an earlier process is handed out again"
        }
        assertTrue("firstId = System.currentTimeMillis()" in code("src/main/kotlin/com/vscodroid/termux/TermuxRuns.kt")) {
            "run numbers start over with every process, so an answer to an earlier process's command can be taken for a new one"
        }

        val manifest = File("src/main/AndroidManifest.xml").readText()
        val receiver = Regex("""<receiver[^>]*TermuxResultReceiver[^>]*>""", RegexOption.DOT_MATCHES_ALL).find(manifest)?.value
        assertTrue(receiver != null && "android:exported=\"false\"" in receiver) { "the receiver is exported: $receiver" }
        val activity = Regex("""<activity[^>]*TermuxCommandActivity[^>]*>""", RegexOption.DOT_MATCHES_ALL).find(manifest)?.value
        assertTrue(activity != null && "android:exported=\"false\"" in activity) { "the screen is exported: $activity" }
    }

    @Test
    fun `opening app settings catches ActivityNotFoundException when settings screen is absent`() {
        val body = SourceScan.body(screen, "private fun onReadinessAction(")
        assertTrue(
            "ActivityNotFoundException" in body,
            "onReadinessAction does not catch ActivityNotFoundException around ACTION_APPLICATION_DETAILS_SETTINGS",
        )
    }
}
