package com.simonpena.marraxo.upnp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The rooms and TVs found before, kept across restarts with the address where each can be asked. */
class KnownRenderers(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("renderers", Context.MODE_PRIVATE)

    fun all(): List<Renderer> = runCatching {
        val list = JSONArray(prefs.getString(KEY, "[]"))
        List(list.length()) { list.getJSONObject(it).toRenderer() }
    }.getOrDefault(emptyList())

    /** Adds what a search [found], newest first; a room seen at a new address replaces the old one. Groups aren't kept. */
    fun remember(found: List<Renderer>) {
        val rooms = found.filter { !it.isGroup && it.location != null }
        if (rooms.isEmpty()) return
        val kept = (rooms + all().filter { old -> rooms.none { it.sameDevice(old) } }).take(MAX)
        prefs.edit().putString(KEY, JSONArray(kept.map { it.toJson() }).toString()).apply()
    }

    private fun Renderer.sameDevice(other: Renderer) = if (id != null && other.id != null) id == other.id else location == other.location

    private fun Renderer.toJson() = JSONObject()
        .put("name", name).put("model", model).put("avTransport", avTransport)
        .putOpt("renderingControl", renderingControl).putOpt("id", id)
        .putOpt("groupRenderingControl", groupRenderingControl).put("location", location)

    private fun JSONObject.toRenderer() = Renderer(
        getString("name"), getString("model"), getString("avTransport"), optString("renderingControl").ifEmpty { null },
        optString("id").ifEmpty { null }, optString("groupRenderingControl").ifEmpty { null }, location = getString("location"),
    )

    private companion object {
        const val KEY = "known"
        const val MAX = 12
    }
}

/**
 * The known renderers answering at their address now. Checked when the
 * app comes to the front (~50 ms on the home Wi-Fi), so the picker lists
 * them before a search would; on another network nothing answers and
 * none are listed.
 */
object NearbyRenderers {
    private val confirmed = MutableStateFlow<List<Renderer>>(emptyList())
    val nearby: StateFlow<List<Renderer>> = confirmed

    suspend fun check(context: Context) = withContext(Dispatchers.IO) {
        val known = KnownRenderers(context).all()
        confirmed.value = coroutineScope { known.map { async { confirm(it) } }.awaitAll().filterNotNull() }
    }
}
