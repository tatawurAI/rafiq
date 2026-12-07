package ai.tatawur.rafiq.bridge.net

/**
 * Turns the ports of each poll into the ports that are really there. A port counts once it was seen in [polls]
 * polls in a row, and stops counting once it was missing from [polls] polls in a row. So a listener that lives for
 * one poll never becomes a preview, and one poll that misses a port does not end it.
 */
class PortDebounce(
    private val polls: Int = 2,
) {
    private val seenStreak = HashMap<Int, Int>()
    private val missedStreak = HashMap<Int, Int>()
    private val stable = LinkedHashMap<Int, SessionPort>()

    /** Takes one poll's ports and returns the ports that count now, sorted by port. */
    fun update(observed: List<SessionPort>): List<SessionPort> {
        val now = observed.associateBy { it.port }
        for ((port, found) in now) {
            val streak = (seenStreak[port] ?: 0) + 1
            seenStreak[port] = streak
            missedStreak.remove(port)
            // A port that counts follows its latest owner, so a check sees who listens now.
            if (streak >= polls || port in stable) stable[port] = found
        }
        for (port in (seenStreak.keys + stable.keys).filter { it !in now }) {
            seenStreak.remove(port)
            if (port in stable) {
                val missed = (missedStreak[port] ?: 0) + 1
                missedStreak[port] = missed
                if (missed >= polls) {
                    stable.remove(port)
                    missedStreak.remove(port)
                }
            }
        }
        return stable.values.sortedBy { it.port }
    }
}
