package com.waenhancer.xposed.features.privacy

import com.waenhancer.xposed.utils.HostFields
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Finds whom a WhatsApp call record belongs to.
 *
 * A record also carries the JID of the device that created the call, which is the own account for
 * outgoing calls, so the nearest JID in the object is not necessarily the chat. A group call
 * belongs to its group; any other call to the user JID stored in the record's key, the object
 * that holds that JID with the call id string and the direction flag.
 */
internal object LockedCallPeer {
    private const val GROUP_JID = "GroupJid"
    private const val USER_JID = "UserJid"

    /** The JID object of the chat a call record belongs to, or null when it cannot be told. */
    fun of(record: Any): Any? {
        val fields = instanceFields(record.javaClass)
        fields.firstOrNull { it.type.simpleName == GROUP_JID }
            ?.let { read(it, record) }
            ?.let { return it }
        for (field in fields) {
            val members = instanceFields(field.type)
            val peer = members.singleOrNull { it.type.simpleName == USER_JID } ?: continue
            if (members.none { it.type == String::class.java }) continue
            if (members.none { it.type == Boolean::class.javaPrimitiveType }) continue
            val key = read(field, record) ?: continue
            return read(peer, key)
        }
        return null
    }

    private fun instanceFields(type: Class<*>): List<Field> =
        if (type.isPrimitive || type.name.startsWith("java.")) emptyList()
        else HostFields.declared(type).filterNot { Modifier.isStatic(it.modifiers) }

    private fun read(field: Field, owner: Any): Any? {
        field.isAccessible = true
        return field.get(owner)
    }
}
