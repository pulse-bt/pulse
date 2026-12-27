package com.pulsebt.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class SignedIn(val username: String, val name: String, val bio: String, val avatar: String)

class AuthManager(context: Context, private val secure: SecureStore) {
    private val prefs = context.getSharedPreferences("pulse_auth", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    init {
        // Older versions kept the session and even the password as plain text
        prefs.getString("jwt", null)?.takeIf { it.isNotEmpty() }?.let { secure.put("jwt", it.toByteArray()) }
        prefs.edit().remove("jwt").remove("secret").commit()
    }

    @Volatile
    var token: String? = secure.get("jwt")?.let { String(it) }
        private set

    val isAuthenticated = mutableStateOf(!token.isNullOrEmpty())
    val isOfflineGuest = mutableStateOf(false)
    val statusMessage = mutableStateOf("")
    val isLoading = mutableStateOf(false)

    private fun saveToken(value: String) {
        token = value
        secure.put("jwt", value.toByteArray())
    }

    fun continueOffline() {
        isOfflineGuest.value = true
    }

    fun logout(reason: String = "") {
        token = null
        secure.remove("jwt")
        prefs.edit().clear().apply()
        isAuthenticated.value = false
        isOfflineGuest.value = false
        statusMessage.value = reason
    }

    fun sendVerificationCode(email: String, onSent: () -> Unit) {
        run("POST", "/api/send-code", JSONObject().put("email", email)) { onSent() }
    }

    fun register(email: String, password: String, code: String, username: String, name: String, publicKey: String, onSuccess: (SignedIn) -> Unit) {
        val body = JSONObject().put("email", email).put("password", password).put("code", code)
            .put("username", username).put("display_name", name.ifBlank { username }).put("public_key", publicKey)
        run("POST", "/api/register", body) { signedIn(it, publicKey, onSuccess) }
    }

    fun login(email: String, password: String, publicKey: String, onSuccess: (SignedIn) -> Unit) {
        val body = JSONObject().put("email", email).put("password", password).put("public_key", publicKey)
        run("POST", "/api/login", body) { signedIn(it, publicKey, onSuccess) }
    }

    private fun signedIn(res: JSONObject, publicKey: String, onSuccess: (SignedIn) -> Unit) {
        val jwt = res.str("token")
        val user = res.optJSONObject("user")
        if (jwt == null || user == null) {
            statusMessage.value = "Сервер ответил непонятно, попробуй ещё раз"
            return
        }
        saveToken(jwt)
        prefs.edit().putString("published_key", publicKey).apply()
        val username = user.str("username") ?: ""
        onSuccess(SignedIn(username, user.str("display_name") ?: username, user.str("bio") ?: "", user.str("avatar") ?: "🤖"))
        isAuthenticated.value = true
    }

    /** Older versions made a new key on every launch, so the server may still hold a dead one. */
    fun publishKey(publicKey: String) {
        val jwt = token ?: return
        if (prefs.getString("published_key", null) == publicKey) return
        Thread {
            val res = request("PUT", "/api/profile", JSONObject().put("public_key", publicKey), jwt)
            if (res?.optBoolean("ok") == true) prefs.edit().putString("published_key", publicKey).apply()
        }.start()
    }

    fun syncProfile(username: String, name: String, bio: String, avatar: String, photo: String?, color: String, done: (String?) -> Unit) {
        val jwt = token ?: return done("Войди в аккаунт")
        val body = JSONObject().put("username", username).put("display_name", name).put("bio", bio)
            .put("avatar", avatar).put("color", color)
        if (photo != null) body.put("avatar_photo", photo)
        Thread {
            val res = request("PUT", "/api/profile", body, jwt)
            main.post {
                val error = if (res == null) "Нет связи с сервером" else res.str("error")
                if (error == null) res?.str("token")?.let { saveToken(it) }
                done(error)
            }
        }.start()
    }

    private fun run(method: String, path: String, body: JSONObject, onOk: (JSONObject) -> Unit) {
        isLoading.value = true
        statusMessage.value = ""
        Thread {
            val res = request(method, path, body, null)
            main.post {
                isLoading.value = false
                val error = if (res == null) "Нет связи с сервером" else res.str("error")
                if (error != null) statusMessage.value = error else if (res != null) onOk(res)
            }
        }.start()
    }

    private fun request(method: String, path: String, body: JSONObject, jwt: String?): JSONObject? = try {
        val conn = URL(OnlineRelayManager.HTTP + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.doOutput = true
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Content-Type", "application/json")
        if (jwt != null) conn.setRequestProperty("Authorization", "Bearer $jwt")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        JSONObject(stream?.bufferedReader()?.use { it.readText() } ?: "{}")
    } catch (_: Exception) {
        null
    }
}
