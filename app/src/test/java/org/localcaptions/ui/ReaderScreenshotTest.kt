package org.localcaptions.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.AppPreferences
import org.localcaptions.core.ThemeMode
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class ReaderScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun light() = capture(ThemeMode.LIGHT, "light")
    @Test fun dark() = capture(ThemeMode.DARK, "dark")

    private fun capture(theme: ThemeMode, name: String) {
        val lines = listOf(
            "Анна" to "Давайте встретимся завтра утром, пока ещё не жарко.",
            "Борис" to "Хорошая идея, я принесу кофе и свежий хлеб.",
            "Вера" to "А я возьму с собой всё, что нужно для прогулки.",
            "Глеб" to "Тогда увидимся около входа в парк в десять часов.",
            "Я" to "Отлично, договорились. Буду ждать вас там.",
            null to "Послышался шум за окном.",
            "Анна" to "Кстати, не забудьте взять воду.",
            "Борис" to "Конечно, до завтра!",
        )
        val captions = lines.mapIndexed { index, (speaker, text) ->
            val start = index * 3000L + if (index >= 6) 6000L else 0L
            UiCaption(id = "$index", speakerId = speaker, speakerName = speaker.orEmpty(), text = text,
                startMs = start, endMs = start + 2500, isSelf = speaker == "Я")
        }
        compose.setContent {
            CaptionsApp(AppUiState(listening = true, captions = captions,
                preferences = AppPreferences(theme = theme, textSizeSp = 26)), AppActions())
        }
        // Compose captureToImage waits for a window redraw callback that Robolectric does not deliver.
        val bitmap = compose.runOnIdle {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                view.draw(Canvas(it))
            }
        }
        val directory = File("build/reader-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }
}
