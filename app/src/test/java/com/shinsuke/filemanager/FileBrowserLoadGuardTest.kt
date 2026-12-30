package com.shinsuke.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileBrowserLoadGuardTest {

    @Test
    fun slowA_then_fastB_dropsStaleAResult() {
        val guard = DisplayRequestGuard()
        val reqA = guard.begin(DisplayRequestKey("/a", 0, false, 0, true, "", isSearch = false))
        val reqB = guard.begin(DisplayRequestKey("/b", 0, false, 0, true, "", isSearch = false))

        assertTrue("Latest request B must apply", guard.shouldApply(reqB))
        assertFalse("Stale request A must be dropped", guard.shouldApply(reqA))
    }

    @Test
    fun search_then_backToDir_dropsSearchResult() {
        val guard = DisplayRequestGuard()
        val searchReq = guard.begin(DisplayRequestKey("/a", 0, false, 0, true, "cat", isSearch = true))
        val backReq = guard.begin(DisplayRequestKey("/parent", 0, false, 0, true, "", isSearch = false))

        assertFalse("Old search result must not overwrite parent directory", guard.shouldApply(searchReq))
        assertTrue("Back directory load must apply", guard.shouldApply(backReq))
    }

    @Test
    fun sameDirReload_invalidatesPreviousInFlightLoad() {
        val guard = DisplayRequestGuard()
        val first = guard.begin(DisplayRequestKey("/same", 0, false, 0, true, "", isSearch = false))
        val reload = guard.begin(DisplayRequestKey("/same", 0, false, 0, true, "", isSearch = false))

        assertFalse("First in-flight load must be ignored after reload", guard.shouldApply(first))
        assertTrue("Reload must apply", guard.shouldApply(reload))
    }

    @Test
    fun settingsChange_invalidatesPreviousRequest() {
        val guard = DisplayRequestGuard()
        val before = guard.begin(DisplayRequestKey("/a", 0, false, 0, true, "", isSearch = false))
        val after = guard.begin(DisplayRequestKey("/a", 0, true, 1, false, "", isSearch = false))

        assertEquals(before.gen + 1, after.gen)
        assertFalse(guard.shouldApply(before))
        assertTrue(guard.shouldApply(after))
    }
}
