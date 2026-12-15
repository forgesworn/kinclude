package app.kinclude

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Rooms this person has left from this phone.
 *
 * Leaving asks the room's creator to remove you; only the creator's phone can,
 * so while it is offline the room's signed state still lists you. The phone
 * closes the room for you at once all the same, and remembers it through a
 * restart, until the signed state says otherwise ([settle]): it shows the
 * removal, or lets you back in after it.
 *
 * Kept under [KEY], one line per room: the room id and, after a space, when
 * the signed state said you joined at the time you left.
 */
class LeftHere(private val read: () -> String?, private val write: (String?) -> Unit) {
    private val _since = MutableStateFlow(
        read()?.lines()?.mapNotNull { l -> l.split(' ').takeIf { it.size == 2 }?.let { (id, at) -> at.toLongOrNull()?.let { id to it } } }?.toMap() ?: emptyMap()
    )
    private val _rooms = MutableStateFlow(_since.value.keys)
    val rooms: StateFlow<Set<String>> = _rooms.asStateFlow()

    operator fun contains(roomId: String) = roomId in _since.value

    /** Record a leave, once its removal request has gone out. [memberSince] is when the signed state says you joined. */
    @Synchronized fun add(roomId: String, memberSince: Long) {
        put(_since.value + (roomId to memberSince))
    }

    /**
     * What the room's signed state now says: whether it lists you as removed, and
     * when it says you joined (null if it no longer lists you). A removal, or a
     * membership newer than the one you left, settles it: the signed state says
     * it from then on.
     */
    @Synchronized fun settle(roomId: String, removed: Boolean, memberSince: Long?): Boolean {
        val left = _since.value[roomId] ?: return false
        if (!removed && memberSince != null && memberSince <= left) return false
        put(_since.value - roomId)
        return true
    }

    @Synchronized fun clear() = put(emptyMap())

    private fun put(m: Map<String, Long>) {
        _since.value = m
        _rooms.value = m.keys
        write(m.takeIf { it.isNotEmpty() }?.entries?.joinToString("\n") { "${it.key} ${it.value}" })
    }

    companion object { const val KEY = "rooms.left" }
}

/** What a room's chat shows of this person's place in it. */
enum class Place { IN, LEFT_HERE, REMOVED }

/**
 * The signed state wins when it says you were removed; otherwise a leave made
 * on this phone closes the room here. A guardian is never told they are out:
 * they stay listed to watch over their child.
 */
fun placeIn(removedBySignedState: Boolean, guardian: Boolean, leftHere: Boolean): Place = when {
    removedBySignedState && !guardian -> Place.REMOVED
    leftHere -> Place.LEFT_HERE
    else -> Place.IN
}
