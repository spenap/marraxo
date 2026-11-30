package com.simonpena.marraxo.upnp

import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Speakers and TVs remembered across restarts, and confirmed at their address before a search finds them. */
@RunWith(RobolectricTestRunner::class)
class KnownRenderersTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val fakes = mutableListOf<FakeRenderer>()

    @After fun tearDown() = fakes.forEach { it.close() }

    private fun fake(kind: FakeRenderer.Kind, room: String) = FakeRenderer(kind, room).also { fakes += it }

    @Test fun `a known speaker that answers at its address is confirmed as it is now`() {
        val estudio = fake(FakeRenderer.Kind.SONOS, "Estudio")
        assertEquals(estudio.renderer, confirm(estudio.renderer))
    }

    @Test fun `the TV is confirmed too`() {
        val frame = fake(FakeRenderer.Kind.TV, "The Frame")
        assertEquals(frame.renderer, confirm(frame.renderer))
    }

    @Test fun `a speaker that doesn't answer, as on another Wi-Fi, isn't confirmed`() {
        // A name no other test uses: tests run in parallel, and one of their fakes
        // may take the freed port; it answers, but as another device.
        val gone = fake(FakeRenderer.Kind.SONOS, "Gone")
        gone.close()
        assertNull(confirm(gone.renderer))
    }

    @Test fun `another device now at that address isn't confirmed`() {
        val estudio = fake(FakeRenderer.Kind.SONOS, "Estudio")
        estudio.udn = "RINCON_SOMEONE_ELSE"
        assertNull(confirm(estudio.renderer))
    }

    @Test fun `remembered rooms survive a restart, the newest address winning`() {
        val estudio = fake(FakeRenderer.Kind.SONOS, "Estudio").renderer
        val cocina = fake(FakeRenderer.Kind.SONOS, "Cocina").renderer
        val frame = fake(FakeRenderer.Kind.TV, "The Frame").renderer
        KnownRenderers(context).remember(withSonosGroup(listOf(estudio, cocina)))
        val moved = estudio.copy(avTransport = "http://10.0.0.9:1400/avt", location = "http://10.0.0.9:1400/description.xml")
        KnownRenderers(context).remember(listOf(moved, frame))
        assertEquals(setOf(moved, cocina, frame), KnownRenderers(context).all().toSet()) // rooms only, no group
    }

    @Test fun `a renderer without an address isn't remembered`() {
        val estudio = fake(FakeRenderer.Kind.SONOS, "Estudio").renderer
        KnownRenderers(context).remember(listOf(estudio.copy(location = null)))
        assertEquals(emptyList<Renderer>(), KnownRenderers(context).all())
    }

    @Test fun `the address travels with the renderer to the playback service`() {
        val estudio = fake(FakeRenderer.Kind.SONOS, "Estudio").renderer
        assertEquals(estudio, Renderer.fromBundle(estudio.toBundle()))
    }
}
