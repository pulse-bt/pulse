package com.pulsebt.android

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

object UpdateChecker {
    val globalTakenUsernames = mutableSetOf("pulse", "pulse_official", "admin", "support", "official")
    val verifiedUsernames = mutableSetOf("pulse", "pulse_creator")

    private const val API_URL = "https://api.github.com/repos/pulse-bt/pulse/releases/latest"
    private const val SUPABASE_USERNAMES_URL = "https://phvqoixzewccnfpovhtz.supabase.co/rest/v1/usernames"
    private const val SUPABASE_ANNOUNCEMENTS_URL = "https://phvqoixzewccnfpovhtz.supabase.co/rest/v1/announcements"
    private const val SUPABASE_ANON_KEY = "sb_publishable_0vhAeE003BLnS9xK84cAaA_-t_Ykg5M"

    /** Through the proxy, when there is one, like everything else */
    private fun get(url: String): String? {
        val req = Request.Builder().url(url).header("User-Agent", "Pulse-Android")
        if (url.startsWith("https://phvqoixzewccnfpovhtz")) req.header("apikey", SUPABASE_ANON_KEY)
        return Net.client.newCall(req.build()).execute().use { if (it.code == 200) it.body?.string() else null }
    }

    fun checkSilently(context: Context, currentVersion: String, myUsername: String = "", onAnnouncement: ((String, String) -> Unit)? = null) {
        if (!hasInternet(context)) return

        Thread {
            try {
                val body = get(API_URL)
                if (body != null) {
                    val json = JSONObject(body)
                    val tag = json.optString("tag_name", "")
                    val htmlUrl = json.optString("html_url", "")
                    if (tag.isNotEmpty() && htmlUrl.isNotEmpty() && isNewer(tag, currentVersion)) {
                        showUpdateNotification(context, tag, htmlUrl)
                    }
                }
            } catch (_: Exception) {}

            if (onAnnouncement != null) {
                try {
                    val raw = get("$SUPABASE_ANNOUNCEMENTS_URL?select=id,text,target_username&order=created_at.asc")
                    if (raw != null) {
                        val arr = org.json.JSONArray(raw)
                        val prefs = context.getSharedPreferences("pulse_prefs", Context.MODE_PRIVATE)
                        val seen = prefs.getStringSet("seen_announcements", emptySet())?.toMutableSet() ?: mutableSetOf()
                        val cleanMyUser = myUsername.trim().trimStart('@').lowercase()
                        var changed = false
                        for (i in 0 until arr.length()) {
                            val item = arr.getJSONObject(i)
                            val id = item.optString("id", "")
                            val text = item.optString("text", "")
                            val target = item.optString("target_username", "").trim().trimStart('@').lowercase()
                            if (target.isNotEmpty() && target != "null" && target != cleanMyUser) continue
                            if (id.isNotEmpty() && text.isNotEmpty() && seen.add(id)) {
                                changed = true
                                onAnnouncement(id, text)
                            }
                        }
                        if (changed) prefs.edit().putStringSet("seen_announcements", seen).apply()
                    }
                } catch (_: Exception) {}
            }

            fetchGlobalUsernamesSync()
        }.start()
    }

    private fun fetchGlobalUsernamesSync() {
        try {
            val raw = get("$SUPABASE_USERNAMES_URL?select=username,verified")
            if (raw != null) {
                val arr = org.json.JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val row = arr.getJSONObject(i)
                    val u = row.optString("username", "").lowercase()
                    if (u.isNotEmpty()) {
                        globalTakenUsernames.add(u)
                        if (row.optBoolean("verified", false)) verifiedUsernames.add(u)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun claimUsername(rawUsername: String, deviceId: String) {
        val clean = rawUsername.trim().trimStart('@').lowercase()
        if (clean.length < 4 || clean == "pulse" || !clean.matches(Regex("^[a-z0-9_]+$"))) return
        Thread {
            try {
                val body = JSONObject().apply {
                    put("username", clean)
                    put("device_id", deviceId)
                }.toString()
                val req = Request.Builder().url(SUPABASE_USERNAMES_URL).header("apikey", SUPABASE_ANON_KEY).header("Prefer", "resolution=ignore-duplicates")
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                Net.client.newCall(req).execute().close()
                fetchGlobalUsernamesSync()
            } catch (_: Exception) {}
        }.start()
    }

    private fun hasInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun showUpdateNotification(context: Context, version: String, url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            val pi = PendingIntent.getActivity(
                context, 9001, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(context, "pulse_messages")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Pulse ✓")
                .setContentText("Доступно обновление $version")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(9001, notif)
        } catch (_: Exception) {}
    }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = remote.trimStart('v', 'V').split(".").mapNotNull { it.toIntOrNull() }
        val c = current.trimStart('v', 'V').split(".").mapNotNull { it.toIntOrNull() }
        val n = maxOf(r.size, c.size)
        for (i in 0 until n) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}
