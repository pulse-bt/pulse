package com.pulsebt.android

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest
import java.util.UUID

/**
 * One account with everything of its own: key, sign-in, connection, chats, names, blocks, backgrounds and privacy.
 * [slot] is part of the names under which all this is stored. It is empty for the first one, as before 7.1.
 */
class Account(app: Context, val slot: String) {
    private val secure = SecureStore(app, slot)
    val auth = AuthManager(app, slot, secure, CryptoHelper(secure))
    val store = ChatStore(app, slot, auth.crypto, auth, MyProfile(app, slot))
    val signedIn get() = auth.isAuthenticated.value
}

/** All of them stay connected at the same time, [current] is the one on the screen. Main thread only. */
object Accounts {
    const val LIMIT = 3
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("pulse_accounts", Context.MODE_PRIVATE)
    var list by mutableStateOf<List<Account>>(emptyList())
        private set
    private var chosen by mutableStateOf<Account?>(null)
    val current: Account get() = chosen!!
    val slot: String get() = chosen?.slot ?: ""
    var foreground = false

    fun suffix(slot: String) = if (slot.isEmpty()) "" else "_$slot"

    fun start(context: Context) {
        app = context
        list = prefs.getString("slots", "")!!.split(',').distinct().take(LIMIT).map { Account(app, it) }
        chosen = list.firstOrNull { it.slot == prefs.getString("current", "") } ?: list.first()
        list.filter { it.signedIn }.forEach { remember(it.slot, it.auth.address) }
        Net.onChange = { list.filter { it.signedIn }.forEach { it.store.relay.connect() } }
        Api.token = { current.auth.token }
    }

    private fun keep(next: List<Account>, shown: Account) {
        val gone = list - next.toSet()
        list = next
        chosen = shown
        prefs.edit().putString("slots", next.joinToString(",") { it.slot }).putString("current", shown.slot).commit()
        gone.forEach { it.store.close() }
    }

    fun select(account: Account) {
        val before = current
        if (account === before || account !in list) return
        if (Calls.busy || GroupCalls.busy) return Toast.makeText(app, "Сначала заверши звонок", Toast.LENGTH_SHORT).show()
        (app as PulseApplication).voice.stopPlaying()
        before.store.active = null
        GroupCalls.running.clear() // the other account may be in the same groups
        // An account that was never signed in is not worth keeping
        keep(list.filter { it.signedIn || it === account }, account)
    }

    fun add() {
        if (list.size >= LIMIT) return
        val next = Account(app, fresh())
        list = list + next
        select(next)
        if (current !== next) list = list - next // a call is running
    }

    /** After signing out: the next account, or the sign-in form when this was the only one */
    fun leave(account: Account) {
        val rest = list - account
        if (rest.isNotEmpty()) keep(rest, if (current === account) rest.first() else current)
    }

    fun of(slot: String?) = list.firstOrNull { it.slot == (slot ?: "") }

    // Where the things of an account are, also after it signed out. Only a fingerprint of the address is written down

    private fun fresh() = UUID.randomUUID().toString().take(8)
    private fun home(mail: String) = "home_" + MessageDigest.getInstance("SHA-256").digest(mail.trim().lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
    private fun homes() = prefs.all.filter { it.key.startsWith("home_") }

    fun remember(slot: String, mail: String) {
        if (mail.isEmpty()) return
        prefs.edit().apply { homes().filter { it.value == slot }.keys.forEach(::remove); putString(home(mail), slot) }.commit()
    }

    /** The account that will sign in with [mail]. Null when it is open already, then it is shown. */
    fun homeFor(mail: String): Account? {
        list.firstOrNull { it.signedIn && it.auth.address.equals(mail.trim(), true) }?.let {
            Toast.makeText(app, "Этот аккаунт уже добавлен", Toast.LENGTH_SHORT).show()
            select(it)
            return null
        }
        val here = current
        val slot = prefs.getString(home(mail), null) ?: if (homes().containsValue(here.slot)) fresh() else here.slot
        if (slot == here.slot) return here
        val next = of(slot) ?: Account(app, slot)
        keep(list.map { if (it === here) next else it }.distinct(), next)
        return next
    }

    /** Two accounts of this phone may write to each other and then share a file */
    fun othersHave(message: String, but: ChatStore) = list.any { it.store !== but && it.store.has(message) }
}
