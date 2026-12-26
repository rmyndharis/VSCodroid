package com.vscodroid.setup

import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.SourceScan
import com.vscodroid.util.StorageManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tests for [ToolchainCardState], the data half of the toolchain cards.
 *
 * A card is the only way a user installs or removes a toolchain, and every way
 * of getting it wrong is quiet: the button says Install for something already on
 * disk, or says nothing at all where the only download button should be. None of
 * that is reachable through the adapter, which needs a RecyclerView and an
 * inflated layout; all of it is reachable from here.
 *
 * The two screens differ in what they may show, which is why the mode is a
 * constructor argument and not a flag consulted at draw time: a picker card that
 * grew a manager card's button would take the tap that ticks it, and first-run
 * setup would then download nothing.
 */
class ToolchainCardStateTest {

    private val go = "toolchain_go"
    private val ruby = "toolchain_ruby"

    private fun manager() = ToolchainCardState(ToolchainCardMode.MANAGER)
    private fun picker() = ToolchainCardState(ToolchainCardMode.PICKER)

    /**
     * The picker asks "What do you code in?" and is a list of languages. Tool
     * packs such as Codex and GitHub Copilot Chat are offered on the management
     * screen only.
     */
    @Test
    fun `the picker leaves tool packs to the manager`() {
        val inPicker = picker().items.map { it.packName }
        val inManager = manager().items.map { it.packName }
        val managerOnly = listOf("toolchain_codex", "toolchain_copilot")

        for (pack in managerOnly) {
            assertFalse(pack in inPicker, "the language picker offers $pack: $inPicker")
            assertTrue(pack in inManager, "the manager does not offer $pack: $inManager")
        }
        assertEquals(inManager - managerOnly.toSet(), inPicker, "the picker lost a language the manager has")
    }

    @Nested
    inner class InstalledSet {

        @Test
        fun `a reopened interrupted install offers Retry over its ownership record`() {
            val state = manager()
            state.setInstalled(listOf("ruby"), incompletePacks = listOf(ruby))

            assertEquals(ToolchainAction.RETRY, state.card(ruby).action)
            assertEquals(ToolchainBadge.FAILED, state.card(ruby).badge)

            state.setInstalled(listOf("ruby"))
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        @Test
        fun `a completed retry clears its interrupted badge immediately`() {
            val state = manager()
            state.setInstalled(listOf("ruby"), incompletePacks = listOf(ruby))

            state.updateState(ruby, AssetPackStatus.COMPLETED, 100)

            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
            assertEquals(ToolchainBadge.INSTALLED, state.card(ruby).badge)
        }

        @Test
        fun `removing and reinstalling a pack clears its recorded older build label`() {
            val state = manager()
            val copilot = "toolchain_copilot"
            val offered = ToolchainRegistry.find(copilot)!!.shortLabel
            val staleLabel = "GitHub Copilot Chat 0.78 (1.141.2)"

            state.setInstalled(listOf("copilot"), olderBuilds = mapOf(copilot to staleLabel))
            assertEquals(staleLabel, state.labelFor(copilot, offered))

            state.updateState(copilot, AssetPackStatus.NOT_INSTALLED, 0)
            assertEquals(offered, state.labelFor(copilot, offered))

            state.updateState(copilot, AssetPackStatus.COMPLETED, 100)
            assertEquals(
                offered,
                state.labelFor(copilot, offered),
                "reinstalling after removal kept the previous build's stale olderBuilds label",
            )

            // Direct reinstall without a separate NOT_INSTALLED transition must also clear it.
            state.setInstalled(listOf("copilot"), olderBuilds = mapOf(copilot to staleLabel))
            state.updateState(copilot, AssetPackStatus.COMPLETED, 100)
            assertEquals(
                offered,
                state.labelFor(copilot, offered),
                "in-place reinstall kept the previous build's stale olderBuilds label",
            )
        }

        @Test
        fun `the short names the install record holds are recognised as installed`() {
            // ToolchainManager.getInstalledToolchains() reads the "name" field of
            // each pack manifest, which the download scripts write as "go",
            // "ruby", "java". The cards are keyed by pack name. Matching the two
            // spellings literally leaves every installed toolchain offering
            // Install, and taking that offer re-downloads a payload the user
            // already has.
            val state = manager()
            state.setInstalled(listOf("go"))
            assertEquals(ToolchainAction.REMOVE, state.card(go).action)
            assertEquals(ToolchainBadge.INSTALLED, state.card(go).badge)
        }

        @Test
        fun `pack names are recognised too, in the same list`() {
            val state = manager()
            state.setInstalled(listOf("toolchain_go", "ruby"))
            assertEquals(ToolchainAction.REMOVE, state.card(go).action)
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        @Test
        fun `a later list replaces the earlier one rather than adding to it`() {
            // ToolchainActivity calls this again in onStart, so a removal
            // performed anywhere else has to be able to take a toolchain out.
            // Merging would leave Remove on a card with nothing behind it.
            val state = manager()
            state.setInstalled(listOf("go", "ruby"))
            state.setInstalled(listOf("ruby"))

            assertEquals(ToolchainAction.INSTALL, state.card(go).action)
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        @Test
        fun `a toolchain nothing has said anything about offers Install`() {
            val card = manager().card(go)
            assertEquals(ToolchainAction.INSTALL, card.action)
            assertEquals(ToolchainBadge.NONE, card.badge)
            assertNull(card.progressPercent, "an idle card carries no progress bar")
        }
    }

    @Nested
    inner class DownloadReports {

        @Test
        fun `every state the download can sit in offers Cancel, not a second Install`() {
            // Only DOWNLOADING arrives promptly. PENDING and WAITING_FOR_WIFI can
            // last minutes, and TRANSFERRING covers the unpack at the end. A card
            // showing Install through any of them invites a second fetch of the
            // same pack.
            for (status in listOf(
                AssetPackStatus.DOWNLOADING,
                AssetPackStatus.PENDING,
                AssetPackStatus.WAITING_FOR_WIFI,
                AssetPackStatus.TRANSFERRING,
            )) {
                val state = manager()
                state.updateState(go, status, 10)
                assertEquals(
                    ToolchainAction.CANCEL, state.card(go).action,
                    "status $status left the card without a way to stop the download",
                )
                assertEquals(ToolchainBadge.NONE, state.card(go).badge, "status $status")
            }
        }

        /**
         * The one status that had been left out of that list.
         *
         * Play emits REQUIRES_USER_CONFIRMATION for a pack it will not start
         * without the user answering a system dialog, and then waits: dismissing
         * the dialog leaves the pack queued for as long as the user leaves it.
         * The card fell through to a plain Install for all of that time, which
         * both says nothing is happening and withholds the only route this app
         * has to `assetPackManager.cancel`. `isTerminalPackStatus`, the project's
         * other predicate for the same question, has always counted it unsettled.
         *
         * NEGATIVE CONTROL: take REQUIRES_USER_CONFIRMATION back out of
         * `ToolchainCardState.IN_FLIGHT` and this goes red. Measured.
         */
        @Test
        fun `a pack waiting for the confirmation dialog still offers Cancel`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.REQUIRES_USER_CONFIRMATION, 0)

            val card = state.card(go)
            assertEquals(
                ToolchainAction.CANCEL, card.action,
                "a pack Play is holding for confirmation offered no way to stop it",
            )
            assertEquals(ToolchainBadge.NONE, card.badge)
        }

        @Test
        fun `a download in progress shows the percent last reported for it`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 42)
            assertEquals(42, state.card(go).progressPercent)

            state.updateState(go, AssetPackStatus.DOWNLOADING, 77)
            assertEquals(77, state.card(go).progressPercent, "the bar has to follow the report")
        }

        @Test
        fun `a failed download offers Retry and says so`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.FAILED, 0)

            val card = state.card(go)
            assertEquals(ToolchainAction.RETRY, card.action)
            assertEquals(ToolchainBadge.FAILED, card.badge)
            assertNull(card.progressPercent, "a stopped download must not leave a bar behind")
        }

        @Test
        fun `a completed download turns the card into an installed one at once`() {
            // Nothing re-reads the install record between the report and the next
            // draw, so a card that waits for setInstalled reads Install for a
            // toolchain that has just finished installing.
            val state = manager()
            state.updateState(go, AssetPackStatus.COMPLETED, 100)

            val card = state.card(go)
            assertEquals(ToolchainAction.REMOVE, card.action)
            assertEquals(ToolchainBadge.INSTALLED, card.badge)
            assertNull(card.progressPercent)
        }

        @Test
        fun `a cancelled or uninstalled pack goes back to offering Install`() {
            // NOT_INSTALLED is what uninstallLocked reports when a toolchain has
            // actually been removed, and what Play reports once a pack is gone.
            // Cancelling reports CANCELED instead, because it removes nothing; see
            // ToolchainActivity. A card stuck on Remove leaves no way to install
            // the toolchain again.
            val state = manager()
            state.setInstalled(listOf("go"))
            state.updateState(go, AssetPackStatus.NOT_INSTALLED, 0)

            val card = state.card(go)
            assertEquals(ToolchainAction.INSTALL, card.action)
            assertEquals(ToolchainBadge.NONE, card.badge)
        }

        /**
         * Characterisation, not a guard, and it matters which: this passes both
         * before and after the change it was written for, because the defect was
         * `ToolchainActivity` choosing NOT_INSTALLED for a cancel rather than
         * anything here. What it records is the meaning CANCELED has to keep for
         * that choice to be right. The guard is in ToolchainCancelWiringTest.
         */
        @Test
        fun `a cancelled download leaves an installed toolchain installed`() {
            // Cancelling deletes nothing: it flips the download token, asks Play
            // to cancel and hands the delivery back. The toolchain is still on
            // disk, so the card owes the user its Remove button.
            val state = manager()
            state.setInstalled(listOf("ruby"))
            state.updateState(ruby, AssetPackStatus.DOWNLOADING, 30)
            state.updateState(ruby, AssetPackStatus.CANCELED, 0)

            val card = state.card(ruby)
            assertEquals(ToolchainAction.REMOVE, card.action)
            assertEquals(ToolchainBadge.INSTALLED, card.badge)
            assertNull(card.progressPercent, "a cancelled download must leave no bar behind")
        }

        /** The other half of the case above, and characterisation for the same reason. */
        @Test
        fun `a cancelled first download goes back to offering Install`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 30)
            state.updateState(go, AssetPackStatus.CANCELED, 0)

            val card = state.card(go)
            assertEquals(ToolchainAction.INSTALL, card.action)
            assertEquals(ToolchainBadge.NONE, card.badge)
        }

        @Test
        fun `a report about one toolchain leaves the other cards alone`() {
            // The listener is registered for the app, not for one fetch, so
            // reports for several packs reach the same adapter. Sharing one
            // status between the cards would put Retry on a toolchain that never
            // failed, and hide Install on the one the user is looking at.
            val state = manager()
            state.setInstalled(listOf("ruby"))
            state.updateState(go, AssetPackStatus.FAILED, 0)

            assertEquals(ToolchainAction.RETRY, state.card(go).action)
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        @Test
        fun `a download still running hides the installed badge behind Cancel`() {
            // Reinstall over an existing copy: while it runs the only useful
            // button is the one that stops it.
            val state = manager()
            state.setInstalled(listOf("go"))
            state.updateState(go, AssetPackStatus.DOWNLOADING, 5)

            assertEquals(ToolchainAction.CANCEL, state.card(go).action)
            assertEquals(5, state.card(go).progressPercent)
        }

        @Test
        fun `a failed report outranks the install record behind it`() {
            // A toolchain already on disk can still be carrying a failed
            // report: a reinstall over it that dies partway, or a copy that
            // wrote the install record and then threw on its way out. The card
            // shows one of the two facts, and the failure is the one the user
            // can still act on.
            val state = manager()
            state.setInstalled(listOf("go"))
            state.updateState(go, AssetPackStatus.FAILED, 0)

            val card = state.card(go)
            assertEquals(ToolchainAction.RETRY, card.action)
            assertEquals(ToolchainBadge.FAILED, card.badge)
        }
    }

    @Nested
    inner class RemovalsAlreadyConfirmed {

        /**
         * An uninstall is queued onto the same single-thread executor a download
         * occupies for its whole transfer, extraction and ~180 MB copy, so
         * confirming "Remove Ruby?" while Java 21 is downloading is answered
         * minutes later. Until then the card went on offering Remove, which says
         * the tap did nothing, and tapping again queued a second removal that
         * would also do nothing.
         */
        @Test
        fun `a confirmed removal takes the button away and leaves the badge`() {
            val state = manager()
            state.setInstalled(listOf("ruby"))
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)

            state.setRemoving(ruby)

            val card = state.card(ruby)
            assertNull(card.action, "the card still offers a removal the user has confirmed")
            assertEquals(
                ToolchainBadge.INSTALLED, card.badge,
                "the files are there until the removal runs, so the card still says so",
            )
        }

        @Test
        fun `the removal that ran puts the card back to offering Install`() {
            val state = manager()
            state.setInstalled(listOf("ruby"))
            state.setRemoving(ruby)

            state.updateState(ruby, AssetPackStatus.NOT_INSTALLED, 0)

            assertEquals(ToolchainAction.INSTALL, state.card(ruby).action)
        }

        /**
         * Every route out of an uninstall reports something, and any of them ends
         * the wait. A declined removal is the one that must not leave the card
         * mute: nothing was deleted, so the toolchain is still there to remove.
         */
        @Test
        fun `a declined removal gives the button back`() {
            val state = manager()
            state.setInstalled(listOf("ruby"))
            state.setRemoving(ruby)

            state.updateState(ruby, AssetPackStatus.UNKNOWN, 0)

            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        @Test
        fun `a removal confirmed for one toolchain leaves the other card alone`() {
            val state = manager()
            state.setInstalled(listOf("ruby", "go"))

            state.setRemoving(ruby)

            assertEquals(ToolchainAction.REMOVE, state.card(go).action)
        }
    }

    @Nested
    inner class CancelsWhoseEndIsStillToBeReported {

        /**
         * Play reports a download it stopped through the listener, after the Cancel tap, and that CANCELED ends the
         * manager's request for the pack by name. With Install offered at the tap, an Install made before the report
         * had its own request ended by it: the screen took the pack off its outstanding list, could hand the Play
         * listener back while the new download ran, and the toolchain was installed only at the next launch. In the
         * two states a running download reports, the card offers nothing until the end; progress queued before the
         * cancel took does not end the wait.
         */
        @Test
        fun `a Play download that was running offers nothing until its cancel is reported`() {
            for (running in listOf(AssetPackStatus.DOWNLOADING, AssetPackStatus.PENDING)) {
                val state = manager()
                state.updateState(go, running, 30)

                assertTrue(state.setCancelling(go), "the card does not wait in state $running")

                val waiting = state.card(go)
                assertNull(waiting.action, "the card offers ${waiting.action} before the cancel in $running is reported")
                assertNull(waiting.progressPercent, "a download being cancelled is drawn as still running")
                state.updateState(go, AssetPackStatus.DOWNLOADING, 31)
                assertNull(state.card(go).action, "progress queued before the cancel ended the wait")

                state.updateState(go, AssetPackStatus.CANCELED, 0)
                assertEquals(ToolchainAction.INSTALL, state.card(go).action)
            }
        }

        /**
         * For every other state, and for a card that knows no state, nothing shows that Play reports after its
         * cancel, and a card that waits with no button is worse than the old race. Not held: the screen draws the
         * pack as cancelled at once.
         */
        @Test
        fun `a Play download in any other state is not held for a report`() {
            val others = listOf(
                AssetPackStatus.WAITING_FOR_WIFI,
                AssetPackStatus.REQUIRES_USER_CONFIRMATION,
                AssetPackStatus.TRANSFERRING,
                AssetPackStatus.COMPLETED,
                AssetPackStatus.FAILED,
                AssetPackStatus.UNKNOWN,
            )
            for (other in others) {
                val state = manager()
                state.updateState(go, other, 0)
                assertFalse(state.setCancelling(go), "the card waits in state $other for a report nothing shows will come")
            }
            assertFalse(manager().setCancelling(go), "a card that knows no state waits for a report")
        }

        @Test
        fun `an installed toolchain keeps its badge while its new download is cancelled`() {
            val state = manager()
            state.setInstalled(listOf("ruby"))
            state.updateState(ruby, AssetPackStatus.DOWNLOADING, 30)

            state.setCancelling(ruby)

            assertEquals(ToolchainCard(badge = ToolchainBadge.INSTALLED), state.card(ruby))
            state.updateState(ruby, AssetPackStatus.CANCELED, 0)
            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
        }

        /** A report this screen did not hear holds the card no longer than the screen's next start. */
        @Test
        fun `the screen's next start ends every wait`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 30)
            state.setCancelling(go)

            state.endCancelWaits()

            assertEquals(ToolchainAction.CANCEL, state.card(go).action, "the card is not drawn from its last report")
        }

        /** Play may report nothing after a cancel the app asked for, so the screen ends the wait itself after a while. */
        @Test
        fun `a wait given up on draws the pack as cancelled, and only a wait`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 30)
            state.setCancelling(go)

            state.endCancelWait(go)
            assertEquals(ToolchainAction.INSTALL, state.card(go).action)

            // Installed again before the time was up: the new download is not drawn as cancelled.
            state.updateState(go, AssetPackStatus.DOWNLOADING, 5)
            assertEquals(-1, state.endCancelWait(go))
            assertEquals(ToolchainAction.CANCEL, state.card(go).action)
        }

        /**
         * A cancelled HTTP transfer holds the pack until it stops, so an Install tapped before then was refused and
         * the screen said the toolchain was already being installed. The card waits for the transfer's end, which
         * the manager reports on every way out of it, also while the process still lists it as running.
         */
        @Test
        fun `a cancelled transfer offers nothing until it reports its end`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 30, 7)
            state.setDownloading(mapOf(go to ToolchainDownloadProgress(7, 30)))

            assertTrue(state.setCancelling(go, 7))

            assertNull(state.card(go).action, "the card offers ${state.card(go).action} while the transfer holds the pack")
            state.updateState(go, AssetPackStatus.DOWNLOADING, 31, 7)
            state.setDownloading(mapOf(go to ToolchainDownloadProgress(7, 31)))
            assertNull(state.card(go).action, "progress of the transfer being cancelled ended the wait")

            state.updateState(go, AssetPackStatus.CANCELED, 0, 7)
            assertEquals(ToolchainAction.INSTALL, state.card(go).action)
        }

        /**
         * A transfer another manager began reports its end to that manager only, a rebuilt screen's case. Its token
         * leaving the process's snapshot is the end this screen can see.
         */
        @Test
        fun `a cancelled transfer this screen hears nothing from ends when it leaves the snapshot`() {
            val state = manager()
            state.setDownloading(mapOf(go to ToolchainDownloadProgress(7, 30)))

            assertTrue(state.setCancelling(go, 7))
            state.setDownloading(mapOf(go to ToolchainDownloadProgress(7, 40)))
            assertNull(state.card(go).action, "the card offers ${state.card(go).action} while the transfer holds the pack")

            state.setDownloading(emptyMap())
            assertEquals(ToolchainAction.INSTALL, state.card(go).action)
        }

        @Test
        fun `a cancel waiting on one toolchain leaves the other card alone`() {
            val state = manager()
            state.updateState(go, AssetPackStatus.DOWNLOADING, 30)
            state.updateState(ruby, AssetPackStatus.DOWNLOADING, 40)

            state.setCancelling(go)

            assertEquals(ToolchainAction.CANCEL, state.card(ruby).action)
        }
    }

    @Nested
    inner class DownloadsThisScreenWasNotTold {

        /**
         * A download reports only to the manager that started it, and a manager
         * belongs to whoever built it. Two ordinary things build a second one:
         * rotating this screen, which has no `configChanges` and so is destroyed
         * and rebuilt, and opening it from the launcher shortcut while the
         * first-run queue is still working. In both, the cards start with no
         * reports at all and fell through to Install for a pack that was already
         * downloading, offering no progress and no way to stop a 56 MB transfer.
         */
        @Test
        fun `a download begun elsewhere is drawn as running, with a way to stop it`() {
            val state = manager()
            state.setDownloading(mapOf(ruby to ToolchainDownloadProgress(1, 42)))

            val card = state.card(ruby)
            assertEquals(
                ToolchainAction.CANCEL, card.action,
                "a download already running was offered as a fresh Install",
            )
            assertEquals(42, card.progressPercent)
        }

        @Test
        fun `this screen's own report wins over what it was told at the start`() {
            // The report keeps arriving; the seed is a single snapshot taken when
            // the screen opened. Letting the stale one win freezes the bar.
            val state = manager()
            state.setDownloading(mapOf(ruby to ToolchainDownloadProgress(1, 42)))
            state.updateState(ruby, AssetPackStatus.DOWNLOADING, 77, 1)

            assertEquals(77, state.card(ruby).progressPercent)
        }

        @Test
        fun `a download that has since finished stops being drawn as running`() {
            // Its end is not reported here either, so a seed that only ever
            // accumulated would leave the card offering Cancel for a transfer
            // that is over, and Cancel is destructive.
            val state = manager()
            state.setDownloading(mapOf(ruby to ToolchainDownloadProgress(1, 42)))
            state.setDownloading(emptyMap())
            state.setInstalled(listOf("ruby"))

            assertEquals(ToolchainAction.REMOVE, state.card(ruby).action)
            assertNull(state.card(ruby).progressPercent)
        }

        @Test
        fun `a completed report ends the seed as well`() {
            val state = manager()
            state.setDownloading(mapOf(ruby to ToolchainDownloadProgress(1, 42)))
            state.updateState(ruby, AssetPackStatus.COMPLETED, 100, 1)

            val card = state.card(ruby)
            assertEquals(ToolchainAction.REMOVE, card.action)
            assertEquals(ToolchainBadge.INSTALLED, card.badge)
            assertNull(card.progressPercent)
        }

        /**
         * The Play half of the same question, which does not come through the
         * seed map at all: `ToolchainActivity.onStart` feeds what Play is
         * fetching through [ToolchainCardState.updateState], so the cellular
         * data question can be put rather than drawn. Nothing on that screen
         * hears such a download end, because `onStop` hands the Play Core
         * subscription back whenever nothing is outstanding, and the card was
         * left offering Cancel over an installed toolchain for the life of the
         * Activity.
         *
         * NEGATIVE CONTROL: make [ToolchainCardState.clearSettledDownload]
         * return -1 without dropping anything, which is what the screen did
         * before it existed, and this goes red on the Cancel button.
         */
        @Test
        fun `a seeded download Play then says has settled stops being drawn as running`() {
            val state = manager()
            state.updateState(ruby, AssetPackStatus.DOWNLOADING, 42)
            state.setInstalled(listOf("ruby"))
            assertEquals(
                ToolchainAction.CANCEL, state.card(ruby).action,
                "the card this case is about is not the one being drawn",
            )

            val position = state.clearSettledDownload(ruby)

            assertEquals(state.positionOf(ruby), position, "the card that changed was not named")
            val card = state.card(ruby)
            assertEquals(
                ToolchainAction.REMOVE, card.action,
                "an installed toolchain went on offering Cancel for a download that ended",
            )
            assertNull(card.progressPercent, "the frozen bar is still drawn")
        }

        /**
         * NEGATIVE CONTROL: drop the report whatever it says, and this goes red
         * on both assertions. Play answers terminally for a pack whose download
         * failed just as it does for one that completed, and this screen's own
         * FAILED report is the whole of what the Retry button and the badge
         * beside it rest on.
         */
        @Test
        fun `a failed report is not dropped as a download that settled`() {
            val state = manager()
            state.updateState(ruby, AssetPackStatus.FAILED, 0)

            assertEquals(-1, state.clearSettledDownload(ruby), "a failure was dropped")

            val card = state.card(ruby)
            assertEquals(ToolchainAction.RETRY, card.action)
            assertEquals(ToolchainBadge.FAILED, card.badge)
        }

        @Test
        fun `the picker draws no download at all`() {
            // First-run cards carry a tick and nothing else. A Cancel button
            // there would take the tap that selects the toolchain.
            val state = picker()
            state.setDownloading(mapOf(ruby to ToolchainDownloadProgress(1, 42)))

            val card = state.card(ruby)
            assertNull(card.action)
            assertNull(card.progressPercent)
        }
    }

    @Nested
    inner class SizeLine {

        private val rubyInfo = ToolchainRegistry.find("toolchain_ruby")

        /**
         * The card used to format these itself, dividing by 1,000,000, while the
         * low-storage warning, the first-run pre-flight and the storage
         * breakdown all divide by 1,048,576 and write the same "MB". So the same
         * quantity read 4.9% differently depending on which screen the user was
         * on, with nothing to tell them which reading they were looking at.
         */
        @Test
        fun `the card quotes sizes the way the rest of the app quotes them`() {
            val info = requireNotNull(rubyInfo) { "the registry no longer lists Ruby" }
            val german = java.util.Locale.GERMANY
            val figures = manager().sizeFigures(info, german)

            assertEquals(StorageManager.formatSize(info.downloadSize, german), figures.download)
            assertEquals(StorageManager.formatSize(info.estimatedSize, german), figures.installed)
        }

        /**
         * The adapter passes no language, so the card reads the default locale,
         * which is the app's own language (the per-app choice included; the editor's
         * language is resolved from it too). It wrote "100.0 MB" inside the French
         * sentence beside it, which asks elsewhere for "Mo".
         */
        @Test
        fun `a card on a French screen writes its sizes in French`() {
            val info = ToolchainRegistry.ToolchainInfo(
                packName = "toolchain_test",
                displayName = "Test",
                shortLabel = "Test",
                descriptionRes = 0,
                estimatedSize = 100_000_000L,
                downloadSize = 2_500_000L,
            )
            val before = java.util.Locale.getDefault()
            val display = java.util.Locale.getDefault(java.util.Locale.Category.DISPLAY)
            val format = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)
            java.util.Locale.setDefault(java.util.Locale.FRANCE)
            try {
                val figures = manager().sizeFigures(info)
                assertEquals("2,5 Mo", figures.download)
                assertEquals("100,0 Mo", figures.installed)
            } finally {
                // The classes share a JVM, so every category goes back as it was.
                java.util.Locale.setDefault(before)
                java.util.Locale.setDefault(java.util.Locale.Category.DISPLAY, display)
                java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, format)
            }
        }

        /**
         * The convention itself, pinned separately from the agreement above: if
         * both sides moved together the case above would still pass, and every
         * free-space figure in the app would then quote a different "MB" from
         * the one this card quotes. That is not hypothetical. It happened, in
         * the other direction, and this case asserted the losing side of it
         * until the app was made to agree with itself.
         */
        @Test
        fun `a hundred million bytes is what the card calls a hundred MB`() {
            // A hundred and not one: a mebibyte reads "1.0 MB" under either
            // convention, so a one-megabyte case looks like a test of the unit
            // while agreeing with both. Reverting the formatter to binary prints
            // "95.4 MB" here.
            val info = ToolchainRegistry.ToolchainInfo(
                packName = "toolchain_test",
                displayName = "Test",
                shortLabel = "Test",
                descriptionRes = 0,
                estimatedSize = 100_000_000L,
                downloadSize = 100_000_000L,
            )

            assertEquals("100.0 MB", manager().sizeFigures(info, java.util.Locale.US).installed)
        }
    }

    @Nested
    inner class Positions {

        @Test
        fun `a report names the position of the card it changed`() {
            val state = manager()
            val expected = ToolchainRegistry.available.indexOfFirst { it.packName == ruby }
            assertTrue(expected >= 0, "the registry no longer lists $ruby")
            assertEquals(expected, state.updateState(ruby, AssetPackStatus.DOWNLOADING, 1))
        }

        @Test
        fun `a report for a pack no card shows names no position`() {
            // The adapter turns this into notifyItemChanged, so anything other
            // than a refusal repaints a card belonging to a different toolchain.
            assertEquals(-1, manager().updateState("toolchain_haskell", AssetPackStatus.FAILED, 0))
            assertEquals(-1, manager().positionOf("toolchain_haskell"))
        }
    }

    @Nested
    inner class PickerMode {

        @Test
        fun `the picker offers no buttons, whatever the download reports say`() {
            // The picker card's whole job is to take a tap and tick itself. A
            // button drawn over it takes that tap instead, and Continue then
            // starts no downloads at all.
            val state = picker()
            state.setInstalled(listOf("go"))
            state.updateState(go, AssetPackStatus.DOWNLOADING, 50)

            val card = state.card(go)
            assertNull(card.action, "a picker card must carry no action button")
            // The badge is the one thing the picker does say: it states that the
            // toolchain is already installed, and still offers no control at all.
            assertEquals(ToolchainBadge.INSTALLED, card.badge)
            assertNull(card.progressPercent)
        }

        @Test
        fun `an installed toolchain is stated rather than offered`() {
            // The picker is offered on any launch that has not answered it, not
            // only on the launch that unpacked the app, so a toolchain installed
            // from the Toolchains screen can be on disk before this screen is ever
            // shown. Drawn as a plain offer, ticking it spends the whole transfer
            // and the whole copy again.
            val state = picker()
            state.setInstalled(listOf("ruby"))

            val card = state.card(ruby)
            assertEquals(ToolchainBadge.INSTALLED, card.badge)
            assertNull(card.action, "a picker card must carry no action button")
            assertNull(card.progressPercent)
            assertFalse(card.selected, "an installed toolchain starts unticked")
        }

        @Test
        fun `an installed toolchain cannot be ticked`() {
            // Continue starts a fresh install for everything ticked and install()
            // has no already-installed branch, so a tick that survived here is a
            // second download of bytes the user already has, refused for space on
            // a tight device because the pre-flight asks for twice the tree.
            val state = picker()
            state.setInstalled(listOf("ruby"))

            state.toggleSelection(ruby)

            assertEquals(emptySet<String>(), state.selectedPackNames())
            assertFalse(state.card(ruby).selected)
        }

        @Test
        fun `a toolchain that is not installed still ticks`() {
            // The positive control for the case above: a refusal that refused
            // everything would satisfy it while making the screen useless.
            val state = picker()
            state.setInstalled(listOf("ruby"))

            state.toggleSelection("toolchain_java")

            assertEquals(setOf("toolchain_java"), state.selectedPackNames())
        }

        @Test
        fun `tapping a card twice leaves it unticked`() {
            // Untick is the only way out of a 179 MB download the user has
            // changed their mind about; there is no other control on that screen.
            val state = picker()
            state.toggleSelection(go)
            assertTrue(state.card(go).selected)
            assertEquals(setOf(go), state.selectedPackNames())

            state.toggleSelection(go)
            assertFalse(state.card(go).selected, "a second tap has to untick the card")
            assertEquals(emptySet<String>(), state.selectedPackNames())
        }

        @Test
        fun `ticking one card does not tick the others`() {
            val state = picker()
            state.toggleSelection(go)
            assertFalse(state.card(ruby).selected)
        }

        @Test
        fun `the selection handed out does not change under its holder`() {
            // SplashActivity reads the set, marks the picker shown, and only then
            // starts the downloads. A live view of the selection would let a tap
            // arriving in between change what gets downloaded.
            val state = picker()
            state.toggleSelection(go)
            val handedOut = state.selectedPackNames()

            state.toggleSelection(ruby)

            assertEquals(setOf(go), handedOut)
        }
    }
}

/**
 * The boundary the tests above rely on.
 *
 * They pin what each download status does to a card, and they pin it in
 * [ToolchainCardState]. Deciding it again inside the adapter would put it back
 * where no test can run it: binding a card needs a RecyclerView and an inflated
 * layout, and this project has no Robolectric. That failure is silent, since
 * every test in this file would stay green while the screen followed different
 * rules.
 *
 * Status names are the tell, so that is what this reads. The adapter is welcome
 * to know about actions and badges; it is not welcome to know what
 * AssetPackStatus.FAILED means.
 */
class ToolchainAdapterBoundaryTest {

    private val source = File("src/main/kotlin/com/vscodroid/setup/ToolchainPickerAdapter.kt")

    /**
     * Comments are stripped first: this file is named in the adapter's KDoc, and
     * a prose mention of a status must not be read as a decision.
     */
    private fun code(): String = SourceScan.withoutComments(SourceScan.read(source.path))

    @Test
    fun `the adapter does not decide anything from a download status`() {
        val body = code()
        assertTrue(body.length > 1000, "read ${body.length} characters, which is not the adapter")
        assertFalse(
            body.contains("AssetPackStatus"),
            "the adapter is reading download statuses again, so what a status means to a card " +
                "is decided somewhere no unit test can reach it",
        )
    }
}

/**
 * The last rebind channel into the toolchain cards that still ran the change
 * animation.
 *
 * `updateState` and the picker's selection tap were moved to
 * `notifyItemChanged(..., PAYLOAD_REBIND)` and `setDownloading` to
 * `notifyItemRangeChanged(..., PAYLOAD_REBIND)`, because supplying a payload is
 * what makes RecyclerView skip the animation that swaps the item view and takes
 * accessibility focus with it. `setInstalled` kept a bare
 * `notifyDataSetChanged`, and `ToolchainActivity.refreshDownloads` calls it at
 * the one moment that costs the most: when a pack leaves the download map, which
 * is when the button under the user's finger stops being Cancel and becomes
 * Remove.
 *
 * Source reading because binding a card needs a RecyclerView and an inflated
 * layout, and this project has no Robolectric. The other two channels are pinned
 * the same way in PickerAccessibilityWiringTest, which is where this case
 * belongs; it is here because the card state it guards is what this file is about.
 *
 * NEGATIVE CONTROL: put `notifyDataSetChanged()` back in `setInstalled` and this
 * goes red on both assertions.
 */
class ToolchainInstalledRebindTest {

    @Test
    fun `the installed-set rebind carries a payload`() {
        val source = SourceScan.read("src/main/kotlin/com/vscodroid/setup/ToolchainPickerAdapter.kt")
        val body = SourceScan.body(source, "fun setInstalled(")

        // Bounded, because [SourceScan.body] counts every brace it passes,
        // comments included. A single `{` written into a comment inside the
        // function stops the depth reaching zero at the real closing brace, and
        // the body then runs on into the channels below. To repeat it: add one
        // to a comment in `setInstalled` and drop the payload in the same edit.
        // The extraction goes from 106 characters to 11577, and the payload
        // assertion below is answered by `setDownloading`, which carries one,
        // over a `setInstalled` that no longer does. The bound is what stops
        // that passing.
        assertTrue(
            body.length in 50..400,
            "extracted ${body.length} characters of setInstalled, which is the " +
                "extraction being wrong rather than the code",
        )
        assertFalse(
            Regex("""(?m)^\s*notifyDataSetChanged\(""").containsMatchIn(body),
            "setInstalled rebinds with notifyDataSetChanged, which runs the change " +
                "animation and takes accessibility focus off the button the user is on " +
                "at the moment Cancel becomes Remove",
        )
        assertTrue(
            Regex("""(?m)^\s*notifyItemRangeChanged\([^)]*PAYLOAD_[A-Z_]+\)""")
                .containsMatchIn(body),
            "setInstalled does not rebind as a payloaded range, so whatever it does " +
                "instead runs the animation",
        )
    }
}
