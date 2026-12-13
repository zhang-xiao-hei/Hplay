package com.hpplay.media

import com.hpplay.iap2.message.Iap2MediaRemoteCommand

/**
 * Admission policy for media transport commands that come from the head unit's own buttons.
 *
 * Two situations have to be told apart without any help from the caller:
 *
 * - The same wheel press can reach us twice. A head unit may inject the button as a window key
 *   event (which the host activity forwards) *and* let the system route it through the media
 *   session, so the track would skip twice. A repeat of the same command inside
 *   [duplicateWindowMillis] is therefore absorbed.
 * - The phone may not have opened its media-remote iAP2 session yet (just connected, or only video
 *   is up). A press is then held for [holdMillis] and replayed as soon as that session goes live,
 *   instead of being dropped.
 *
 * Pure logic with an injected clock so it can be unit tested without a device.
 */
internal class MediaCommandGate(
    private val duplicateWindowMillis: Long = 200L,
    private val holdMillis: Long = 10_000L,
) {
    private var lastCommand: Iap2MediaRemoteCommand? = null
    private var lastCommandAt = 0L
    private var heldCommand: Iap2MediaRemoteCommand? = null
    private var heldAt = 0L

    /** True when [command] should be delivered now; false when it repeats the previous press. */
    fun accept(command: Iap2MediaRemoteCommand, nowMillis: Long): Boolean {
        if (lastCommand == command && nowMillis - lastCommandAt < duplicateWindowMillis) return false
        lastCommand = command
        lastCommandAt = nowMillis
        return true
    }

    /** Keep a command whose delivery failed, so it can be replayed once the session is live. */
    fun hold(command: Iap2MediaRemoteCommand, nowMillis: Long) {
        heldCommand = command
        heldAt = nowMillis
    }

    /** The command to replay now, or null when nothing is held or it has gone stale. */
    fun takeHeld(nowMillis: Long): Iap2MediaRemoteCommand? {
        val command = heldCommand ?: return null
        heldCommand = null
        return command.takeIf { nowMillis - heldAt <= holdMillis }
    }

    fun clear() {
        lastCommand = null
        lastCommandAt = 0L
        heldCommand = null
        heldAt = 0L
    }
}