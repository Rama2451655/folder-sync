package com.triovision.foldersync.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class QueuedFolder(
    val uriString: String,
    val displayName: String,
    val fileCount: Int = 0
)

class SyncStore(context: Context) {
    private val prefs = context.getSharedPreferences("triovision_folder_sync_v2", Context.MODE_PRIVATE)

    var rawDestinationInput: String
        get() = prefs.getString("target_path_raw", "images") ?: "images"
        set(value) = prefs.edit().putString("target_path_raw", value).apply()

    fun getNormalizedOneDrivePath(): String {
        var cleaned = rawDestinationInput.trim().replace("\\", "/")
        val oneDriveRegex = Regex("""^[A-Za-z]:/OneDrive(?:\s*-\s*[^/]+)?/?""", RegexOption.IGNORE_CASE)
        cleaned = cleaned.replace(oneDriveRegex, "")
        cleaned = cleaned.replace(Regex("^OneDrive/", RegexOption.IGNORE_CASE), "")
        return cleaned.trim('/')
    }

    var accessToken: String
        get() = prefs.getString("ms_access_token", "") ?: ""
        set(value) = prefs.edit().putString("ms_access_token", value.trim()).apply()

    var refreshToken: String
        get() = prefs.getString("ms_refresh_token", "") ?: ""
        set(value) = prefs.edit().putString("ms_refresh_token", value.trim()).apply()

    var tokenExpiresAtMillis: Long
        get() = prefs.getLong("ms_token_expires_at", 0L)
        set(value) = prefs.edit().putLong("ms_token_expires_at", value).apply()

    var connectedAccountLabel: String
        get() = prefs.getString("connected_account", "") ?: ""
        set(value) = prefs.edit().putString("connected_account", value).apply()

    var pkceCodeVerifier: String
        get() = prefs.getString("pkce_verifier", "") ?: ""
        set(value) = prefs.edit().putString("pkce_verifier", value).apply()

    var includeVideos: Boolean
        get() = prefs.getBoolean("include_videos", true)
        set(value) = prefs.edit().putBoolean("include_videos", value).apply()

    var autoSyncEnabled: Boolean
        get() = prefs.getBoolean("auto_sync_enabled", false)
        set(value) = prefs.edit().putBoolean("auto_sync_enabled", value).apply()

    var lastStatusSummary: String
        get() = prefs.getString("last_status", "Ready for direct OneDrive upload") ?: "Ready"
        set(value) = prefs.edit().putString("last_status", value).apply()

    fun isSignedIn(): Boolean = accessToken.isNotBlank() || refreshToken.isNotBlank()

    fun signOut() {
        prefs.edit()
            .remove("ms_access_token")
            .remove("ms_refresh_token")
            .remove("ms_token_expires_at")
            .remove("connected_account")
            .apply()
    }

    fun getSelectedFolders(): List<QueuedFolder> {
        val raw = prefs.getString("selected_folders_json", "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val uri = obj.optString("uri")
                    val name = obj.optString("name")
                    val count = obj.optInt("count", 0)
                    if (uri.isNotBlank()) add(QueuedFolder(uri, name.ifBlank { "Folder" }, count))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addSelectedFolder(uriString: String, displayName: String, fileCount: Int) {
        val current = getSelectedFolders().toMutableList()
        val existingIdx = current.indexOfFirst { it.uriString == uriString }
        if (existingIdx >= 0) {
            current[existingIdx] = QueuedFolder(uriString, displayName, fileCount)
        } else {
            current.add(QueuedFolder(uriString, displayName, fileCount))
        }
        saveSelectedFolders(current)
    }

    fun removeSelectedFolder(uriString: String) {
        val updated = getSelectedFolders().filterNot { it.uriString == uriString }
        saveSelectedFolders(updated)
    }

    fun clearSelectedFolders() {
        saveSelectedFolders(emptyList())
    }

    private fun saveSelectedFolders(folders: List<QueuedFolder>) {
        val arr = JSONArray()
        for (folder in folders) {
            arr.put(
                JSONObject()
                    .put("uri", folder.uriString)
                    .put("name", folder.displayName)
                    .put("count", folder.fileCount)
            )
        }
        prefs.edit().putString("selected_folders_json", arr.toString()).apply()
    }

    fun isSynced(mediaKey: String): Boolean {
        val synced = prefs.getStringSet("synced_keys", emptySet()) ?: emptySet()
        return synced.contains(mediaKey)
    }

    fun markAllSynced(keys: List<String>) {
        if (keys.isEmpty()) return
        val current = prefs.getStringSet("synced_keys", emptySet())?.toMutableSet() ?: mutableSetOf()
        current.addAll(keys)
        prefs.edit().putStringSet("synced_keys", current).apply()
    }
}
