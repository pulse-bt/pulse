package com.pulsebt.android

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class SignedIn(val username: String, val name: String, val bio: String, val avatar: String)

/** The account on this phone. Everything here runs on the main thread. */
class AuthManager(context: Context, private val slot: String, private val secure: SecureStore, val crypto: CryptoHelper) {
    private val prefs = context.getSharedPreferences("pulse_auth" + Accounts.suffix(slot), Context.MODE_PRIVATE)

    init {
        // Older versions kept the session and even the password as plain text
        prefs.getString("jwt", null)?.takeIf { it.isNotEmpty() }?.let { secure.put("jwt", it.toByteArray()) }
        prefs.edit().remove("jwt").remove("secret").commit()
    }

    @Volatile
    var token: String? = secure.get("jwt")?.let { String(it) }
        private set
    private var email = secure.get("email")?.let { String(it) } ?: ""

    val isAuthenticated = mutableStateOf(!token.isNullOrEmpty())
    val statusMessage = mutableStateOf("")
    val isLoading = mutableStateOf(false)
    /** Shows the ban window instead of the sign-in form */
    val isBanned = mutableStateOf(false)
    /** Signed in, but another device of this account has not let us in yet */
    val waitsForLink = mutableStateOf(prefs.getBoolean("waits_link", false))
    val isAdmin = mutableStateOf(false)

    private val device get() = JSONObject().put("name", "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}").put("platform", "android")

    private fun saveToken(value: String) {
        token = value
        secure.put("jwt", value.toByteArray())
    }

    private fun setWaiting(on: Boolean) {
        waitsForLink.value = on
        prefs.edit().putBoolean("waits_link", on).apply()
    }

    /** Erases the session on this phone. The key stays, so the next sign-in here needs no other device. */
    fun logout(reason: String = "") {
        token = null
        listOf("jwt", "email", "backup_secret").forEach(secure::remove)
        email = ""
        prefs.edit().clear().apply()
        waitsForLink.value = false
        isAdmin.value = false
        isAuthenticated.value = false
        statusMessage.value = reason
    }

    /** Also tells the server, so that this phone leaves the list of devices */
    fun signOut() {
        val old = token
        val sid = old?.let(::session)
        if (sid != null) Api.call("DELETE", "/api/sessions/$sid", jwt = old) {}
        logout()
    }

    private fun session(jwt: String): String? = try {
        JSONObject(String(Base64.decode(jwt.split('.')[1], Base64.URL_SAFE))).str("sid")
    } catch (_: Exception) {
        null
    }

    /** Always as this account, whichever is on the screen */
    fun api(method: String, path: String, body: JSONObject? = null, done: (Answer) -> Unit) = Api.call(method, path, body, token, done)

    private fun ask(method: String, path: String, body: JSONObject, jwt: String? = null, done: (Answer) -> Unit) {
        isLoading.value = true
        statusMessage.value = ""
        Api.call(method, path, body, jwt) { answer ->
            isLoading.value = false
            if (answer.banned) isBanned.value = true else statusMessage.value = answer.error ?: ""
            done(answer)
        }
    }

    // Sign-in

    fun sendVerificationCode(email: String, reset: Boolean = false, onSent: () -> Unit) =
        ask("POST", if (reset) "/api/reset-code" else "/api/send-code", JSONObject().put("email", email)) { if (it.ok) onSent() }

    fun resetPassword(email: String, code: String, password: String, done: () -> Unit) =
        ask("POST", "/api/reset", JSONObject().put("email", email).put("code", code).put("password", password)) { if (it.ok) done() }

    fun register(email: String, password: String, code: String, username: String, name: String, onSuccess: (SignedIn) -> Unit) {
        crypto.use(email)
        val body = JSONObject().put("email", email).put("password", password).put("code", code)
            .put("username", username).put("display_name", name.ifBlank { username }).put("public_key", crypto.publicKeyBase64).put("device", device)
        ask("POST", "/api/register", body) { finish(it, email, password, onSuccess) }
    }

    fun login(email: String, password: String, onSuccess: (SignedIn) -> Unit) {
        crypto.use(email)
        val body = JSONObject().put("email", email).put("password", password).put("public_key", crypto.publicKeyBase64).put("device", device)
        ask("POST", "/api/login", body) { finish(it, email, password, onSuccess) }
    }

    private fun finish(answer: Answer, email: String, password: String, onSuccess: (SignedIn) -> Unit) {
        if (!answer.ok) return
        val jwt = answer.dict.str("token")
        val user = answer.dict.optJSONObject("user")
        if (jwt == null || user == null) {
            statusMessage.value = "Сервер ответил непонятно, попробуй ещё раз"
            return
        }
        saveToken(jwt)
        this.email = email
        secure.put("email", email.toByteArray())
        secure.put("backup_secret", password.toByteArray())
        crypto.remember(email)
        Accounts.remember(slot, email)
        setWaiting(answer.dict.has("linked") && !answer.dict.optBoolean("linked"))
        val username = user.str("username") ?: ""
        onSuccess(SignedIn(username, user.str("display_name") ?: username, user.str("bio") ?: "", user.str("avatar") ?: "🤖"))
        isAuthenticated.value = true
    }

    // Devices

    /** Runs on every connection. Turns the sign-in of an older version into a device and learns our rights. */
    fun refreshSession(done: (upgraded: Boolean) -> Unit = {}) {
        val old = token ?: return
        if (session(old) == null) {
            api("POST", "/api/session", JSONObject().put("device", device)) { answer ->
                val fresh = answer.dict.str("token")
                if (!answer.ok || fresh == null || token != old) return@api
                saveToken(fresh)
                crypto.remember(email)
                learn { done(true) }
            }
        } else learn { done(false) }
    }

    private fun learn(done: () -> Unit) = api("GET", "/api/session") { answer ->
        if (!answer.ok) return@api
        isAdmin.value = answer.dict.optString("role") in listOf("owner", "admin")
        if (!answer.dict.optBoolean("linked", true)) setWaiting(true)
        else if (waitsForLink.value) {
            // The other device sealed the account key for this one
            if (crypto.adopt(answer.dict.optString("box"), answer.dict.optString("key"))) {
                crypto.remember(email)
                setWaiting(false)
            } else statusMessage.value = "Не удалось принять ключ. Подтверди вход ещё раз"
        }
        done()
    }

    /** Without the other device: a new key, everybody else is signed out */
    fun startFresh(password: String, done: () -> Unit) =
        ask("PUT", "/api/session", JSONObject().put("password", password).put("public_key", crypto.publicKeyBase64), token) {
            if (it.ok) {
                setWaiting(false)
                done()
            }
        }

    // A new password or address. The copy of the chats is sealed with both, so it is sealed again

    val address get() = email

    fun askAccountCode(newEmail: String?, done: (to: String?, error: String?) -> Unit) =
        api("POST", "/api/account/code", JSONObject().apply { if (newEmail != null) put("email", newEmail) }) { done(it.dict.str("to"), it.error) }

    fun changePassword(code: String, password: String, done: (String?) -> Unit) = loadBackup { copy, _ ->
        api("PUT", "/api/account/password", JSONObject().put("code", code).put("password", password)) { answer ->
            if (answer.ok) {
                secure.put("backup_secret", password.toByteArray())
                if (copy != null) uploadBackup(copy) {}
            }
            done(answer.error)
        }
    }

    fun changeEmail(code: String, fresh: String, newEmail: String, done: (String?) -> Unit) = loadBackup { copy, _ ->
        api("PUT", "/api/account/email", JSONObject().put("code", code).put("fresh", fresh).put("email", newEmail)) { answer ->
            if (answer.ok) {
                email = answer.dict.str("email") ?: newEmail
                secure.put("email", email.toByteArray())
                crypto.remember(email)
                Accounts.remember(slot, email)
                if (copy != null) uploadBackup(copy) {}
            }
            done(answer.error)
        }
    }

    fun deleteAccount(password: String, done: (String?) -> Unit) = api("DELETE", "/api/account", JSONObject().put("password", password)) { done(it.error) }

    fun syncProfile(username: String, name: String, bio: String, avatar: String, photo: String?, color: String, done: (String?) -> Unit) {
        if (token == null) return done("Войди в аккаунт")
        val body = JSONObject().put("username", username).put("display_name", name).put("bio", bio).put("avatar", avatar).put("color", color)
        if (photo != null) body.put("avatar_photo", photo)
        api("PUT", "/api/profile", body) { answer ->
            if (answer.ok) answer.dict.str("token")?.let(::saveToken)
            done(answer.error)
        }
    }

    // Backup: encrypted here with a key made from the password. Protects against a database leak, not against the server itself

    private fun cipher(mode: Int, nonce: ByteArray): Cipher? {
        val secret = secure.get("backup_secret") ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest("PulseZKBackup:$email:${String(secret)}".toByteArray())
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)) }
    }

    fun uploadBackup(data: ByteArray, done: (String) -> Unit) {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val sealed = cipher(Cipher.ENCRYPT_MODE, nonce)?.let { nonce + it.doFinal(data) } ?: return done("Выйди и войди снова, чтобы сохранять копии")
        api("PUT", "/api/backup", JSONObject().put("encrypted_blob", Base64.encodeToString(sealed, Base64.NO_WRAP))) { done(it.error ?: "Копия сохранена") }
    }

    fun loadBackup(done: (ByteArray?, String) -> Unit) = api("GET", "/api/backup") { answer ->
        val sealed = answer.dict.str("encrypted_blob")?.let { try { Base64.decode(it, Base64.DEFAULT) } catch (_: Exception) { null } }
        if (sealed == null || sealed.size < 29) return@api done(null, if (answer.code == 0) answer.error!! else "Копии на сервере нет")
        val plain = try { cipher(Cipher.DECRYPT_MODE, sealed.copyOf(12))?.doFinal(sealed, 12, sealed.size - 12) } catch (_: Exception) { null }
        done(plain, if (plain == null) "Копия сделана с другим паролем, открыть её нельзя" else "Чаты восстановлены")
    }
}
