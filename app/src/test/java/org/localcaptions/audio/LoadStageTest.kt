package org.localcaptions.audio

import org.junit.Assert.*
import org.junit.Test

class LoadStageTest {
    // Cold start with saved g2Enabled: preparation leaves STARTING; waiting for or
    // connecting the glasses must hide the loader (CaptionsApp shows it while loading != null).
    @Test fun glassesSessionClearsOnlyStartupStage() {
        assertNull(LoadStage.STARTING.settled())
        assertNull((null as LoadStage?).settled())
        for (stage in LoadStage.entries - LoadStage.STARTING) assertEquals(stage, stage.settled())
    }
}
