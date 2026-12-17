package com.shinsuke.filemanager

import org.junit.Assert.assertEquals
import org.junit.Test

class FnvHashTest {
    @Test
    fun fnv1a64MatchesStandardVector() {
        // Standard FNV-1a 64-bit empty & "foobar" test vectors
        assertEquals(0xcbf29ce484222325UL.toLong(), ThumbEngine.fnv1a64(""))
        assertEquals(0x85944171f73967e8UL.toLong(), ThumbEngine.fnv1a64("foobar"))
    }
}
