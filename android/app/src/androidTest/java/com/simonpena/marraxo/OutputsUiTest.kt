package com.simonpena.marraxo

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.simonpena.marraxo.upnp.FakeRenderer
import com.simonpena.marraxo.upnp.KnownRenderers
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The output picker lists a speaker known from before as soon as it answers at its address. Nothing plays. */
@RunWith(AndroidJUnit4::class)
class OutputsUiTest {
    @get:Rule val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val fake = FakeRenderer(FakeRenderer.Kind.SONOS, "Fake Room")
    private lateinit var player: PlayerHolder

    private val library = listOf(
        Album(1, "Face Value", "Phil Collins", 1981, listOf(
            Track(100, "In the Air Tonight", "Phil Collins", "Face Value", 1, 336_000, 100, silence, "Phil Collins/Face Value/01.mp3"),
        ), "Rock"),
    )

    @Before fun setUp() {
        forget()
        KnownRenderers(context).remember(listOf(fake.renderer))
        main { player = PlayerHolder(context) }
        compose.setContent {
            MakoApp(hasPermission = true, library = library, player = player, hidden = Hidden(context), status = null, onGrant = {}, onRescan = {})
        }
    }

    @After fun tearDown() {
        main { player.play(emptyList(), 0) }
        compose.waitUntil(5_000) { player.currentTrackId == null }
        main { player.release() }
        fake.close()
        forget()
    }

    private fun forget() = context.getSharedPreferences("renderers", Context.MODE_PRIVATE).edit().clear().commit()

    private fun main(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun openPicker() {
        compose.onNodeWithText("Face Value").performClick()
        compose.onNodeWithText("In the Air Tonight").performClick()
        compose.waitUntil(5_000) { player.currentTrackId == 100L }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("In the Air Tonight").performClick() // the mini player
        compose.onNodeWithText("This phone", substring = true).performClick() // "Playing on This phone"
        compose.waitUntil(5_000) { shown("Play on") }
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test fun aKnownSpeakerThatAnswersIsListedBeforeTheSearchEnds() {
        openPicker()
        // The search listens for 2.5 s; asking the known address takes milliseconds.
        compose.waitUntil(1_500) { shown("Fake Room") }
    }

    @Test fun aKnownSpeakerThatDoesNotAnswerIsNotListed() {
        fake.close()
        openPicker()
        compose.waitUntil(8_000) { !shown("Looking for speakers and TVs…") }
        compose.onNodeWithText("Fake Room").assertDoesNotExist()
    }
}
