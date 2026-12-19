package org.localcaptions.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.VoiceModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceModelPreferenceTest {
    @Test fun remembersModelAndRestoresOnlyItsOwnCalibration() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val repo = PreferenceRepository(app)
        assertEquals(VoiceModel.CAM, repo.preferences.first().g2VoiceModel)
        repo.update { it.copy(wearerContactId = "a", wearerProfileId = "g2:cam", wearerRmsDb = -18f) }
        repo.selectG2Model(VoiceModel.B3)
        val fresh = PreferenceRepository(app).preferences.first()
        assertEquals(VoiceModel.B3, fresh.voiceModel(true))
        assertEquals(VoiceModel.CAM, fresh.voiceModel(false))
        assertNull(fresh.wearerProfileId)
        assertNull(fresh.wearerRmsDb)
        repo.update { it.copy(wearerContactId = "b", wearerProfileId = "g2:b3", wearerRmsDb = -23f) }
        repo.selectG2Model(VoiceModel.CAM)
        assertEquals("g2:cam", repo.preferences.first().wearerProfileId)
        assertEquals(-18f, repo.preferences.first().wearerRmsDb)
        repo.forgetWearer("b")
        assertEquals("a", repo.preferences.first().wearerContactId)
        repo.selectG2Model(VoiceModel.B3)
        assertNull(repo.preferences.first().wearerContactId)
        assertNull(repo.preferences.first().wearerProfileId)
    }
}
