package com.example.davgallery.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

/** Small encrypted vault for connection profiles and favorites. */
class SecureStore(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "dav_gallery_vault",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun loadServers(): List<DavServer> = runCatching {
        val array = JSONArray(prefs.getString("servers", "[]"))
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            DavServer(item.getString("name"), item.getString("url"), item.optString("username"), item.optString("password"), item.optBoolean("allowInsecureTls"))
        }
    }.getOrDefault(emptyList())

    fun saveServers(servers: List<DavServer>) {
        val array = JSONArray()
        servers.forEach { server ->
            array.put(JSONObject().put("name", server.name).put("url", server.url).put("username", server.username)
                .put("password", server.password).put("allowInsecureTls", server.allowInsecureTls))
        }
        prefs.edit().putString("servers", array.toString()).apply()
    }

    fun loadFavorites(): Set<String> = prefs.getStringSet("favorites", mutableSetOf())?.toSet() ?: emptySet()
    fun saveFavorites(favorites: Set<String>) { prefs.edit().putStringSet("favorites", favorites.toMutableSet()).apply() }
    fun darkTheme(): Boolean = prefs.getBoolean("dark_theme", false)
    fun saveDarkTheme(dark: Boolean) { prefs.edit().putBoolean("dark_theme", dark).apply() }
}
