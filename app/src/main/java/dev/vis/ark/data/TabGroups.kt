package dev.vis.ark.data

import androidx.compose.runtime.mutableStateListOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * Chrome-style tab groups: named, coloured folders of tabs shown inside the tab switcher.
 */
object TabGroups {
    data class Group(val id: Int, val name: String, val color: Int)

    val COLORS = listOf(
        0xFF3F6FD8, 0xFF00897B, 0xFF8E3F63, 0xFF43A047,
        0xFFF9A825, 0xFFEF6C00, 0xFFE53935, 0xFF8E24AA,
    ).map { it.toInt() }

    val list = mutableStateListOf<Group>()
    private var loaded = false

    fun load() {
        if (loaded) return
        loaded = true
        val arr = runCatching { JSONArray(Prefs.getString("tabGroups") ?: "[]") }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            arr.getJSONObject(i).run {
                list += Group(getInt("id"), optString("name", "Group"), optInt("color", COLORS[0]))
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("color", it.color)) }
        Prefs.putString("tabGroups", arr.toString())
    }

    fun byId(id: Int): Group? {
        if (id == 0) return null
        load()
        return list.firstOrNull { it.id == id }
    }

    fun add(name: String, color: Int = COLORS[list.size % COLORS.size]): Group {
        load()
        val id = (list.maxOfOrNull { it.id } ?: 0) + 1
        val g = Group(id, name.trim().ifBlank { "Group $id" }, color)
        list += g
        save()
        return g
    }

    fun update(g: Group) {
        load()
        val i = list.indexOfFirst { it.id == g.id }
        if (i >= 0) {
            list[i] = g.copy(name = g.name.trim().ifBlank { "Group ${g.id}" })
            save()
        }
    }

    /** Ungroups all tabs in [id] and deletes the group metadata. */
    fun ungroup(id: Int) {
        load()
        list.removeAll { it.id == id }
        save()
        dev.vis.ark.browser.Browser.tabs.filter { it.groupId == id }.forEach { it.groupId = 0 }
        dev.vis.ark.browser.Browser.save()
    }

    fun removeIfEmpty(id: Int) {
        if (id == 0) return
        load()
        if (dev.vis.ark.browser.Browser.tabs.none { it.groupId == id }) {
            if (list.removeAll { it.id == id }) save()
        }
    }
}
