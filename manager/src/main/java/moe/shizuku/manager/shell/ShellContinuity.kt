package moe.shizuku.manager.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * The shell's session and its transcript, for as long as the app is running.
 *
 * The shell is opened from the Labs list rather than being a page of its own, which means it is
 * built when it is opened and thrown away when it is left: anything held in `remember` inside it
 * leaves with it. That is fine for which sheet is open and what is typed in the field, and it is
 * not fine for the session and the output, because a shell you cannot leave for a moment without
 * losing what you ran is not a shell. They live here instead.
 *
 * [incoming] belongs here for the same reason and takes a little explaining: the command writes
 * its output from another thread through this channel, and the screen drains it on the main one.
 * Left unread while the screen is closed, a bounded DROP_OLDEST channel keeps the latest lines
 * until it is drained again without letting runaway output exhaust heap memory.
 */
object ShellContinuity {

    private const val MAX_BUFFERED_LINES = 2000

    /** Runs shell commands across screen navigation so running state and Stop control stay intact. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The working directory and anything exported, carried from command to command. */
    val session: ShellSession by lazy { ShellSession() }

    /** Everything that has been run and everything it printed. */
    val lines = mutableStateListOf<ShellLine>()

    /** Output on its way to [lines]. */
    val incoming = Channel<ShellLine>(
        capacity = MAX_BUFFERED_LINES,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Whether a command is currently executing in [session]. */
    var running by mutableStateOf(false)

    /** The backend running the active command, so Stop stays accurately enabled on re-entry. */
    var runningBackend by mutableStateOf(ShellBackend.SHIZUKU)

    /** The current working directory mirrored for Compose state. */
    var cwd by mutableStateOf(session.cwd)

    /** Whether the initial intro and preferred working directory have already been set up. */
    var initialized: Boolean = false
}
