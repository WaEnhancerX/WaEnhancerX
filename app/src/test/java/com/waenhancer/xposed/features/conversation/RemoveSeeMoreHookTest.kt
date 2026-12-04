package com.waenhancer.xposed.features.conversation

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoveSeeMoreHookTest {
    @Test fun `collapsed first page loses its character limit`() =
        assertEquals(Int.MAX_VALUE, RemoveSeeMoreHook.expandedLimit(1, 768))

    @Test fun `other pages keep their own limit`() {
        assertEquals(768, RemoveSeeMoreHook.expandedLimit(0, 768))
        assertEquals(768, RemoveSeeMoreHook.expandedLimit(2, 768))
    }
}
