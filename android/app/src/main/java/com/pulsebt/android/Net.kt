package com.pulsebt.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InputStream
import java.io.OutputStream
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

data class ProxyServer(
    val id: String = UUID.randomUUID().toString(), val kind: String = "socks5", val host: String = "", val port: Int = 1080,
    val user: String = "", val password: String = ""
) {
    val title get() = kind.uppercase()
    val isValid get() = port in 1..65535 && Regex("[A-Za-z0-9.:-]{1,253}").matches(host)
    fun json(): JSONObject = JSONObject().put("id", id).put("kind", kind).put("host", host).put("port", port).put("user", user).put("password", password)

    companion object {
        val kinds = listOf("socks5", "http", "https")
        fun from(o: JSONObject) = ProxyServer(o.optString("id"), o.optString("kind", "socks5"), o.optString("host"), o.optInt("port"), o.optString("user"), o.optString("password"))
    }
}

data class ProxySettings(val on: Boolean = false, val chosen: String = "", val list: List<ProxyServer> = emptyList()) {
    val active: ProxyServer? get() = if (on) list.firstOrNull { it.id == chosen && it.isValid } else null
}

/**
 * Every request of the app goes through [client], so an enabled proxy covers all of it.
 * When the proxy does not answer, requests fail: the app never falls back to a direct connection.
 */
object Net {
    private lateinit var secure: SecureStore
    var settings by mutableStateOf(ProxySettings())
        private set
    /** The connection has to be opened again with the new settings */
    var onChange: () -> Unit = {}
    @Volatile
    lateinit var client: OkHttpClient
        private set

    fun start(store: SecureStore) {
        secure = store
        // The passwords of the proxies are in there, so it is stored encrypted
        settings = try {
            val o = JSONObject(String(secure.get("proxy")!!))
            ProxySettings(o.optBoolean("on"), o.optString("chosen"), o.getJSONArray("list").let { a -> List(a.length()) { ProxyServer.from(a.getJSONObject(it)) } })
        } catch (_: Exception) {
            ProxySettings()
        }
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                if (!requestingProtocol.startsWith("SOCKS", true)) return null
                val proxy = listOfNotNull(testing, settings.active).firstOrNull { it.kind == "socks5" && it.port == requestingPort && it.user.isNotEmpty() } ?: return null
                return PasswordAuthentication(proxy.user, proxy.password.toCharArray())
            }
        })
        client = make(settings.active)
    }

    fun update(change: (ProxySettings) -> ProxySettings) {
        val before = settings
        var next = change(before)
        if (next.list.none { it.id == next.chosen }) next = next.copy(chosen = next.list.firstOrNull()?.id ?: "")
        if (next.list.isEmpty()) next = next.copy(on = false)
        if (next == before) return
        settings = next
        secure.put("proxy", JSONObject().put("on", next.on).put("chosen", next.chosen).put("list", JSONArray(next.list.map { it.json() })).toString().toByteArray())
        if (before.active == next.active) return
        val old = client
        client = make(next.active)
        thread { old.dispatcher.cancelAll(); old.connectionPool.evictAll() }
        onChange()
    }

    private fun make(proxy: ProxyServer?): OkHttpClient {
        val builder = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        if (proxy == null) return builder.build()
        // Unresolved: the name is looked up when connecting, not here on the main thread
        val address = if (proxy.kind == "https") InetSocketAddress(InetAddress.getLoopbackAddress(), TlsBridge.open(proxy))
        else InetSocketAddress.createUnresolved(proxy.host, proxy.port)
        builder.proxy(Proxy(if (proxy.kind == "socks5") Proxy.Type.SOCKS else Proxy.Type.HTTP, address))
        if (proxy.kind != "socks5" && proxy.user.isNotEmpty()) builder.proxyAuthenticator { _, response ->
            if (response.request.header("Proxy-Authorization") != null) null
            else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxy.user, proxy.password)).build()
        }
        return builder.build()
    }

    @Volatile
    private var testing: ProxyServer? = null

    /** Milliseconds to our server through this proxy, null when it does not work. Blocks. */
    fun check(proxy: ProxyServer): Long? {
        if (!proxy.isValid) return null
        testing = proxy
        val probe = make(proxy).newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
        val start = System.nanoTime()
        return try {
            probe.newCall(Request.Builder().url(OnlineRelayManager.HTTP + "/health").build()).execute().use { if (it.code == 200) (System.nanoTime() - start) / 1_000_000 else null }
        } catch (_: Exception) {
            null
        } finally {
            testing = null
            probe.connectionPool.evictAll()
        }
    }
}

/** OkHttp cannot speak TLS to a proxy itself, so an HTTPS proxy gets a small tunnel that ends on this phone. */
private object TlsBridge {
    private val open = mutableMapOf<Pair<String, Int>, ServerSocket>()

    @Synchronized
    fun open(proxy: ProxyServer): Int = open.getOrPut(proxy.host to proxy.port) {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).also { server ->
            thread(isDaemon = true) { while (true) { val near = try { server.accept() } catch (_: Exception) { break }; thread(isDaemon = true) { serve(near, proxy) } } }
        }
    }.localPort

    private fun serve(near: Socket, proxy: ProxyServer) {
        var far: SSLSocket? = null
        try {
            val plain = Socket().apply { connect(InetSocketAddress(proxy.host, proxy.port), 15_000) }
            far = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, proxy.host, proxy.port, true) as SSLSocket
            far.sslParameters = far.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            far.startHandshake()
            val back = far.inputStream
            thread(isDaemon = true) { pipe(back, near.getOutputStream()); close(near, far) }
            pipe(near.getInputStream(), far.outputStream)
        } catch (_: Exception) {
        } finally {
            close(near, far)
        }
    }

    private fun pipe(from: InputStream, to: OutputStream) = try {
        val piece = ByteArray(16_384)
        while (true) {
            val got = from.read(piece)
            if (got < 0) break
            to.write(piece, 0, got)
            to.flush()
        }
    } catch (_: Exception) {
    }

    private fun close(vararg sockets: Socket?) = sockets.forEach { try { it?.close() } catch (_: Exception) {} }
}

/** [code] is 0 without a connection */
class Answer(val code: Int, val json: Any?) {
    val dict: JSONObject get() = json as? JSONObject ?: JSONObject()
    val list: List<JSONObject>? get() = (json as? JSONArray)?.let { a -> List(a.length()) { a.getJSONObject(it) } }
    val ok get() = code == 200
    val error: String? get() = if (ok) null else dict.str("error") ?: if (code == 0) "Нет связи с сервером" else "Не получилось, попробуй ещё раз"
    val banned get() = dict.optBoolean("banned")
}

object Api {
    private val main = Handler(Looper.getMainLooper())
    var token: () -> String? = { null }

    /** [done] runs on the main thread */
    fun call(method: String, path: String, body: JSONObject? = null, jwt: String? = token(), done: (Answer) -> Unit) {
        thread {
            val answer = try {
                val sent = body?.toString()?.toRequestBody("application/json".toMediaType()) ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null
                val req = Request.Builder().url(OnlineRelayManager.HTTP + path).method(method, sent)
                if (jwt != null) req.header("Authorization", "Bearer $jwt")
                Net.client.newCall(req.build()).execute().use { res ->
                    val text = res.body?.string() ?: ""
                    Answer(res.code, try { JSONTokener(text).nextValue() } catch (_: Exception) { null })
                }
            } catch (_: Exception) {
                Answer(0, null)
            }
            main.post { done(answer) }
        }
    }
}
