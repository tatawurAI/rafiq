package ai.tatawur.rafiq.widget

/**
 * What [CoverGateActivity] does once Android has had its say on the unlock, free of Android so it runs in JVM
 * tests. An action acts only on an unlocked phone, or when its route needs no unlock. Only then does it count
 * as a tap for unfold continuity: a cancelled or failed unlock, or a phone still locked, is no act on the card.
 */
internal object CoverGate {
    /**
     * Records the tap with [recordTap], then runs [action] with [go], when the phone allows it.
     *
     * @param deviceLocked true while the phone still needs its PIN, pattern or biometric.
     * @return true when it acted.
     */
    fun act(
        action: CoverAction,
        deviceLocked: Boolean,
        recordTap: (CoverAction) -> Unit,
        go: (CoverAction) -> Unit,
    ): Boolean {
        if (action.route.needsUnlock && deviceLocked) return false
        recordTap(action)
        go(action)
        return true
    }
}
