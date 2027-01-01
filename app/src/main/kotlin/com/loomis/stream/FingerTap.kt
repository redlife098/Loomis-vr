package com.loomis.stream

/**
 * Direct fingertip typing for the floating keyboard. Pure logic without Android classes, so it is unit tested.
 *
 * The index fingertip is followed as a ray from the eye through the fingertip. [gap] is how far the fingertip
 * still is from the keyboard plane along that ray (meters; negative = past the plane). A key fires once when
 * the gap closes below [FIRE], but only when the finger is armed: at the start, or after the finger has been
 * seen pulled back beyond [ARM]. After a tap the finger must pull back before the next tap can fire, so a
 * fingertip resting close to the glass never types a key twice and a deliberate press types exactly once.
 *
 * [down] stays true while the fingertip is in contact (gap at or below [RELEASE]), so the key under it can
 * show the pressed look and the delete key can repeat while it is held.
 */
class FingerTap {
    /** Ready to fire as soon as the fingertip gets close enough. */
    var armed = false
        private set
    /** Fingertip in contact with the keyboard right now. */
    var down = false
        private set
    private var cooldown = 0f
    private var fireDist = FIRE
    private var releaseDist = RELEASE
    private var armDist = ARM
    private var cooldownSec = COOLDOWN

    fun configure(fire: Float = FIRE, release: Float = RELEASE, arm: Float = ARM, cooldown: Float = COOLDOWN) {
        fireDist = fire.coerceIn(0.015f, 0.065f)
        releaseDist = release.coerceIn(fireDist + 0.010f, 0.095f)
        armDist = arm.coerceIn(releaseDist + 0.010f, 0.140f)
        cooldownSec = cooldown.coerceIn(0.02f, 0.25f)
    }

    /** Forgets everything (keyboard closed, hand gone, pinch in progress). */
    fun reset() {
        armed = false
        down = false
        cooldown = 0f
    }

    /**
     * One frame. [active] false resets the state. Returns true on the frame the key under the fingertip
     * should be typed.
     */
    fun update(dt: Float, active: Boolean, gap: Float): Boolean {
        if (cooldown > 0f) cooldown -= dt
        if (!active) {
            reset()
            return false
        }
        if (down) {
            if (gap > releaseDist) down = false
        } else if (gap > armDist) {
            armed = true
        }
        if (!armed || down || cooldown > 0f) return false
        if (gap <= fireDist) {
            armed = false
            down = true
            cooldown = cooldownSec
            return true
        }
        return false
    }

    companion object {
        /** Fingertip distance from the eye minus palm distance from the camera when the finger points at the keys (meters). */
        const val AHEAD = 0.025f
        /** Gap at which a key fires: the fingertip has reached the glass (meters). */
        const val FIRE = 0.032f
        /** Contact lasts until the fingertip pulls back beyond this (meters). */
        const val RELEASE = 0.055f
        /** The fingertip has to pull back this far before the next tap can fire (meters). */
        const val ARM = 0.078f
        /** Shortest time between two taps (seconds), a guard against depth jitter. */
        const val COOLDOWN = 0.07f
    }
}
