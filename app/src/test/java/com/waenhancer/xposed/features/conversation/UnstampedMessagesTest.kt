package com.waenhancer.xposed.features.conversation

import org.junit.Assert.assertEquals
import org.junit.Test

class UnstampedMessagesTest {
    @Test fun `reports a single entry while every message is still read`() {
        val view = UnstampedMessages(listOf("a", "b", "c"))
        val read = mutableListOf<String>()
        val sizes = mutableListOf<Int>()
        val iterator = view.iterator()
        while (iterator.hasNext()) {
            read += iterator.next()
            sizes += view.size
        }
        assertEquals(listOf("a", "b", "c"), read)
        assertEquals(listOf(1, 1, 1), sizes)
    }

    @Test fun `reports the real size once everything has been read`() {
        val view = UnstampedMessages(listOf("a", "b", "c"))
        for (ignored in view) Unit
        assertEquals(3, view.size)
    }

    @Test fun `a second read is unstamped again`() {
        val view = UnstampedMessages(listOf("a", "b"))
        for (ignored in view) Unit
        view.iterator()
        assertEquals(1, view.size)
    }

    @Test fun `an empty selection stays empty`() = assertEquals(0, UnstampedMessages(emptyList<String>()).size)
}
