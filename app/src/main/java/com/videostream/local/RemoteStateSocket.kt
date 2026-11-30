package com.videostream.local

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Keeps a persistent WebSocket connection to a host's `/remote/ws`, invoking [onState] (always on
 * [mainHandler]'s thread) for the current state the instant it connects and again on every later
 * push — the native counterpart of the `/remote/ws` pages' own reconnect-on-close JS, and what
 * replaces [WatchActivity]'s old `/remote/state` polling loop.
 *
 * Latency matters here: every play/pause/seek the host taps arrives through this socket, so it
 * must never be sitting disconnected when a command is pushed.
 * - [PING_INTERVAL_SECONDS] is well under the host server's socket read timeout. The host closes
 *   a WebSocket it hasn't *read* anything from for that long (it only ever writes to viewers),
 *   so with the old 15s ping the connection was torn down every ~5s and any command pushed
 *   during the ~1s reconnect gap only arrived once the full state was re-sent — the 1–2s lag.
 * - While listening, a Wi-Fi lock keeps the radio out of power-save. ExoPlayer's own
 *   WAKE_MODE_NETWORK lock is held only while *playing*, so a paused TV's radio could doze and
 *   sit on the next "play" command until its next wake-up.
 */
class RemoteStateSocket(
    context: Context,
    private val baseUrl: String,
    private val mainHandler: Handler,
    private val onState: (RemoteState) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
        .build()
    private var webSocket: WebSocket? = null
    private var stopped = false

    private val wifiLock: WifiManager.WifiLock? =
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.let { wifi ->
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifi.createWifiLock(mode, "VideoStream:remoteFollow").apply { setReferenceCounted(false) }
        }

    fun start() {
        stopped = false
        try {
            wifiLock?.acquire()
        } catch (e: SecurityException) {
            // Missing permission on some OEM builds — the socket still works, just without the lock.
        }
        connect()
    }

    /** Idempotent — safe to call even if [start] was never called or already stopped. */
    fun stop() {
        stopped = true
        webSocket?.close(1000, null)
        webSocket = null
        if (wifiLock?.isHeld == true) wifiLock.release()
    }

    private fun connect() {
        if (stopped) return
        val wsUrl = baseUrl.replaceFirst("http://", "ws://").replaceFirst("https://", "wss://") + "/remote/ws"
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val state = RemoteLibraryApi.parseRemoteState(text) ?: return
                mainHandler.post { onState(state) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        mainHandler.postDelayed({ connect() }, RECONNECT_DELAY_MS)
    }

    companion object {
        /** Must stay below the host's NanoHTTPD socket read timeout (5s) — see class docs. */
        private const val PING_INTERVAL_SECONDS = 2L
        private const val RECONNECT_DELAY_MS = 250L
    }
}
