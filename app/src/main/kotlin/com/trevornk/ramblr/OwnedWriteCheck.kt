package com.trevornk.ramblr

/** Only the in-process editor calls this, inside the write carrying the one-shot attempt key. */
internal class OwnedWriteCheck(private val key: String, private val epoch: Long) {
    private var expected: String? = null
    private var mutation: Long? = null
    private var closed = false

    fun mutated(
        key: String, epoch: Long, before: String, expected: String, after: String, now: Long,
    ): Boolean {
        if (closed || mutation != null || key != this.key || epoch != this.epoch) return false
        if (before == expected || after != expected) return false
        this.expected = expected
        mutation = now
        return true
    }

    fun preDraw(epoch: Long, current: String, now: Long): Pair<Long, Long>? {
        val at = mutation ?: return null
        val result = if (epoch == this.epoch && current == expected) at to now else null
        clear()
        return result
    }

    fun clear() {
        closed = true
        expected = null
        mutation = null
    }
}
