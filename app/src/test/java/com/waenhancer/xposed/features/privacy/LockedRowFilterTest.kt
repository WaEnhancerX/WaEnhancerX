package com.waenhancer.xposed.features.privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LockedRowFilterTest {
    private val locked = setOf("1@s.whatsapp.net", "9@lid")
    private val ids = { row: Any -> listOf(row as String) }

    @Test
    fun removesLockedRowsIgnoringCase() {
        val rows = listOf("1@S.WHATSAPP.NET", "2@s.whatsapp.net", null)
        assertEquals(listOf("2@s.whatsapp.net", null), LockedRowFilter.list(rows, locked, ids))
    }

    @Test
    fun leavesUntouchedCollectionsAlone() {
        assertNull(LockedRowFilter.list(listOf("2@s.whatsapp.net"), locked, ids))
        assertNull(LockedRowFilter.map(mapOf("a" to "2@s.whatsapp.net"), locked, ids))
    }

    @Test
    fun keepsMapOrderWithoutLockedValues() {
        val rows = linkedMapOf("c" to "3@s.whatsapp.net", "a" to "9@lid", "b" to "2@s.whatsapp.net")
        assertEquals(listOf("c", "b"), LockedRowFilter.map(rows, locked, ids)?.keys?.toList())
    }

    @Test
    fun keepsTheChatTheScreenWasOpenedFor() {
        assertEquals(setOf("9@lid"), LockedRowFilter.withoutRequested(locked, listOf("1@s.whatsapp.net")))
        assertSame(locked, LockedRowFilter.withoutRequested(locked, emptyList()))
    }

    private class GroupJid
    private class UserJid
    private class CallKey(
        @JvmField val peer: UserJid,
        @JvmField val callId: String,
        @JvmField val outgoing: Boolean
    )
    private class Creator(@JvmField val user: UserJid, @JvmField val label: String)
    private class CallRecord(
        @JvmField val creator: Creator,
        @JvmField val key: CallKey,
        @JvmField val group: GroupJid?
    )

    @Test
    fun readsTheChatOfACallRecord() {
        val peer = UserJid()
        val group = GroupJid()
        val record = CallRecord(Creator(UserJid(), "me"), CallKey(peer, "id", false), null)
        assertSame(peer, LockedCallPeer.of(record))
        assertSame(group, LockedCallPeer.of(CallRecord(record.creator, record.key, group)))
    }
}
