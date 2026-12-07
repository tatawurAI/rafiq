package ai.tatawur.rafiq.bridge.net

import java.net.InetAddress
import java.net.ServerSocket

/**
 * A stand-in dev server for [SessionPortsRealProcessTest]: listens on a free port of `127.0.0.1`, prints the port,
 * and exits when its standard input closes. It accepts nothing, since the bridge never connects to detect a port.
 */
object ListenOnce {
    @JvmStatic
    fun main(args: Array<String>) {
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { socket ->
            println(socket.localPort)
            System.out.flush()
            System.`in`.read()
        }
    }
}
