package org.localcaptions

import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class G2DeviceObserverTest {
    private val app = RuntimeEnvironment.getApplication()
    private val scope = MainScope()
    private val events = mutableListOf<String>()
    private val observer = G2DeviceObserver(app) { events.add(it) }
    private val main = shadowOf(Looper.getMainLooper())

    @After fun cleanup() {
        observer.stop(requested = false)
        scope.cancel()
    }

    @Test fun stickyStartAndTaskRemovalDoNotRepeatUnchangedState() {
        observer.start(scope, stickyRestart = true)
        observer.taskRemoved()
        main.idleFor(Duration.ofSeconds(31))
        observer.stop(requested = false)
        assertEquals(4, events.size)
        assertEquals("G2 service start stickyRestart=true", events.first())
        assertTrue(events[1].matches(Regex("G2 device" + listOf("screenOn", "locked", "doze",
            "backgroundRestricted", "powerSave", "batteryExempt").joinToString("") { " $it=(true|false|unknown)" })))
        assertEquals("G2 service taskRemoved", events[2])
        assertEquals("G2 service stop requested=false", events.last())
    }

    @Test fun onlyChangesAreReportedAndStopDetachesBothSources() {
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        fun change(enabled: Boolean) {
            power.setIsPowerSaveMode(enabled)
            app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).putExtra("ignored", "unused"))
            main.idle()
        }
        power.setIsPowerSaveMode(false)
        observer.start(scope, stickyRestart = false)
        change(true)
        change(true)
        assertEquals(3, events.size)
        assertTrue(events.last().contains(" powerSave=true "))
        observer.stop(requested = true)
        change(false)
        main.idleFor(Duration.ofSeconds(31))
        assertEquals(4, events.size)
        assertEquals("G2 service stop requested=true", events.last())
    }
}
