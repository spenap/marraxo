package com.simonpena.marraxo.upnp

import android.media.MediaRoute2Info
import android.media.MediaRoute2ProviderService
import android.media.RouteDiscoveryPreference
import android.media.RoutingSessionInfo
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Offers the speakers and the TV to Android's output switcher (the chip on
 * the media controls), for Marraxo's own playback only. Picking one there
 * moves playback to it through [OutputRoutes]; picking this phone releases
 * the session and playback comes back. The session's volume is the
 * renderer's.
 */
class UpnpRouteProvider : MediaRoute2ProviderService() {
    private val scope = MainScope()
    private var routes = mapOf<String, Renderer>() // route id → renderer
    private var found = listOf<Renderer>()
    private var searching: Job? = null
    private var volume = 0
    /** The switcher's session and the route it plays on, while Marraxo plays on a renderer. */
    internal var current: Pair<String, String>? = null
        private set

    override fun onCreate() {
        super.onCreate()
        OutputRoutes.provider = this
        scope.launch { NearbyRenderers.nearby.collect { publish(found + it) } }
    }

    override fun onDestroy() {
        if (OutputRoutes.provider === this) OutputRoutes.provider = null
        scope.cancel()
        super.onDestroy()
    }

    /** Someone wants our routes (the switcher opened, or the app runs): search, and list the known ones meanwhile. */
    override fun onDiscoveryPreferenceChanged(preference: RouteDiscoveryPreference) {
        if (FEATURE !in preference.preferredFeatures || searching?.isActive == true) return
        searching = scope.launch {
            launch { NearbyRenderers.check(this@UpnpRouteProvider) }
            val all = withContext(Dispatchers.IO) { runCatching { discoverRenderers(this@UpnpRouteProvider) }.getOrDefault(emptyList()) }
            found = all.filter { !it.isGroup }
            withContext(Dispatchers.IO) { KnownRenderers(this@UpnpRouteProvider).remember(all) }
            publish(found + NearbyRenderers.nearby.value)
        }
    }

    internal fun publish(rooms: List<Renderer>) {
        routes = withSonosGroup(rooms.filter { !it.isGroup }.distinctBy { it.id ?: it.avTransport }.sortedBy { it.name })
            .associateBy(::routeId)
        notifyRoutes(routes.map { (id, r) -> routeInfo(id, r) })
    }

    override fun onCreateSession(requestId: Long, packageName: String, routeId: String, sessionHints: Bundle?) {
        val renderer = routes[routeId]
        when {
            packageName != this.packageName -> notifyRequestFailed(requestId, REASON_REJECTED)
            renderer == null -> notifyRequestFailed(requestId, REASON_ROUTE_NOT_AVAILABLE)
            else -> {
                releaseAll() // one output at a time
                val session = session(routeId)
                current = session.id to routeId
                notifySessionCreated(requestId, session)
                OutputRoutes.onPick?.invoke(renderer)
            }
        }
    }

    override fun onTransferToRoute(requestId: Long, sessionId: String, routeId: String) {
        val renderer = routes[routeId] ?: return notifyRequestFailed(requestId, REASON_ROUTE_NOT_AVAILABLE)
        current = sessionId to routeId
        notifySessionUpdated(session(routeId, sessionId))
        OutputRoutes.onPick?.invoke(renderer)
    }

    override fun onReleaseSession(requestId: Long, sessionId: String) {
        if (current?.first == sessionId) current = null
        notifySessionReleased(sessionId)
        OutputRoutes.onPick?.invoke(null)
    }

    override fun onSetSessionVolume(requestId: Long, sessionId: String, volume: Int) = setVolume(volume)
    override fun onSetRouteVolume(requestId: Long, routeId: String, volume: Int) = setVolume(volume)
    override fun onSelectRoute(requestId: Long, sessionId: String, routeId: String) = notifyRequestFailed(requestId, REASON_INVALID_COMMAND)
    override fun onDeselectRoute(requestId: Long, sessionId: String, routeId: String) = notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    private fun setVolume(volume: Int) {
        OutputRoutes.onVolume?.invoke(volume.coerceIn(0, MAX_VOLUME))
    }

    /** Whether the switcher already shows [renderer] as where Marraxo plays. */
    fun isSelected(renderer: Renderer) = current?.second == routeId(renderer)

    /** Playback left the speakers from inside the app: the switcher shows this phone again. */
    fun releaseAll() {
        current?.let { (session, _) -> notifySessionReleased(session) }
        current = null
    }

    /** The renderer's volume changed: the switcher's slider follows. */
    fun showVolume(volume: Int) {
        if (volume == this.volume) return
        this.volume = volume
        current?.let { (session, route) -> notifySessionUpdated(session(route, session)) }
    }

    private fun routeInfo(id: String, r: Renderer) = MediaRoute2Info.Builder(id, r.name)
        .addFeature(FEATURE)
        .setType(if (r.isSpeaker) MediaRoute2Info.TYPE_REMOTE_SPEAKER else MediaRoute2Info.TYPE_REMOTE_TV)
        .setDescription(r.model)
        .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
        .setVolumeMax(MAX_VOLUME)
        .setVolume(volume)
        .build()

    internal fun session(routeId: String, sessionId: String = "upnp:$routeId") =
        RoutingSessionInfo.Builder(sessionId, packageName)
            .addSelectedRoute(routeId)
            .apply { routes.keys.filter { it != routeId }.forEach { addTransferableRoute(it) } }
            .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
            .setVolumeMax(MAX_VOLUME)
            .setVolume(volume)
            .build()

    companion object {
        const val FEATURE = "com.simonpena.marraxo.UPNP_RENDERER"
        const val MAX_VOLUME = 100 // UPnP RenderingControl's range

        fun routeId(r: Renderer) = (if (r.isGroup) "group:" else "") + (r.id ?: r.avTransport)
    }
}

/** Connects the route provider with the playback service; both live in the app's process. */
object OutputRoutes {
    var provider: UpnpRouteProvider? = null
    /** Set by the playback service while it runs: moves playback to a renderer, or back to this phone. */
    var onPick: ((Renderer?) -> Unit)? = null
    /** Set by the playback service while it runs: the renderer's volume, 0–100. */
    var onVolume: ((Int) -> Unit)? = null
}
