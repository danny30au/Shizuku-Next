package moe.shizuku.manager.module

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** Where a command a module's page asked for came from. */
enum class ModuleCommandSource {
    WEB_UI,
    ACTION,
    SERVICE
}

/** A command about to run, for the user to look at first. */
data class ModuleCommandRequest(
    val module: AdbModule,
    val source: ModuleCommandSource,
    val command: String
)

/**
 * The `window.Shizuku` object a module's WebUI talks to.
 *
 * A module's page runs inside this app, so this object is the whole of what it can reach: the
 * information the format says it gets, and - only when the module asked for a shell bridge, access
 * is Full, and the module is switched on - a way to run a command. Every answer is JSON, in the
 * shape the format documents, so a page written for any implementation of it works here.
 *
 * The WebView that owns this object is created with internet access switched off: a page with a
 * bridge into a shell does not also get to talk to a network this app cannot see.
 */
class ModuleJsBridge(
    private val module: AdbModule,
    openSettings: () -> Unit,
    runCommand: suspend (String, Int) -> ModuleActionResult,
) {
    private val disposed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var openSettingsCallback: (() -> Unit)? = openSettings

    @Volatile
    private var runCommandCallback: (suspend (String, Int) -> ModuleActionResult)? = runCommand

    /**
     * Cancels any in-flight WebUI commands and clears UI callback references once the WebView
     * hosting this bridge is disposed.
     */
    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        openSettingsCallback = null
        runCommandCallback = null
        scope.cancel()
    }

    @JavascriptInterface
    fun getModuleInfo(): String =
        ModuleWebUi.moduleInfoJson(
            module = module,
            mode = ModuleSettings.getAccessMode(),
            trusted = ModuleSettings.isTrusted(module.id),
            backgroundAllowed = ModuleSettings.allowsBackground()
        )

    @JavascriptInterface
    fun exec(command: String): String = runCommandJson(command, ModuleRunLimits.SCRIPT_TIMEOUT_SECONDS)

    /**
     * The same, with the options object the format defines.
     *
     * The timeout is honoured, clamped to the range the format documents; the others - stdin, a
     * working directory and extra environment variables - would each be a way to make the command
     * something other than what the user approved, and a bridge that quietly ignores an option is
     * worse than one that says it cannot: a page asking for those gets a refusal naming the option,
     * and so does one whose timeout is not a number.
     */
    @JavascriptInterface
    fun execWithOptions(command: String, optionsJson: String?): String =
        when (val options = ModuleWebUi.optionsFrom(optionsJson)) {
            is ModuleWebUi.Options.Refused -> ModuleWebUi.refusedJson(options.reason)
            is ModuleWebUi.Options.Supported -> runCommandJson(command, options.timeoutSeconds)
        }

    /**
     * Opens this app's module settings, over the module list.
     *
     * This is navigation, not a command: there is nothing to run, so there is nothing to review,
     * and no gate to be behind - the page that most needs the person at these settings is the one
     * whose module cannot run anything yet, which is why Safe mode gets this too. The page cannot
     * flip the switches itself; the most it can do is bring the person to the room where they can.
     */
    @JavascriptInterface
    fun openSettings(): String {
        val callback = openSettingsCallback ?: return ModuleWebUi.refusedJson("WebUI closed.")
        if (disposed.get()) return ModuleWebUi.refusedJson("WebUI closed.")
        // A JavascriptInterface method runs on the WebView's bridge thread; the screens do not.
        mainHandler.post {
            if (!disposed.get()) callback()
        }
        return ModuleWebUi.ackJson()
    }

    private fun runCommandJson(command: String, timeoutSeconds: Int): String {
        if (disposed.get()) {
            return ModuleWebUi.refusedJson("WebUI closed.")
        }
        val runner = runCommandCallback ?: return ModuleWebUi.refusedJson("WebUI closed.")
        val mode = ModuleSettings.getAccessMode()
        if (!ModuleWebUi.canUseShellBridge(module, mode, ModuleSettings.isTrusted(module.id))) {
            return ModuleWebUi.refusedJson("This module has no shell bridge.")
        }

        val deferred = scope.async { runner(command, timeoutSeconds) }
        val result = try {
            runBlocking { deferred.await() }
        } catch (_: CancellationException) {
            return ModuleWebUi.refusedJson("WebUI closed.")
        }

        return ModuleWebUi.execResultJson(result, result.exitCode == ModuleRunLimits.TIMEOUT_EXIT_CODE)
    }
}

/**
 * The first option in [optionsJson] this bridge does not implement, or null when there is none.
 *
 * The check is a search rather than a parse on purpose: the answer to a missing option is the same
 * whatever else the object holds, and a malformed one is the page's to fix.
 */
private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

private val UNSUPPORTED_OPTION_PATTERNS = listOf("stdin", "cwd", "env", "envVars", "workingDirectory")
    .map { name -> name to Regex("\"\\s*$name\\s*\"") }

internal fun unsupportedOption(optionsJson: String?): String? {
    val json = optionsJson?.takeIf { it.isNotBlank() } ?: return null

    return UNSUPPORTED_OPTION_PATTERNS
        .firstOrNull { (_, pattern) -> pattern.containsMatchIn(json) }
        ?.first
}
