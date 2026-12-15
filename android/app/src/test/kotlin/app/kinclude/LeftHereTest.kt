package app.kinclude

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Leaving a room while its creator is offline: only the creator's phone can
 * remove a member, so the signed state still lists you. The chat closes here
 * all the same, and stays closed through a restart, until the signed state
 * removes you or lets you back in.
 */
class LeftHereTest {
    private var saved: String? = null
    private fun phone() = LeftHere({ saved }) { saved = it }

    @Test fun aLeaveTheCreatorHasNotSeenClosesTheRoomHere() {
        val left = phone()
        assertEquals(Place.IN, placeIn(removedBySignedState = false, guardian = false, leftHere = "room" in left))
        left.add("room", memberSince = 100)
        // The creator is offline: no signed removal, yet the chat is closed.
        assertEquals(Place.LEFT_HERE, placeIn(removedBySignedState = false, guardian = false, leftHere = "room" in left))
        assertEquals(setOf("room"), left.rooms.value)
        // The same signed state, read again, changes nothing.
        assertFalse(left.settle("room", removed = false, memberSince = 100))
        assertTrue("room" in left)
    }

    @Test fun itStaysClosedThroughARestart() {
        phone().add("room", 100)
        assertTrue("room" in phone())
    }

    @Test fun theSignedRemovalTakesOver() {
        val left = phone()
        left.add("room", 100)
        assertEquals(Place.REMOVED, placeIn(removedBySignedState = true, guardian = false, leftHere = "room" in left))
        assertTrue(left.settle("room", removed = true, memberSince = null))
        assertFalse("room" in phone())
        assertNull(saved)
    }

    @Test fun removedAndLetBackInBeforeTheChatWasOpened() {
        val left = phone()
        left.add("room", 100)
        // The phone was off through the removal; the newest signed state lists them again, joined later.
        assertTrue(left.settle("room", removed = false, memberSince = 200))
        assertFalse("room" in phone())
        assertEquals(Place.IN, placeIn(removedBySignedState = false, guardian = false, leftHere = "room" in left))
    }

    @Test fun aGuardianIsNeverToldTheyAreOut() {
        assertEquals(Place.IN, placeIn(removedBySignedState = true, guardian = true, leftHere = false))
    }
}
