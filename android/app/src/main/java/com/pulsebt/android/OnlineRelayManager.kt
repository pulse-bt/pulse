package com.pulsebt.android

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A string that is really there: not missing, not null, not empty. */
fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifEmpty { null }

fun JSONObject.texts(key: String): List<String> = optJSONArray(key)?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()

class RemoteUser(val json: JSONObject) {
    val username: String = json.optString("username")
    val name: String = json.str("display_name") ?: "@$username"
    val bio: String = json.str("bio") ?: ""
    val photo: String? = json.str("avatar_photo")
    val verified: Boolean = json.optBoolean("verified")
    val online: Boolean = json.optBoolean("is_online")
    val lastSeen: Long = json.optLong("last_seen")
    /** Only in my own profile */
    val hidesSeen: Boolean? = if (json.has("hide_seen")) json.optBoolean("hide_seen") else null
    val publicKey: String? = json.str("public_key")
    val color: String? = json.str("color")
    val proto: Int = json.optInt("proto", 1)
    val extraNames: List<String> = json.texts("extra_usernames")
    /** Next to the name */
    val badge: Badge? = Badge.of(json.str("badge"))
    val badges: List<Badge> = json.texts("badges").mapNotNull(Badge::of)
    /** Only an admin gets it from the server */
    val accountId: String? = json.str("account_id")

    val status: String
        get() {
            if (online) return "в сети"
            if (lastSeen <= 0) return "был(а) недавно"
            if (System.currentTimeMillis() - lastSeen < 60_000) return "был(а) только что"
            return "был(а) " + (if (When.isToday(lastSeen)) "сегодня" else When.short(lastSeen)) + " в " + When.time(lastSeen)
        }
}

/** Another device with the right password that asks to be let in */
class LinkRequest(val id: String, val name: String, val key: String)

enum class Link { IDLE, CONNECTING, READY, FAILED }

enum class SendResult { STORED, REJECTED, OFFLINE }

/**
 * Connection to the Pulse server. Everything here runs on the main thread.
 * A message stays on the server until [acknowledge] is called for it.
 */
class OnlineRelayManager(private val token: () -> String?) {
    companion object {
        const val HTTP = "https://pulsebt-chat.duckdns.org"
        private const val WS = "wss://pulsebt-chat.duckdns.org/ws"
        fun clean(name: String): String = name.trim(' ', '@').lowercase()
    }

    private val main = Handler(Looper.getMainLooper())

    var isConnected by mutableStateOf(false)
        private set
    var link by mutableStateOf(Link.IDLE)
        private set
    var searchResults by mutableStateOf<List<RemoteUser>>(emptyList())
        private set

    var onConnected: () -> Unit = {}
    var onMessage: (id: String, from: String, payload: String) -> Unit = { _, _, _ -> }
    var onDelivered: (String) -> Unit = {}
    /** The recipient did not appear for a week and the server gave up */
    var onUndelivered: (String) -> Unit = {}
    var onTyping: (String) -> Unit = {}
    var onSessionEnded: (banned: Boolean) -> Unit = {}
    var onLinkRequest: (LinkRequest) -> Unit = {}
    /** Another device let this one in, or it is still waiting for that */
    var onLinked: () -> Unit = {}
    var onCall: (from: String, call: String, payload: String) -> Unit = { _, _, _ -> }
    var onCallState: (call: String, reached: Boolean) -> Unit = { _, _ -> }

    private var wanted = false
    private var socket: WebSocket? = null
    private var delay = 2_000L
    private var search: Call? = null
    private val reopen = Runnable { if (wanted) open() }

    fun connect() {
        wanted = true
        delay = 2_000L
        if (link != Link.READY) link = Link.CONNECTING
        open()
    }

    fun reconnectIfNeeded() {
        if (wanted && !isConnected) connect()
    }

    fun disconnect() {
        wanted = false
        close()
        link = Link.IDLE
        searchResults = emptyList()
    }

    private fun close() {
        main.removeCallbacks(reopen)
        val old = socket
        socket = null // events of the old socket are ignored from here on
        old?.cancel()
        isConnected = false
    }

    private fun open() {
        close()
        val jwt = token() ?: return
        socket = Net.client.newBuilder().pingInterval(20, TimeUnit.SECONDS).build().newWebSocket(Request.Builder().url(WS).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "auth").put("token", jwt).put("ack", 1).put("fail", 1).put("proto", 3).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try { JSONObject(text) } catch (_: Exception) { return }
                main.post { if (webSocket === socket) handle(json) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
        })
    }

    /** Only the current socket may trigger a reconnect, and only one is ever scheduled. */
    private fun lost(which: WebSocket) {
        main.post {
            if (which !== socket) return@post
            close()
            link = Link.FAILED
            if (wanted) {
                main.postDelayed(reopen, delay)
                delay = minOf(delay * 2, 30_000L)
            }
        }
    }

    private fun handle(json: JSONObject) {
        when (json.optString("type")) {
            "auth_ok" -> {
                isConnected = true
                link = Link.READY
                delay = 2_000L
                if (json.has("linked") && !json.optBoolean("linked")) onLinked() else onConnected()
            }
            "auth_error" -> {
                wanted = false
                close()
                onSessionEnded(json.optBoolean("banned"))
            }
            "msg" -> {
                val id = json.str("id") ?: return
                val from = json.str("from") ?: return
                onMessage(id, from, json.str("payload") ?: return)
            }
            "ack" -> {
                val id = json.str("id") ?: return
                if (json.optBoolean("delivered")) onDelivered(id) else if (json.optBoolean("failed")) onUndelivered(id)
            }
            "link" -> onLinkRequest(LinkRequest(json.str("id") ?: return, json.optString("name"), json.str("key") ?: return))
            "linked" -> onLinked()
            "call" -> onCall(json.str("from") ?: return, json.str("call") ?: return, json.str("payload") ?: return)
            "call_state" -> onCallState(json.str("call") ?: return, json.optBoolean("reached"))
            "typing" -> json.str("from")?.let(onTyping)
        }
    }

    fun acknowledge(id: String) {
        // If this gets lost the server simply sends the message again
        if (isConnected) socket?.send(JSONObject().put("type", "ack").put("ids", JSONArray().put(id)).toString())
    }

    fun sendCall(to: String, call: String, payload: String) {
        if (isConnected) socket?.send(JSONObject().put("type", "call").put("to", to).put("call", call).put("payload", payload).toString())
    }

    fun sendTyping(to: String) {
        if (isConnected) socket?.send(JSONObject().put("type", "typing").put("to", to).toString())
    }

    fun sendMessage(id: String, to: String, payload: String, notify: Boolean, done: (SendResult) -> Unit) {
        val jwt = token() ?: return done(SendResult.OFFLINE)
        val body = JSONObject().put("id", id).put("to", to).put("payload", payload).put("notify", if (notify) 1 else 0).toString()
        val req = Request.Builder().url("$HTTP/api/messages/send").header("Authorization", "Bearer $jwt")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        call(req) { code, _ ->
            done(
                when (code) {
                    200 -> SendResult.STORED
                    400, 401, 404, 413 -> SendResult.REJECTED
                    else -> SendResult.OFFLINE
                }
            )
        }
    }

    fun searchUsers(query: String) {
        search?.cancel()
        val q = clean(query)
        if (q.isEmpty()) {
            searchResults = emptyList()
            return
        }
        val req = Request.Builder().url("$HTTP/api/users/search?q=" + URLEncoder.encode(q, "UTF-8")).signed().build()
        search = call(req) { code, text ->
            if (code == 200) searchResults = try {
                JSONArray(text).let { a -> List(a.length()) { RemoteUser(a.getJSONObject(it)) } }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    /** `reached` is false when the server could not be asked at all. */
    fun fetchUser(name: String, done: (user: RemoteUser?, reached: Boolean) -> Unit) {
        val req = Request.Builder().url("$HTTP/api/user/" + URLEncoder.encode(clean(name), "UTF-8")).signed().build()
        call(req) { code, text ->
            val user = if (code == 200) try { RemoteUser(JSONObject(text)) } catch (_: Exception) { null } else null
            done(user, code == 200 || code == 404)
        }
    }

    /** An admin sees more in a profile */
    private fun Request.Builder.signed() = apply { token()?.let { header("Authorization", "Bearer $it") } }

    private fun call(req: Request, done: (code: Int, text: String) -> Unit): Call {
        val call = Net.client.newCall(req)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!call.isCanceled()) main.post { done(0, "") }
            }

            override fun onResponse(call: Call, response: Response) {
                val text = try { response.use { it.body?.string() ?: "" } } catch (_: IOException) { null }
                if (!call.isCanceled()) main.post { if (text == null) done(0, "") else done(response.code, text) }
            }
        })
        return call
    }
}
