package com.simonpena.marraxo.upnp

import androidx.test.core.app.ApplicationProvider
import com.simonpena.marraxo.idle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** The speakers and TV as routes in Android's output switcher, for Marraxo's own playback only. */
@RunWith(RobolectricTestRunner::class)
class UpnpRouteProviderTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val estudio = room("Estudio", "192.168.1.130")
    private val cocina = room("Cocina", "192.168.1.132")
    private val frame = Renderer("The Frame", "UE55LS003", "http://192.168.1.128:9197/upnp/control/AVTransport1", null, id = "frame")
    private val picks = mutableListOf<Renderer?>()
    private val volumes = mutableListOf<Int>()
    private lateinit var provider: UpnpRouteProvider

    private fun room(name: String, ip: String) = Renderer(
        name, "Sonos One SL", "http://$ip:1400/avt", "http://$ip:1400/rc", id = "RINCON_$name",
        groupRenderingControl = "http://$ip:1400/grc",
    )

    @Before fun setUp() {
        OutputRoutes.onPick = { picks += it }
        OutputRoutes.onVolume = { volumes += it }
        provider = Robolectric.buildService(UpnpRouteProvider::class.java).create().get()
        provider.publish(listOf(estudio, cocina, frame))
        idle()
    }

    @After fun tearDown() {
        OutputRoutes.onPick = null
        OutputRoutes.onVolume = null
    }

    private val ours get() = context.packageName

    @Test fun `each room, the TV and the rooms together are routes`() {
        val group = withSonosGroup(listOf(estudio, cocina)).single { it.isGroup }
        assertEquals("group:RINCON_Cocina", UpnpRouteProvider.routeId(group))
        assertEquals("RINCON_Estudio", UpnpRouteProvider.routeId(estudio))
        provider.onCreateSession(1, ours, "group:RINCON_Cocina", null)
        assertEquals(listOf<Renderer?>(group), picks)
    }

    @Test fun `picking a speaker in the switcher plays there, and this phone brings it back`() {
        provider.onCreateSession(1, ours, "RINCON_Estudio", null)
        assertEquals(listOf<Renderer?>(estudio), picks)
        assertTrue(provider.isSelected(estudio))
        assertFalse(provider.isSelected(cocina))

        provider.onReleaseSession(2, provider.current!!.first)
        assertEquals(listOf(estudio, null), picks)
        assertFalse(provider.isSelected(estudio))
    }

    @Test fun `another app's playback is never sent to the speakers`() {
        provider.onCreateSession(1, "com.example.other", "RINCON_Estudio", null)
        assertEquals(emptyList<Renderer?>(), picks)
        assertEquals(null, provider.current)
    }

    @Test fun `a speaker no longer listed can't be picked`() {
        provider.onCreateSession(1, ours, "RINCON_Gone", null)
        assertEquals(emptyList<Renderer?>(), picks)
    }

    @Test fun `one output at a time`() {
        provider.onCreateSession(1, ours, "RINCON_Estudio", null)
        provider.onCreateSession(2, ours, "frame", null)
        assertEquals(listOf<Renderer?>(estudio, frame), picks)
        assertEquals("frame", provider.current?.second)
    }

    @Test fun `the switcher's slider sets the speaker's volume, within its range`() {
        provider.onCreateSession(1, ours, "RINCON_Estudio", null)
        provider.onSetSessionVolume(2, provider.current!!.first, 140)
        assertEquals(listOf(100), volumes)
        provider.showVolume(12)
        assertEquals(12, provider.session("RINCON_Estudio").volume)
    }

    @Test fun `leaving the speakers in the app shows this phone in the switcher`() {
        provider.onCreateSession(1, ours, "RINCON_Estudio", null)
        provider.releaseAll()
        assertEquals(null, provider.current)
        assertFalse(provider.isSelected(estudio))
    }
}
