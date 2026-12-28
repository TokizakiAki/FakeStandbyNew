package com.example.server

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * IPC Client for communicating with the shell UID [FakeStandbyServer] daemon.
 *
 * Provides fast, offline communication that does NOT rely on Wi-Fi or active adbd connections.
 * Automatically tries:
 * 1. Unix Domain Socket (LocalSocket)
 * 2. Localhost TCP Socket (127.0.0.1:53921)
 */
object AdbServerClient {

    private const val TAG = "AdbServerClient"
    private const val PREFS_NAME = "fake_standby_server_prefs"
    private const val KEY_TOKEN = "server_auth_token"
    private const val TIMEOUT_MS = 600
    private const val GUARD_HANDSHAKE_TIMEOUT_MS = 1800

    /**
     * Handle for an active session-scoped power button interception in [FakeStandbyServer].
     * Calling [stop] (safe from any thread) immediately tears down interception and restores
     * the system power button setting. If the app process dies, the socket closes and the
     * daemon restores the power button automatically.
     */
    class PowerGuardSession internal constructor(
        private val writer: PrintWriter,
        private val closeable: Closeable,
        val readyStatus: String = "READY"
    ) {
        private val stopped = AtomicBoolean(false)

        fun isStopped(): Boolean = stopped.get()

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            thread(isDaemon = true, name = "PowerGuardStop") {
                try {
                    writer.println("stop")
                    writer.flush()
                } catch (_: Throwable) {
                }
                try {
                    closeable.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun getOrCreateAuthToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var token = prefs.getString(KEY_TOKEN, null)
        if (token.isNullOrEmpty()) {
            token = UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString(KEY_TOKEN, token).apply()
        }
        return token
    }

    sealed class DaemonStatus {
        data object NotRunning : DaemonStatus()
        data object Unauthorized : DaemonStatus()
        data class Running(val version: Int) : DaemonStatus()
    }

    /**
     * Checks daemon liveness, auth-token match, and protocol version.
     * Detects orphaned daemons left behind after reinstalling with a different signing key / wiped data.
     */
    suspend fun getDaemonStatus(context: Context): DaemonStatus = withContext(Dispatchers.IO) {
        val token = getOrCreateAuthToken(context)
        when (sendCommand(token, "auth_ping")) {
            "AUTH_OK" -> {
                val versionResp = sendCommand(token, "version")
                val version = if (versionResp != null && versionResp.startsWith("V")) {
                    versionResp.removePrefix("V").toIntOrNull() ?: 0
                } else {
                    0
                }
                DaemonStatus.Running(version)
            }
            "ERR_UNAUTHORIZED" -> DaemonStatus.Unauthorized
            "ERR_UNKNOWN_CMD" -> {
                // Legacy v1/v2 daemon with matching auth token (predates auth_ping)
                val versionResp = sendCommand(token, "version")
                val version = if (versionResp != null && versionResp.startsWith("V")) {
                    versionResp.removePrefix("V").toIntOrNull() ?: 0
                } else {
                    0
                }
                DaemonStatus.Running(version)
            }
            null -> DaemonStatus.NotRunning
            else -> DaemonStatus.NotRunning
        }
    }

    /**
     * Checks if an authorized shell daemon matching this app install's token is running.
     */
    suspend fun isDaemonRunning(context: Context): Boolean =
        getDaemonStatus(context) is DaemonStatus.Running

    /**
     * Queries the protocol version of the authorized running shell daemon.
     * Returns 0 if unreachable, unauthorized, or predates the `version` command (v1).
     */
    suspend fun getDaemonVersion(context: Context): Int =
        (getDaemonStatus(context) as? DaemonStatus.Running)?.version ?: 0

    /**
     * Requests the running shell daemon to restore any overridden settings and exit cleanly.
     */
    suspend fun stopDaemon(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = getOrCreateAuthToken(context)
        sendCommand(token, "exit") == "BYE"
    }

    /**
     * Requests the shell daemon to collapse the status bar / control center.
     * Returns true if successfully collapsed with UID 2000 shell privileges.
     */
    suspend fun collapseStatusBar(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = getOrCreateAuthToken(context)
        val response = sendCommand(token, "collapse")
        val success = response == "OK"
        if (success) {
            Log.i(TAG, "Successfully collapsed status bar via shell daemon!")
        } else {
            Log.w(TAG, "Shell daemon response: $response")
        }
        success
    }

    /**
     * Requests the shell daemon to wake the screen via KEYCODE_WAKEUP (224) + best-effort dismiss-keyguard.
     */
    suspend fun wakeScreen(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = getOrCreateAuthToken(context)
        val response = sendCommand(token, "wake")
        val success = response == "OK"
        if (success) {
            Log.i(TAG, "Woke screen via shell daemon (KEYCODE_WAKEUP)")
        } else {
            Log.w(TAG, "Shell daemon wake response: $response")
        }
        success
    }

    /**
     * Best-effort safety call to restore power_button_short_press if a prior session exited uncleanly.
     */
    suspend fun restorePowerButton(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = getOrCreateAuthToken(context)
        sendCommand(token, "power_restore") == "OK"
    }

    /**
     * Opens a dedicated IPC session to intercept physical power button short-press ONLY while
     * this session remains open (i.e. while FakeStandby overlay is active).
     * Must be called from a background thread (e.g. Dispatchers.IO).
     */
    fun startPowerGuard(
        context: Context,
        isCancelled: () -> Boolean,
        onShortPress: () -> Unit,
        onEnded: () -> Unit = {}
    ): PowerGuardSession? {
        val token = getOrCreateAuthToken(context)
        val command = "$token power_guard"

        // 1. Try Unix Domain Socket (LocalSocket)
        openUnixPowerGuard(command, isCancelled, onShortPress, onEnded)?.let { return it }

        // 2. Try Localhost TCP Socket (127.0.0.1:DEFAULT_PORT)
        openTcpPowerGuard(command, isCancelled, onShortPress, onEnded)?.let { return it }

        return null
    }

    private fun openUnixPowerGuard(
        command: String,
        isCancelled: () -> Boolean,
        onShortPress: () -> Unit,
        onEnded: () -> Unit
    ): PowerGuardSession? {
        val socket = LocalSocket()
        return try {
            socket.soTimeout = GUARD_HANDSHAKE_TIMEOUT_MS
            socket.connect(LocalSocketAddress(FakeStandbyServer.SOCKET_NAME))
            val writer = PrintWriter(socket.outputStream, true)
            val reader = BufferedReader(InputStreamReader(socket.inputStream))

            writer.println(command)
            writer.flush()
            val ack = reader.readLine()?.trim()
            if (ack == null || !ack.startsWith("READY")) {
                Log.w(TAG, "Unix power_guard rejected/failed: $ack")
                try { socket.close() } catch (_: Throwable) {}
                return null
            }

            if (isCancelled()) {
                try {
                    writer.println("stop")
                    writer.flush()
                } catch (_: Throwable) {}
                try { socket.close() } catch (_: Throwable) {}
                return null
            }

            socket.soTimeout = 0
            val session = PowerGuardSession(writer, socket, readyStatus = ack)
            listenForPowerGuardEvents(reader, socket, session, onShortPress, onEnded)
            Log.i(TAG, "PowerGuard active over Unix socket: $ack")
            session
        } catch (e: Throwable) {
            Log.d(TAG, "Unix power_guard unavailable: ${e.message}")
            try { socket.close() } catch (_: Throwable) {}
            null
        }
    }

    private fun openTcpPowerGuard(
        command: String,
        isCancelled: () -> Boolean,
        onShortPress: () -> Unit,
        onEnded: () -> Unit
    ): PowerGuardSession? {
        val socket = Socket()
        return try {
            socket.soTimeout = GUARD_HANDSHAKE_TIMEOUT_MS
            socket.connect(
                InetSocketAddress("127.0.0.1", FakeStandbyServer.DEFAULT_PORT),
                TIMEOUT_MS
            )
            val writer = PrintWriter(socket.getOutputStream(), true)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

            writer.println(command)
            writer.flush()
            val ack = reader.readLine()?.trim()
            if (ack == null || !ack.startsWith("READY")) {
                Log.w(TAG, "TCP power_guard rejected/failed: $ack")
                try { socket.close() } catch (_: Throwable) {}
                return null
            }

            if (isCancelled()) {
                try {
                    writer.println("stop")
                    writer.flush()
                } catch (_: Throwable) {}
                try { socket.close() } catch (_: Throwable) {}
                return null
            }

            socket.soTimeout = 0
            val session = PowerGuardSession(writer, socket, readyStatus = ack)
            listenForPowerGuardEvents(reader, socket, session, onShortPress, onEnded)
            Log.i(TAG, "PowerGuard active over TCP loopback: $ack")
            session
        } catch (e: Throwable) {
            Log.d(TAG, "TCP power_guard unavailable: ${e.message}")
            try { socket.close() } catch (_: Throwable) {}
            null
        }
    }

    private fun listenForPowerGuardEvents(
        reader: BufferedReader,
        closeable: Closeable,
        session: PowerGuardSession,
        onShortPress: () -> Unit,
        onEnded: () -> Unit
    ) {
        thread(isDaemon = true, name = "PowerGuardEventListener") {
            try {
                while (!session.isStopped()) {
                    val line = reader.readLine() ?: break
                    if (line.trim() == "POWER_SHORT_PRESS") {
                        if (!session.isStopped()) {
                            onShortPress()
                        }
                        break
                    }
                }
            } catch (e: Throwable) {
                if (!session.isStopped()) {
                    Log.d(TAG, "PowerGuard listener ended: ${e.message}")
                }
            } finally {
                try { closeable.close() } catch (_: Throwable) {}
                onEnded()
            }
        }
    }

    private fun sendCommand(token: String, action: String): String? {
        val command = "$token $action"

        // 1. Try Unix Domain Socket (LocalSocket)
        try {
            LocalSocket().use { socket ->
                socket.soTimeout = TIMEOUT_MS
                val address = LocalSocketAddress(FakeStandbyServer.SOCKET_NAME)
                socket.connect(address)

                val writer = PrintWriter(socket.outputStream, true)
                val reader = BufferedReader(InputStreamReader(socket.inputStream))

                writer.println(command)
                writer.flush()
                val line = reader.readLine()
                if (!line.isNullOrEmpty()) {
                    return line.trim()
                }
            }
        } catch (e: Throwable) {
            // Unix socket may fail due to SELinux untrusted_app rules; fallback to TCP loopback
            Log.d(TAG, "Unix socket connection skipped/failed: ${e.message}")
        }

        // 2. Try Localhost TCP Socket (127.0.0.1:DEFAULT_PORT)
        try {
            Socket().use { socket ->
                socket.soTimeout = TIMEOUT_MS
                socket.connect(InetSocketAddress("127.0.0.1", FakeStandbyServer.DEFAULT_PORT), TIMEOUT_MS)

                val writer = PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                writer.println(command)
                writer.flush()
                val line = reader.readLine()
                if (!line.isNullOrEmpty()) {
                    return line.trim()
                }
            }
        } catch (e: Throwable) {
            Log.d(TAG, "TCP socket connection failed: ${e.message}")
        }

        return null
    }
}
