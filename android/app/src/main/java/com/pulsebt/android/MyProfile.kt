package com.pulsebt.android

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat

/** What this phone remembers about its owner */
class MyProfile(private val context: Context, slot: String) {
    private val prefs = context.getSharedPreferences("pulse_prefs" + Accounts.suffix(slot), Context.MODE_PRIVATE)
    val name = mutableStateOf(prefs.getString("name", Build.MODEL) ?: "Android")
    val username = mutableStateOf(prefs.getString("username", "") ?: "")
    val bio = mutableStateOf(prefs.getString("bio", "") ?: "")
    val avatar = mutableStateOf(prefs.getString("avatar", "🤖") ?: "🤖")
    val sound = mutableStateOf(prefs.getBoolean("sound", true))

    fun update(name: String, avatar: String, username: String, bio: String) {
        this.name.value = name
        this.avatar.value = avatar
        this.username.value = username
        this.bio.value = bio
        prefs.edit().putString("name", name).putString("avatar", avatar).putString("username", username).putString("bio", bio).apply()
    }

    fun changeSound(on: Boolean) {
        sound.value = on
        prefs.edit().putBoolean("sound", on).apply()
    }

    /** News from Pulse itself */
    fun announce(id: String, text: String) {
        val user = OnlineRelayManager.clean(username.value)
        val body = text.replace("{name}", if (user.isEmpty()) name.value else "@$user")
        val note = NotificationCompat.Builder(context, if (sound.value) "pulse_messages" else "pulse_silent")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Pulse ✓").setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true).build()
        try { context.getSystemService(NotificationManager::class.java).notify("news", id.hashCode(), note) } catch (_: SecurityException) {}
    }
}
