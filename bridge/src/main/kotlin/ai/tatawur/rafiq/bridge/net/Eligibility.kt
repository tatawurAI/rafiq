package ai.tatawur.rafiq.bridge.net

/**
 * The eligibility rule of [SessionPorts], as pure functions of one snapshot. Every gate of the relay and of previews
 * reaches a port through here.
 */
object Eligibility {
    /**
     * Whether [port] is eligible for a session whose processes are [tree], given every [listeners] on the machine.
     *
     * @param commands process names by pid, for the label of an eligible port.
     * @param reserved Rafiq's own ports, which are never eligible.
     */
    fun check(
        port: Int,
        listeners: List<Listener>,
        tree: Set<Long>,
        commands: Map<Long, String>,
        reserved: Set<Int>,
    ): PortCheck {
        val reachable = listeners.filter { it.port == port && it.binding != null }
        return when {
            port < SessionPorts.MIN_PORT || port in reserved -> {
                PortCheck.Reserved
            }

            reachable.isEmpty() -> {
                PortCheck.NotListening
            }

            // One listener of someone else's on the port is enough to refuse it: the bridge could reach that one.
            reachable.any { it.pid == null || it.pid !in tree } -> {
                PortCheck.NotInSession
            }

            else -> {
                val owner = reachable.mapNotNull { it.pid }.min()
                val address = if (reachable.any { it.binding?.isV4 == true }) Loopback.V4 else Loopback.V6
                PortCheck.Eligible(SessionPort(port, owner, commands[owner].orEmpty(), address))
            }
        }
    }

    /** Every eligible port of the session, sorted by port. A port no process of [tree] listens on is not looked at. */
    fun ports(
        listeners: List<Listener>,
        tree: Set<Long>,
        commands: Map<Long, String>,
        reserved: Set<Int>,
    ): List<SessionPort> =
        listeners
            .filter { it.pid in tree }
            .map { it.port }
            .distinct()
            .sorted()
            .mapNotNull { (check(it, listeners, tree, commands, reserved) as? PortCheck.Eligible)?.port }
}
