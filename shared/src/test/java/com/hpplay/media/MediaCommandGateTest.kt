package com.hpplay.media

import com.hpplay.iap2.message.Iap2MediaRemoteCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCommandGateTest {
    @Test
    fun theSamePressArrivingTwiceIsDeliveredOnce() {
        val gate = MediaCommandGate(duplicateWindowMillis = 200L)
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_000L))
        assertFalse(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_050L))
    }

    @Test
    fun aDeliberateSecondTapIsDelivered() {
        val gate = MediaCommandGate(duplicateWindowMillis = 200L)
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_000L))
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_400L))
    }

    @Test
    fun differentCommandsAreNeverFoldedTogether() {
        val gate = MediaCommandGate(duplicateWindowMillis = 200L)
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_000L))
        assertTrue(gate.accept(Iap2MediaRemoteCommand.PREVIOUS, nowMillis = 1_010L))
    }

    @Test
    fun aHeldCommandIsReplayedWhileItIsStillFresh() {
        val gate = MediaCommandGate(holdMillis = 10_000L)
        gate.hold(Iap2MediaRemoteCommand.PLAY, nowMillis = 5_000L)
        assertEquals(Iap2MediaRemoteCommand.PLAY, gate.takeHeld(nowMillis = 6_000L))
        assertNull(gate.takeHeld(nowMillis = 6_100L))
    }

    @Test
    fun aStaleHeldCommandIsDropped() {
        val gate = MediaCommandGate(holdMillis = 10_000L)
        gate.hold(Iap2MediaRemoteCommand.NEXT, nowMillis = 5_000L)
        assertNull(gate.takeHeld(nowMillis = 20_000L))
    }

    @Test
    fun clearForgetsBothTheLastPressAndTheHeldOne() {
        val gate = MediaCommandGate(duplicateWindowMillis = 200L)
        gate.hold(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_000L)
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_000L))
        gate.clear()
        assertTrue(gate.accept(Iap2MediaRemoteCommand.NEXT, nowMillis = 1_010L))
        assertNull(gate.takeHeld(nowMillis = 1_020L))
    }
}