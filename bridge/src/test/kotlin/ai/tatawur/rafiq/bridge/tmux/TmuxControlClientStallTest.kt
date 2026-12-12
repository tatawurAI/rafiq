package ai.tatawur.rafiq.bridge.tmux

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * tmux can stop writing with a reply still queued, after it pauses a pane from inside its write callback, and
 * writes again only once something new is queued. A stand-in for `tmux -C` does that on purpose, every time.
 */
@Timeout(60)
class TmuxControlClientStallTest {
    @TempDir
    lateinit var dir: Path

    private var client: TmuxControlClient? = null

    @AfterEach
    fun cleanUp() {
        client?.close()
    }

    @Test
    fun a_reply_tmux_holds_back_until_the_next_command_still_reaches_a_client_that_waits_for_it() {
        val fake = dir.resolve("tmux")
        Files.writeString(fake, HOLDS_BACK_A_REPLY)
        fake.toFile().setExecutable(true)
        val view =
            TmuxControlClient(TmuxServer("unused", fake.toString()), "\$1", "rafiq-view-stall", TerminalLimits()) {}
        client = view

        // The reply to `refresh-client -f` is held back. Without a nudge, start waits for it until it times out.
        view.start(COLS, ROWS)

        assertEquals("%1", view.paneId)
    }

    private companion object {
        const val COLS = 80
        const val ROWS = 24

        /** Answers each command as `tmux -C` does, but holds the reply to `refresh-client -f` until the next one. */
        val HOLDS_BACK_A_REPLY =
            """
            #!/bin/sh
            n=0
            held=''
            while IFS= read -r command; do
              n=${'$'}((n + 1))
              case "${'$'}command" in
                *window_width*) body='80 24
            ' ;;
                *window_id*) body='@1 %1
            ' ;;
                *) body='' ;;
              esac
              reply="${'$'}(printf '%%begin 1 %d 1\n%s%%end 1 %d 1' "${'$'}n" "${'$'}body" "${'$'}n")"
              case "${'$'}command" in
                'refresh-client -f'*) held="${'$'}reply"; continue ;;
              esac
              if [ -n "${'$'}held" ]; then printf '%s\n' "${'$'}held"; held=''; fi
              printf '%s\n' "${'$'}reply"
            done
            """.trimIndent() + "\n"
    }
}
