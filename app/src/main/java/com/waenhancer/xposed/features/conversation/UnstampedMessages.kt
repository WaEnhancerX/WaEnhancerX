package com.waenhancer.xposed.features.conversation

/**
 * The same messages, reporting at most one entry until an iteration over them has finished.
 * Afterwards the real size is reported again, so WhatsApp's "N messages copied" stays correct.
 */
internal class UnstampedMessages<E>(private val messages: Collection<E>) : AbstractCollection<E>() {
    private var allRead = false

    override val size: Int
        get() = if (allRead) messages.size else minOf(1, messages.size)

    override fun iterator(): Iterator<E> {
        val source = messages.iterator()
        allRead = false
        return object : Iterator<E> {
            override fun hasNext(): Boolean = source.hasNext().also { if (!it) allRead = true }
            override fun next(): E = source.next()
        }
    }
}
