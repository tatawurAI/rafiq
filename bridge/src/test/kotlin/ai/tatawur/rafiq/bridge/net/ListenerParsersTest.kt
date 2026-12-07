package ai.tatawur.rafiq.bridge.net

import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Each tool's output, in the shape the real tool prints, read into the same listeners. */
class ListenerParsersTest {
    @Test
    fun lsof_output_gives_each_listener_its_owner_and_tells_the_two_any_addresses_apart() {
        // `lsof -nP -iTCP -sTCP:LISTEN -F ptn` on macOS. Without the type, `*:` would not say IPv4 or IPv6.
        val output =
            """
            p94139
            f3
            tIPv4
            n127.0.0.1:51778
            f4
            tIPv6
            n*:51779
            f5
            tIPv4
            n*:51780
            f6
            tIPv6
            n[::1]:51781
            p94200
            f7
            tIPv4
            n100.64.0.1:4000
            f8
            tIPv6
            n[fe80::1%lo0]:4001
            """.trimIndent()

        assertEquals(
            listOf(
                Listener(51778, 94139, Binding.LOOPBACK_V4),
                Listener(51779, 94139, Binding.ANY_V6),
                Listener(51780, 94139, Binding.ANY_V4),
                Listener(51781, 94139, Binding.LOOPBACK_V6),
                Listener(4000, 94200, null),
                Listener(4001, 94200, null),
            ),
            ListenerParsers.lsof(output),
        )
    }

    @Test
    fun ss_output_lists_every_owner_of_a_shared_socket_and_an_unknown_owner_as_null() {
        // `ss -H -ltnp` on Linux. Without root, sockets of other users have no users column.
        val output =
            """
            LISTEN 0      4096       127.0.0.53%lo:53         0.0.0.0:*    users:(("systemd-resolve",pid=612,fd=14))
            LISTEN 0      511        127.0.0.1:5173           0.0.0.0:*    users:(("node",pid=4321,fd=21))
            LISTEN 0      511              *:3000                   *:*    users:(("node",pid=4400,fd=19),("node",pid=4401,fd=19))
            LISTEN 0      128          0.0.0.0:8000           0.0.0.0:*    users:(("python3",pid=4500,fd=3))
            LISTEN 0      128             [::]:8001              [::]:*    users:(("python3",pid=4501,fd=3))
            LISTEN 0      4096           [::1]:8080              [::]:*    users:(("java",pid=5000,fd=40))
            LISTEN 0      244        127.0.0.1:5432           0.0.0.0:*
            LISTEN 0      4096 [::ffff:127.0.0.1]:9000              *:*    users:(("php",pid=6000,fd=8))
            LISTEN 0      511       100.64.0.1:4000           0.0.0.0:*    users:(("node",pid=4321,fd=22))
            LISTEN 0      4096       [::1]%lo:8081              [::]:*    users:(("java",pid=5000,fd=41))
            """.trimIndent()

        assertEquals(
            listOf(
                Listener(53, 612, null),
                Listener(5173, 4321, Binding.LOOPBACK_V4),
                Listener(3000, 4400, Binding.ANY_V6),
                Listener(3000, 4401, Binding.ANY_V6),
                Listener(8000, 4500, Binding.ANY_V4),
                Listener(8001, 4501, Binding.ANY_V6),
                Listener(8080, 5000, Binding.LOOPBACK_V6),
                Listener(5432, null, Binding.LOOPBACK_V4),
                Listener(9000, 6000, Binding.LOOPBACK_V4),
                Listener(4000, 4321, null),
                // Bound to one interface: not an address the bridge connects to.
                Listener(8081, 5000, null),
            ),
            ListenerParsers.ss(output),
        )
    }

    @Test
    fun proc_net_tcp_keeps_listening_sockets_with_their_inodes() {
        val tcp =
            """
            sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
             0: 0100007F:1435 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41001 1 0000000000000000 100 0 0 10 0
             1: 00000000:1F40 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41005 1 0000000000000000 100 0 0 10 0
             2: 0100007F:1F90 0100007F:C350 01 00000000:00000000 00:00000000 00000000  1000        0 41006 1 0000000000000000 20 4 30 10 -1
             3: 01004064:0FA0 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41007 1 0000000000000000 100 0 0 10 0
            """.trimIndent()
        val tcp6 =
            """
            sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
             0: 00000000000000000000000001000000:1F90 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41002 1 0000000000000000 100 0 0 10 0
             1: 00000000000000000000000000000000:0BB8 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41003 1 0000000000000000 100 0 0 10 0
             2: 0000000000000000FFFF00000100007F:2328 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 41004 1 0000000000000000 100 0 0 10 0
            """.trimIndent()

        assertEquals(
            listOf(
                ListenerParsers.ProcSocket(5173, 41001, Binding.LOOPBACK_V4),
                ListenerParsers.ProcSocket(8000, 41005, Binding.ANY_V4),
                ListenerParsers.ProcSocket(4000, 41007, null),
            ),
            ListenerParsers.procNetTcp(tcp, v6 = false, order = ByteOrder.LITTLE_ENDIAN),
        )
        assertEquals(
            listOf(
                ListenerParsers.ProcSocket(8080, 41002, Binding.LOOPBACK_V6),
                ListenerParsers.ProcSocket(3000, 41003, Binding.ANY_V6),
                ListenerParsers.ProcSocket(9000, 41004, Binding.LOOPBACK_V4),
            ),
            ListenerParsers.procNetTcp(tcp6, v6 = true, order = ByteOrder.LITTLE_ENDIAN),
        )
    }

    @Test
    fun only_a_socket_link_gives_an_inode() {
        assertEquals(41001L, ListenerParsers.socketInode("socket:[41001]"))
        assertNull(ListenerParsers.socketInode("pipe:[41001]"))
        assertNull(ListenerParsers.socketInode("/dev/null"))
    }

    @Test
    fun only_exact_loopback_and_any_address_spellings_are_kept() {
        for (host in listOf("127.0.0.2", "127.1", "localhost", "2130706433", "::2", "100.64.0.1", "127.0.0.1%lo")) {
            assertNull(ListenerParsers.bindingOf(host), host)
        }
    }
}
