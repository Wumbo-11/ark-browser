package dev.vis.ark.data

import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * Browser profiles: up to five, each with its own open tabs, history, cookies, site storage and website
 * permissions, so being signed in somewhere in one profile doesn't sign you in in another. "Personal" (id 0)
 * is the profile every Ark install already had. Private tabs stay private in every profile.
 */
object Profiles {
    data class Profile(val id: Int, val name: String, val color: Int)

    const val MAX = 5
    val list = mutableStateListOf<Profile>()
    private var loaded = false

    fun load() {
        if (loaded) return
        loaded = true
        val arr = runCatching { JSONArray(Prefs.getString("profiles") ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) arr.getJSONObject(i).run { list += Profile(getInt("id"), optString("name"), optInt("color")) }
        if (list.none { it.id == 0 }) list.add(0, Profile(0, "Personal", 0xFF8E3F63.toInt()))
        if (list.none { it.id == Prefs.profile }) Prefs.profile = 0
    }

    private fun save() {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("color", it.color)) }
        Prefs.putString("profiles", arr.toString())
    }

    val current: Profile get() { load(); return list.firstOrNull { it.id == Prefs.profile } ?: list.first() }

    /** GeckoView's storage container for a profile: cookies, storage and permissions are kept apart per container. */
    fun contextId(id: Int = Prefs.profile): String? = if (id == 0) null else "ark-profile-$id"

    fun sessionDir(id: Int) = if (id == 0) "session" else "session-p$id"
    fun historyDb(id: Int) = if (id == 0) "history.db" else "history-p$id.db"

    fun add(name: String, color: Int): Profile? {
        load()
        if (list.size >= MAX) return null
        val p = Profile((list.maxOfOrNull { it.id } ?: 0) + 1, name.trim().ifBlank { "Profile" }, color)
        list += p; save()
        return p
    }

    fun update(p: Profile) { val i = list.indexOfFirst { it.id == p.id }; if (i >= 0) { list[i] = p; save() } }

    /** Removes a profile that isn't in use, with its tabs, history, cookies and site data. */
    fun delete(ctx: android.content.Context, id: Int) {
        if (id == 0 || id == Prefs.profile) return
        list.removeAll { it.id == id }; save()
        contextId(id)?.let { c -> runCatching { dev.vis.ark.browser.Engine.runtime.storageController.clearDataForSessionContext(c) } }
        kotlin.concurrent.thread {
            java.io.File(ctx.filesDir, sessionDir(id)).deleteRecursively()
            java.io.File(ctx.cacheDir, "thumbs-p$id").deleteRecursively()
            ctx.deleteDatabase(historyDb(id))
        }
    }
}
