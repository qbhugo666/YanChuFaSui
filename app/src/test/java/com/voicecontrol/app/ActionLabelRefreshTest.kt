package com.voicecontrol.app

import org.junit.Assert.*
import org.junit.Test

class ActionLabelRefreshTest {
    @Test fun everyProductionCommandHasAnExplicitRefreshDecision() {
        val file = listOf(java.io.File("src/main/assets/commands.json"),
            java.io.File("app/src/main/assets/commands.json")).first { it.isFile }
        val actions = Regex("\"action\"\\s*:\\s*\"([^\"]+)\"").findAll(file.readText())
            .map { it.groupValues[1] }.toSet()
        assertTrue(actions.isNotEmpty())
        assertEquals(emptySet<String>(), actions - ActionLabelRefresh.commandEffects.keys)
    }

    @Test fun homeBackRecentsAndPanelsEachRefreshWithoutAnyWindowEvent() {
        for (action in listOf("go_home", "go_back", "open_recents", "show_notifications",
            "show_quick_settings", "take_screenshot")) {
            val f = Fixture()
            var executions = 0
            assertTrue(f.refresh.runCommand(action) { executions++; true })
            f.page = action
            f.advanceTo(1500)
            assertEquals(action, listOf(action), f.reads)
            assertEquals(1, executions)
        }
    }

    @Test fun swipeThenHomeReplacesPendingReadWithHomeDeadline() {
        val f = Fixture()
        f.refresh.runCommand("swipe_right") { f.refresh.onDispatched(true) }
        f.advanceTo(800)
        f.refresh.runCommand("go_home") { true }
        f.page = "home"
        f.advanceTo(1500)
        assertTrue(f.reads.isEmpty())
        f.advanceTo(2300)
        assertEquals(listOf("home"), f.reads)
    }

    @Test fun editingAndStopCommandsCancelOldReadAndDoNotScheduleNewOne() {
        for (action in listOf("text_cursor_left", "text_cursor_right", "text_delete", "text_clear",
            "lock_screen", "exit_session", "show_grid", "hide_overlays", "hide_labels")) {
            val f = Fixture()
            f.refresh.onDispatched(true)
            f.refresh.runCommand(action) { true }
            f.advanceTo(1500)
            assertTrue(action, f.reads.isEmpty())
            assertTrue(action, f.queue.isEmpty())
        }
    }

    @Test fun failedNavigationAndNonNavigationCommandsDoNotSchedule() {
        val f = Fixture()
        assertFalse(f.refresh.runCommand("go_home") { false })
        for (action in listOf("volume_up", "volume_down", "volume_mute", "play_media",
            "pause_media", "show_labels", "hide_grid", "grid_back", "unknown")) {
            f.refresh.runCommand(action) { true }
        }
        f.advanceTo(1500)
        assertTrue(f.reads.isEmpty())
    }

    private class Fixture {
        var now = 0L
        var visible = true
        var page = "old"
        val reads = mutableListOf<String>()
        val queue = linkedMapOf<Runnable, Long>()
        val refresh = ActionLabelRefresh(
            postDelayed = { task, delay -> queue[task] = now + delay },
            remove = { queue.remove(it); Unit },
            isVisible = { visible },
            refresh = { reads += page },
        )

        fun advanceTo(time: Long) {
            now = time
            queue.filterValues { it <= now }.keys.toList().forEach {
                queue.remove(it)
                it.run()
            }
        }
    }

    @Test fun readsNewPageEvenWhenEarlyScanStillSawOldPageAndNoEventArrives() {
        val f = Fixture()
        assertTrue(f.refresh.onDispatched(true))
        f.advanceTo(300)
        assertEquals("old", f.page) // Existing fast scan can still see the old page.
        f.advanceTo(1000)
        f.page = "comments"
        f.advanceTo(1499)
        assertTrue(f.reads.isEmpty())
        f.advanceTo(1500)
        assertEquals(listOf("comments"), f.reads)
        f.advanceTo(60000)
        assertEquals(1, f.reads.size) // Not a polling loop.
        assertTrue(f.queue.isEmpty())
    }

    @Test fun repeatedActionsKeepOnlyLastDeadlineIncludingDoubleTap() {
        val f = Fixture()
        f.refresh.onDispatched(true)
        val oldTask = f.queue.keys.single()
        f.advanceTo(80)
        f.refresh.onDispatched(true)
        f.advanceTo(1000)
        f.refresh.onDispatched(true)
        assertEquals(1, f.queue.size)
        oldTask.run() // Simulate a removed callback already taken out of the queue.
        f.advanceTo(2499)
        assertTrue(f.reads.isEmpty())
        f.advanceTo(2500)
        assertEquals(1, f.reads.size)
    }

    @Test fun hiddenLabelsDoNotScheduleOrScan() {
        val f = Fixture()
        f.visible = false
        assertTrue(f.refresh.onDispatched(true))
        assertTrue(f.queue.isEmpty())
        f.visible = true
        f.refresh.onDispatched(true)
        f.visible = false
        f.advanceTo(1500)
        assertTrue(f.reads.isEmpty())
    }

    @Test fun hideThenShowCannotReviveOldTask() {
        val f = Fixture()
        f.refresh.onDispatched(true)
        val oldTask = f.queue.keys.single()
        f.visible = false
        f.refresh.cancel() // Same cancellation used for hide, grid, exit and destruction.
        f.visible = true
        oldTask.run()
        f.advanceTo(2000)
        assertTrue(f.reads.isEmpty())
        assertTrue(f.queue.isEmpty())
        f.refresh.onDispatched(true)
        f.advanceTo(3500)
        assertEquals(1, f.reads.size)
    }

    @Test fun failedActionDoesNotScheduleOrPostponePreviousAcceptedAction() {
        val f = Fixture()
        assertFalse(f.refresh.onDispatched(false))
        assertTrue(f.queue.isEmpty())
        f.refresh.onDispatched(true)
        f.advanceTo(1000)
        assertFalse(f.refresh.onDispatched(false))
        f.advanceTo(1500)
        assertEquals(1, f.reads.size)
    }

    @Test fun unchangedPageStillGetsOneReadWithoutAnyActionReplay() {
        val f = Fixture()
        var dispatches = 0
        fun action(): Boolean { dispatches++; return true }
        f.refresh.onDispatched(action())
        f.advanceTo(1500)
        f.advanceTo(3000)
        assertEquals(listOf("old"), f.reads)
        assertEquals(1, dispatches)
    }
}
