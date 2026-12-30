package com.mountfs.app.storage

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One configured SMB network share. Password is stored in private app prefs. */
data class SmbShare(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val shareName: String,
    val domain: String = "",
    val username: String = "",
    val password: String = "",
)

/** Persists the user's SMB shares. */
class ShareStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mountfs_shares", Context.MODE_PRIVATE)

    fun all(): List<SmbShare> {
        val arr = try {
            JSONArray(prefs.getString(KEY, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SmbShare(
                id = o.optString("id", UUID.randomUUID().toString()),
                name = o.getString("name"),
                host = o.getString("host"),
                shareName = o.getString("share"),
                domain = o.optString("domain", ""),
                username = o.optString("user", ""),
                password = o.optString("pass", ""),
            )
        }
    }

    fun add(share: SmbShare) {
        val arr = JSONArray(prefs.getString(KEY, "[]"))
        arr.put(JSONObject().apply {
            put("id", share.id)
            put("name", share.name)
            put("host", share.host)
            put("share", share.shareName)
            put("domain", share.domain)
            put("user", share.username)
            put("pass", share.password)
        })
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun remove(id: String) {
        val kept = all().filter { it.id != id }
        val arr = JSONArray()
        kept.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("host", s.host)
                put("share", s.shareName)
                put("domain", s.domain)
                put("user", s.username)
                put("pass", s.password)
            })
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun find(id: String): SmbShare? = all().firstOrNull { it.id == id }

    companion object {
        private const val KEY = "shares"
    }
}
