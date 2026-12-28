package com.example.server

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Standalone background server process launched with UID 2000 (shell) via app_process:
 *
 * CLASSPATH=/data/app/.../base.apk nohup app_process /system/bin com.example.server.FakeStandbyServer <port> <token> &
 *
 * Runs persistently in the background independently of Wi-Fi or adbd wireless debugging state.
 * Listens on:
 * 1. Unix Domain Socket (LocalServerSocket: "fake_standby_shell_server")
 * 2. Localhost TCP Socket (127.0.0.1:<port>, default 53921)
 *
 * Supported commands:
 * - ping          -> PONG (unauthenticated liveness probe)
 * - auth_ping     -> AUTH_OK (verifies auth token matches current app install)
 * - version       -> V3 (authenticated)
 * - collapse      -> runs `cmd statusbar collapse`
 * - wake          -> runs `input keyevent 224` + best-effort `wm dismiss-keyguard`
 * - power_guard   -> session-scoped power button & lock suppression ONLY while client stays connected
 * - power_restore -> restores all overridden power/lock settings immediately
 * - exit          -> restores all overridden power/lock settings and exits server
 */
@Keep
object FakeStandbyServer {

    private const val TAG = "FakeStandbyServer"
    const val PROTOCOL_VERSION = 3
    const val DEFAULT_PORT = 53921
    const val SOCKET_NAME = "fake_standby_shell_server"

    private const val VALUE_UNSET = "__UNSET__"
    private const val LEGACY_BACKUP_FILE_PATH = "/data/local/tmp/.fake_standby_power_orig"
    private const val BACKUP_FILE_PATH = "/data/local/tmp/.fake_standby_power_backup"
    private const val TEMP_LOCK_AFTER_TIMEOUT_MS = "600000" // 10 minutes grace during FakeStandby only
    private const val POST_PRESS_HOLD_MS = 2500L
    private const val GETEVENT_STARTUP_CHECK_MS = 120L
    internal const val MAX_SHORT_PRESS_MS = 600L

    data class SettingRef(val namespace: String, val key: String)

    private val SETTING_SHORT_PRESS = SettingRef("global", "power_button_short_press")
    private val SETTING_INSTANT_LOCK = SettingRef("secure", "lockscreen.power_button_instantly_locks")
    private val SETTING_LOCK_AFTER_TIMEOUT = SettingRef("secure", "lock_screen_lock_after_timeout")

    private val ALL_GUARD_SETTINGS = listOf(
        SETTING_SHORT_PRESS,
        SETTING_INSTANT_LOCK,
        SETTING_LOCK_AFTER_TIMEOUT
    )

    enum class PowerKeyEvent { DOWN, UP }

    @Volatile
    private var isRunning = true

    private val powerGuardLock = Any()
    private val activePowerGuardId = AtomicLong(0L)

    @Volatile
    private var activePowerGuardProcess: Process? = null

    private val savedSettings = LinkedHashMap<SettingRef, String>()

    @JvmStatic
    fun main(args: Array<String>) {
        println("$TAG: Starting server process v$PROTOCOL_VERSION (PID: ${android.os.Process.myPid()}, UID: ${android.os.Process.myUid()})")

        val port = if (args.isNotEmpty()) {
            args[0].toIntOrNull() ?: DEFAULT_PORT
        } else {
            DEFAULT_PORT
        }

        val authToken = if (args.size > 1) {
            args[1].trim()
        } else {
            ""
        }

        // Recover power button & lock settings immediately if a previous daemon crashed during FakeStandby
        synchronized(powerGuardLock) {
            restoreAllSettingsLocked(forceFromBackup = true)
        }

        // Guarantee restoration if the daemon process shuts down gracefully
        try {
            Runtime.getRuntime().addShutdownHook(Thread {
                synchronized(powerGuardLock) {
                    destroyActivePowerGuardProcessLocked()
                    restoreAllSettingsLocked(forceFromBackup = true)
                }
            })
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to register shutdown hook: ${e.message}")
        }

        println("$TAG: Configured on port $port, token length: ${authToken.length}")

        // 1. Start LocalSocket (Unix Domain Socket) listener thread (non-daemon for persistence)
        startUnixSocketListener(authToken)

        // 2. Start Localhost TCP Socket listener on loopback 127.0.0.1 (non-daemon for persistence)
        startTcpSocketListener(port, authToken)

        println("$TAG: Listeners initialized. Server ready.")

        // Keep main thread alive permanently
        while (isRunning) {
            try {
                Thread.sleep(60000)
            } catch (ignored: Throwable) {
                // Never exit on interrupt
            }
        }
        println("$TAG: Server stopped.")
    }

    private fun startUnixSocketListener(authToken: String) {
        thread(isDaemon = false, name = "UnixSocketListener") {
            while (isRunning) {
                var server: LocalServerSocket? = null
                try {
                    server = LocalServerSocket(SOCKET_NAME)
                    println("$TAG: Unix domain socket listening on @$SOCKET_NAME")
                    while (isRunning) {
                        try {
                            val client = server.accept()
                            handleUnixClient(client, authToken)
                        } catch (e: Exception) {
                            if (!isRunning) break
                            Log.e(TAG, "Error accepting Unix client", e)
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Unix domain socket error (SELinux or in-use): ${e.message}")
                    try { Thread.sleep(3000) } catch (ignored: Throwable) {}
                } finally {
                    try { server?.close() } catch (ignored: Throwable) {}
                }
            }
        }
    }

    private fun handleUnixClient(client: LocalSocket, authToken: String) {
        thread(isDaemon = true) {
            try {
                client.soTimeout = 3000
                client.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.inputStream))
                    val writer = PrintWriter(s.outputStream, true)
                    handleClientSession(reader, writer, authToken) { timeoutMs ->
                        s.soTimeout = timeoutMs
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling Unix client request", e)
            }
        }
    }

    private fun startTcpSocketListener(port: Int, authToken: String) {
        thread(isDaemon = false, name = "TcpSocketListener") {
            val loopback = try {
                InetAddress.getByName("127.0.0.1")
            } catch (e: Throwable) {
                null
            }

            while (isRunning) {
                var serverSocket: ServerSocket? = null
                try {
                    serverSocket = if (loopback != null) {
                        ServerSocket(port, 50, loopback)
                    } else {
                        ServerSocket(port, 50)
                    }
                    println("$TAG: TCP socket listening on 127.0.0.1:$port")

                    while (isRunning) {
                        try {
                            val client = serverSocket.accept()
                            handleTcpClient(client, authToken)
                        } catch (e: Exception) {
                            if (!isRunning) break
                            Log.e(TAG, "Error accepting TCP client", e)
                        }
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "Could not bind TCP socket on 127.0.0.1:$port: ${e.message}")
                    try { Thread.sleep(3000) } catch (ignored: Throwable) {}
                } finally {
                    try { serverSocket?.close() } catch (ignored: Throwable) {}
                }
            }
        }
    }

    private fun handleTcpClient(client: Socket, authToken: String) {
        thread(isDaemon = true) {
            try {
                client.soTimeout = 3000
                client.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    val writer = PrintWriter(s.getOutputStream(), true)
                    handleClientSession(reader, writer, authToken) { timeoutMs ->
                        s.soTimeout = timeoutMs
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling TCP client request", e)
            }
        }
    }

    private fun handleClientSession(
        reader: BufferedReader,
        writer: PrintWriter,
        authToken: String,
        setTimeout: (Int) -> Unit
    ) {
        val line = reader.readLine()?.trim().orEmpty()
        if (line.isEmpty()) {
            writer.println("ERR_EMPTY")
            writer.flush()
            return
        }

        val parts = line.split(" ", limit = 2)
        val token = parts.getOrNull(0).orEmpty()
        val action = parts.getOrNull(1).orEmpty().ifEmpty { token }

        if (!isAuthorized(authToken, token, action)) {
            Log.w(TAG, "Unauthorized request attempt for action=$action")
            writer.println("ERR_UNAUTHORIZED")
            writer.flush()
            return
        }

        if (action == "power_guard") {
            setTimeout(0)
            handlePowerGuardSession(reader, writer)
            return
        }

        val response = processSimpleAction(action)
        writer.println(response)
        writer.flush()
    }

    internal fun isAuthorized(authToken: String, token: String, action: String): Boolean {
        if (action == "ping") return true
        return authToken.isEmpty() || token == authToken
    }

    private fun processSimpleAction(action: String): String {
        return when (action) {
            "ping" -> "PONG"

            "auth_ping" -> "AUTH_OK"

            "version" -> "V$PROTOCOL_VERSION"

            "collapse" -> {
                val ok = executeCollapse()
                if (ok) "OK" else "ERR_EXEC"
            }

            "wake" -> {
                val ok = executeWakeScreen()
                if (ok) "OK" else "ERR_EXEC"
            }

            "power_restore" -> {
                activePowerGuardId.incrementAndGet()
                val ok = synchronized(powerGuardLock) {
                    destroyActivePowerGuardProcessLocked()
                    restoreAllSettingsLocked(forceFromBackup = true)
                }
                if (ok) "OK" else "ERR_EXEC"
            }

            "exit" -> {
                activePowerGuardId.incrementAndGet()
                synchronized(powerGuardLock) {
                    destroyActivePowerGuardProcessLocked()
                    restoreAllSettingsLocked(forceFromBackup = true)
                }
                isRunning = false
                "BYE"
            }

            else -> "ERR_UNKNOWN_CMD"
        }
    }

    private fun handlePowerGuardSession(reader: BufferedReader, writer: PrintWriter) {
        val mySessionId = activePowerGuardId.incrementAndGet()
        val sessionActive = AtomicBoolean(true)
        val clientDisconnected = CountDownLatch(1)
        val shortPressDetected = AtomicBoolean(false)
        var geteventProcess: Process? = null
        var shortPressOk = false
        var instantLockOk = false
        var lockTimeoutOk = false
        var geteventOk = false

        try {
            synchronized(powerGuardLock) {
                destroyActivePowerGuardProcessLocked()

                // Merge any leftover backup entries first so we never overwrite real originals
                loadBackupIntoSavedSettingsLocked()

                // Layer 2: Prevent immediate lockscreen engagement if the display sleeps (critical for OEM ROMs)
                instantLockOk = overrideSettingLocked(SETTING_INSTANT_LOCK, "0")
                lockTimeoutOk = overrideSettingLocked(SETTING_LOCK_AFTER_TIMEOUT, TEMP_LOCK_AFTER_TIMEOUT_MS)

                // Layer 3: Try starting getevent -l to catch physical KEY_POWER short press
                try {
                    geteventProcess = ProcessBuilder("getevent", "-l")
                        .redirectErrorStream(true)
                        .start()
                    activePowerGuardProcess = geteventProcess
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start getevent -l: ${e.message}")
                    geteventProcess = null
                }
            }

            // Brief liveness check so we never keep power_button_short_press=0 when getevent exits immediately
            val proc = geteventProcess
            if (proc != null) {
                try {
                    Thread.sleep(GETEVENT_STARTUP_CHECK_MS)
                } catch (_: InterruptedException) {
                }
                geteventOk = proc.isAlive
                if (!geteventOk) {
                    val earlyErr = try {
                        proc.inputStream.bufferedReader().readText().trim().take(240)
                    } catch (_: Throwable) {
                        ""
                    }
                    Log.w(TAG, "getevent exited immediately (ok=false): $earlyErr")
                    synchronized(powerGuardLock) {
                        if (activePowerGuardProcess === proc) {
                            activePowerGuardProcess = null
                        }
                    }
                    try { proc.destroy() } catch (_: Throwable) {}
                }
            }

            // Layer 1: ONLY suppress short-press sleep when getevent is alive to detect waking!
            if (geteventOk) {
                synchronized(powerGuardLock) {
                    if (activePowerGuardId.get() == mySessionId) {
                        shortPressOk = overrideSettingLocked(SETTING_SHORT_PRESS, "0")
                    }
                }
            } else {
                synchronized(powerGuardLock) {
                    if (activePowerGuardId.get() == mySessionId) {
                        restoreSingleSettingLocked(SETTING_SHORT_PRESS)
                    }
                }
            }

            val readyLine = buildString {
                append("READY")
                append(" short_press=").append(if (shortPressOk) "1" else "0")
                append(" instant_lock=").append(if (instantLockOk) "1" else "0")
                append(" lock_timeout=").append(if (lockTimeoutOk) "1" else "0")
                append(" getevent=").append(if (geteventOk) "1" else "0")
            }
            writer.println(readyLine)
            writer.flush()
            Log.i(TAG, "PowerGuard session=$mySessionId -> $readyLine")

            // Monitor client socket for explicit "stop" OR EOF/crash/disconnect
            thread(isDaemon = true, name = "PowerGuardClientMonitor-$mySessionId") {
                try {
                    while (sessionActive.get() && activePowerGuardId.get() == mySessionId) {
                        val clientMsg = reader.readLine()
                        if (clientMsg == null || clientMsg.trim().equals("stop", ignoreCase = true)) {
                            Log.d(TAG, "PowerGuard client disconnected or requested stop (session=$mySessionId)")
                            break
                        }
                    }
                } catch (_: Throwable) {
                    Log.d(TAG, "PowerGuard client socket closed (session=$mySessionId)")
                } finally {
                    sessionActive.set(false)
                    clientDisconnected.countDown()
                    if (geteventOk) {
                        try { proc?.destroy() } catch (_: Throwable) {}
                    }
                }
            }

            if (geteventOk && proc != null) {
                val eventReader = BufferedReader(InputStreamReader(proc.inputStream))
                var downTimeMs = 0L
                while (sessionActive.get() && activePowerGuardId.get() == mySessionId) {
                    val eventLine = eventReader.readLine() ?: break
                    val keyEvent = parsePowerKeyEvent(eventLine) ?: continue
                    val now = android.os.SystemClock.elapsedRealtime()
                    when (keyEvent) {
                        PowerKeyEvent.DOWN -> {
                            if (downTimeMs == 0L) {
                                downTimeMs = now
                            }
                        }
                        PowerKeyEvent.UP -> {
                            val shortPress = isShortPress(downTimeMs, now)
                            downTimeMs = 0L
                            if (shortPress) {
                                Log.i(TAG, "Detected short KEY_POWER press during FakeStandby (session=$mySessionId)")
                                shortPressDetected.set(true)
                                // Restore short_press immediately, while holding Layer-2 lock prevention
                                // briefly until the app finishes waking/dismissing keyguard & sends stop.
                                synchronized(powerGuardLock) {
                                    if (activePowerGuardProcess === proc) {
                                        activePowerGuardProcess = null
                                    }
                                    if (activePowerGuardId.get() == mySessionId) {
                                        restoreSingleSettingLocked(SETTING_SHORT_PRESS)
                                    }
                                }
                                try { proc.destroy() } catch (_: Throwable) {}
                                writer.println("POWER_SHORT_PRESS")
                                writer.flush()
                                break
                            }
                        }
                    }
                }

                // If getevent died unexpectedly while session is still active (e.g. device node reset / SELinux),
                // restore power_button_short_press immediately so the user can still trigger ACTION_SCREEN_OFF,
                // while keeping Layer-2 lock prevention active until FakeStandby exits.
                if (!shortPressDetected.get() && sessionActive.get() && activePowerGuardId.get() == mySessionId) {
                    Log.w(TAG, "getevent ended unexpectedly during session=$mySessionId; restoring short_press and keeping lock guard")
                    synchronized(powerGuardLock) {
                        if (activePowerGuardId.get() == mySessionId) {
                            restoreSingleSettingLocked(SETTING_SHORT_PRESS)
                        }
                    }
                    clientDisconnected.await()
                } else if (shortPressDetected.get()) {
                    // Hold Layer-2 lock prevention until client closes/sends stop (max 2.5s safety cap)
                    clientDisconnected.await(POST_PRESS_HOLD_MS, TimeUnit.MILLISECONDS)
                }
            } else {
                // getevent unavailable: keep Layer-2 lock prevention active until client disconnects / sends stop
                clientDisconnected.await()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "PowerGuard session ended with error: ${e.message}")
        } finally {
            sessionActive.set(false)
            clientDisconnected.countDown()
            try { geteventProcess?.destroy() } catch (_: Throwable) {}
            synchronized(powerGuardLock) {
                if (activePowerGuardProcess === geteventProcess) {
                    activePowerGuardProcess = null
                }
                if (activePowerGuardId.get() == mySessionId) {
                    restoreAllSettingsLocked(forceFromBackup = false)
                }
            }
        }
    }

    private fun destroyActivePowerGuardProcessLocked() {
        activePowerGuardProcess?.let { proc ->
            try {
                proc.destroy()
            } catch (_: Throwable) {
            }
            activePowerGuardProcess = null
        }
    }

    private fun overrideSettingLocked(ref: SettingRef, temporaryValue: String): Boolean {
        if (!savedSettings.containsKey(ref)) {
            val raw = runCommandOutput(arrayOf("settings", "get", ref.namespace, ref.key))
            val origValue = normalizePowerShortPressValue(raw)
            savedSettings[ref] = origValue
            writeBackupFileLocked()
        }
        val exitCode = runCommandExitCode(buildPutSettingCommand(ref, temporaryValue))
        Log.d(TAG, "settings put ${ref.namespace} ${ref.key} $temporaryValue -> exit=$exitCode")
        if (exitCode != 0) {
            savedSettings.remove(ref)
            writeBackupFileLocked()
            return false
        }
        return true
    }

    private fun restoreSingleSettingLocked(ref: SettingRef): Boolean {
        val orig = savedSettings[ref] ?: return true
        val exitCode = runCommandExitCode(buildRestoreSettingCommand(ref, orig))
        Log.i(TAG, "Restored ${ref.namespace}.${ref.key} ($orig) -> exit=$exitCode")
        if (exitCode == 0) {
            savedSettings.remove(ref)
            writeBackupFileLocked()
            return true
        }
        return false
    }

    private fun restoreAllSettingsLocked(forceFromBackup: Boolean): Boolean {
        if (forceFromBackup) {
            loadBackupIntoSavedSettingsLocked()
        }
        if (savedSettings.isEmpty()) {
            deleteBackupFiles()
            return true
        }
        var allOk = true
        val iterator = savedSettings.entries.iterator()
        while (iterator.hasNext()) {
            val (ref, orig) = iterator.next()
            val exitCode = runCommandExitCode(buildRestoreSettingCommand(ref, orig))
            Log.i(TAG, "Restored ${ref.namespace}.${ref.key} ($orig) -> exit=$exitCode")
            if (exitCode == 0) {
                iterator.remove()
            } else {
                allOk = false
            }
        }
        writeBackupFileLocked()
        return allOk
    }

    private fun loadBackupIntoSavedSettingsLocked() {
        try {
            val legacyFile = File(LEGACY_BACKUP_FILE_PATH)
            if (legacyFile.exists()) {
                val legacyVal = legacyFile.readText().trim()
                if (legacyVal.isNotEmpty() && !savedSettings.containsKey(SETTING_SHORT_PRESS)) {
                    savedSettings[SETTING_SHORT_PRESS] = legacyVal
                }
                legacyFile.delete()
            }
        } catch (_: Throwable) {
        }

        try {
            val file = File(BACKUP_FILE_PATH)
            if (file.exists()) {
                val parsed = deserializeBackup(file.readText())
                for ((ref, orig) in parsed) {
                    if (!savedSettings.containsKey(ref)) {
                        savedSettings[ref] = orig
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed reading backup file: ${e.message}")
        }
    }

    private fun writeBackupFileLocked() {
        if (savedSettings.isEmpty()) {
            deleteBackupFiles()
            return
        }
        try {
            File(BACKUP_FILE_PATH).writeText(serializeBackup(savedSettings))
        } catch (e: Throwable) {
            Log.w(TAG, "Failed writing backup file: ${e.message}")
        }
    }

    private fun deleteBackupFiles() {
        try { File(BACKUP_FILE_PATH).delete() } catch (_: Throwable) {}
        try { File(LEGACY_BACKUP_FILE_PATH).delete() } catch (_: Throwable) {}
    }

    private fun runCommandOutput(command: Array<String>): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            text.trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed running ${command.joinToString(" ")}", e)
            null
        } finally {
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun runCommandExitCode(command: Array<String>): Int {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*command).redirectErrorStream(true).start()
            // Drain stream so child process cannot block on full pipe buffer
            process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "Failed running ${command.joinToString(" ")}", e)
            -1
        } finally {
            try { process?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun executeCollapse(): Boolean {
        val exitCode = runCommandExitCode(arrayOf("cmd", "statusbar", "collapse"))
        Log.d(TAG, "cmd statusbar collapse returned: $exitCode")
        return exitCode == 0
    }

    private fun executeWakeScreen(): Boolean {
        val wakeExit = runCommandExitCode(arrayOf("input", "keyevent", "224"))
        Log.d(TAG, "input keyevent 224 returned: $wakeExit")
        if (wakeExit == 0) {
            val dismissExit = runCommandExitCode(arrayOf("wm", "dismiss-keyguard"))
            Log.d(TAG, "wm dismiss-keyguard returned: $dismissExit")
        }
        return wakeExit == 0
    }

    internal fun parsePowerKeyEvent(line: String): PowerKeyEvent? {
        val body = line.substringAfter(':', line).trim()
        if (body.isEmpty()) return null
        val tokens = body.split(Regex("\\s+"))
        if (tokens.size < 3) return null
        val type = tokens[0]
        val code = tokens[1]
        val value = tokens[2]
        return when {
            type == "EV_KEY" && code == "KEY_POWER" -> when (value) {
                "DOWN" -> PowerKeyEvent.DOWN
                "UP" -> PowerKeyEvent.UP
                else -> null
            }
            type == "0001" && code == "0074" -> when (value) {
                "00000001" -> PowerKeyEvent.DOWN
                "00000000" -> PowerKeyEvent.UP
                else -> null
            }
            else -> null
        }
    }

    internal fun isShortPress(
        downTimeMs: Long,
        upTimeMs: Long,
        maxShortPressMs: Long = MAX_SHORT_PRESS_MS
    ): Boolean {
        if (downTimeMs <= 0L) return false
        val duration = upTimeMs - downTimeMs
        return duration in 0L..maxShortPressMs
    }

    internal fun normalizePowerShortPressValue(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.isNotEmpty() && trimmed.all { it.isDigit() }) trimmed else VALUE_UNSET
    }

    internal fun buildPutSettingCommand(ref: SettingRef, value: String): Array<String> {
        return arrayOf("settings", "put", ref.namespace, ref.key, value)
    }

    internal fun buildRestoreSettingCommand(ref: SettingRef, savedValue: String): Array<String> {
        return if (savedValue == VALUE_UNSET || savedValue.isBlank() || savedValue == "null") {
            arrayOf("settings", "delete", ref.namespace, ref.key)
        } else {
            arrayOf("settings", "put", ref.namespace, ref.key, savedValue)
        }
    }

    internal fun buildRestorePowerCommand(savedValue: String): Array<String> {
        return buildRestoreSettingCommand(SETTING_SHORT_PRESS, savedValue)
    }

    internal fun serializeBackup(entries: Map<SettingRef, String>): String {
        return entries.entries.joinToString("\n") { (ref, value) ->
            "${ref.namespace}:${ref.key}=$value"
        }
    }

    internal fun deserializeBackup(content: String): Map<SettingRef, String> {
        val allowed = ALL_GUARD_SETTINGS.associateBy { "${it.namespace}:${it.key}" }
        val result = LinkedHashMap<SettingRef, String>()
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) continue
            val id = line.substring(0, eqIdx).trim()
            val value = line.substring(eqIdx + 1).trim()
            val ref = allowed[id] ?: continue
            if (value == VALUE_UNSET || (value.isNotEmpty() && value.all { it.isDigit() })) {
                result[ref] = value
            }
        }
        return result
    }
}
