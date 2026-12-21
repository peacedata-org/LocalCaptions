package org.localcaptions.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import org.localcaptions.core.AppPreferences
import org.localcaptions.core.VoiceModel
import org.localcaptions.core.SpeakerMode
import org.localcaptions.core.ThemeMode
import org.localcaptions.core.Retention

private val Context.captionPreferences by preferencesDataStore("settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() })

class PreferenceRepository(context: Context) {
    private val store = context.applicationContext.captionPreferences
    val preferences: Flow<AppPreferences> = store.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map(::decode)

    // Change only the selector: the other model's wearer and calibration must survive a round trip.
    suspend fun selectG2Model(model: VoiceModel) {
        store.edit { it[G2_MODEL] = model.id }
    }

    suspend fun forgetWearer(id: String) {
        store.edit { values ->
            for (keys in wearerKeys.values) if (values[keys.contact] == id) {
                values.remove(keys.contact); values.remove(keys.rms); values.remove(keys.profile)
            }
        }
    }

    suspend fun update(transform: (AppPreferences) -> AppPreferences) {
        store.edit { values ->
            val next = transform(decode(values))
            values[ONBOARDED] = next.onboardingComplete
            values[MODE] = next.speakerMode.name
            values[AUTO_FULL] = next.autoFull
            values[FULL_RESULTS] = next.fullRealtimeResults
            values[SIZE] = next.textSizeSp.coerceIn(18, 42)
            values[THEME] = next.theme.name
            values[AUTO] = next.automaticRecognition
            values[SCREEN] = next.keepScreenOn
            values[BUILT_IN] = next.preferBuiltInInput
            values[G2] = next.g2Enabled
            values[SUMMARIES] = next.saveSummaries
            values[TEXT_RETENTION] = next.textRetention.name
            values[VOICE_RETENTION] = next.voiceRetention.name
            values[BLUETOOTH] = next.bluetoothInputAccepted
            values[ASR] = next.asrModel
            val inputId = next.preferredInputId
            if (inputId == null) values.remove(INPUT) else values[INPUT] = inputId
            val keys = wearerKeys.getValue(next.g2VoiceModel)
            val rms = next.wearerRmsDb
            if (rms == null) values.remove(keys.rms) else values[keys.rms] = rms
            val profileId = next.wearerProfileId
            if (profileId == null) values.remove(keys.profile) else values[keys.profile] = profileId
            val wearerId = next.wearerContactId
            if (wearerId == null) values.remove(keys.contact) else values[keys.contact] = wearerId
        }
    }

    private fun decode(p: Preferences): AppPreferences {
        val model = VoiceModel.entries.firstOrNull { it.id == p[G2_MODEL] } ?: VoiceModel.CAM
        return decode(p, model, wearerKeys.getValue(model))
    }

    private fun decode(p: Preferences, model: VoiceModel, keys: WearerKeys) = AppPreferences(
        g2VoiceModel = model,
        onboardingComplete = p[ONBOARDED] ?: false,
        speakerMode = p[MODE]?.let { runCatching { SpeakerMode.valueOf(it) }.getOrNull() } ?: SpeakerMode.LITE,
        textSizeSp = (p[SIZE] ?: 26).coerceIn(18, 42),
        theme = p[THEME]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
        automaticRecognition = p[AUTO] ?: true,
        keepScreenOn = p[SCREEN] ?: true,
        preferredInputId = p[INPUT],
        asrModel = p[ASR] ?: AppPreferences().asrModel,
        preferBuiltInInput = p[BUILT_IN] ?: true,
        g2Enabled = p[G2] ?: false,
        saveSummaries = p[SUMMARIES] ?: true,
        textRetention = Retention.entries.find { it.name == p[TEXT_RETENTION] } ?: Retention.WEEK,
        voiceRetention = Retention.entries.find { it.name == p[VOICE_RETENTION] } ?: Retention.WEEK,
        bluetoothInputAccepted = p[BLUETOOTH] ?: false,
        autoFull = p[AUTO_FULL] ?: true,
        fullRealtimeResults = p[FULL_RESULTS] ?: emptySet(),
        wearerContactId = p[keys.contact],
        wearerRmsDb = p[keys.rms],
        wearerProfileId = p[keys.profile],
    )

    private companion object {
        val ONBOARDED = booleanPreferencesKey("onboarding_complete")
        val MODE = stringPreferencesKey("speaker_mode")
        val AUTO_FULL = booleanPreferencesKey("auto_full")
        val FULL_RESULTS = stringSetPreferencesKey("full_realtime_results")
        val SIZE = intPreferencesKey("text_size_sp")
        val THEME = stringPreferencesKey("theme")
        val AUTO = booleanPreferencesKey("automatic_recognition")
        val SCREEN = booleanPreferencesKey("keep_screen_on")
        val INPUT = intPreferencesKey("input_id")
        val ASR = stringPreferencesKey("asr_model")
        val BUILT_IN = booleanPreferencesKey("prefer_built_in_input")
        val TEXT_RETENTION = stringPreferencesKey("text_retention")
        val VOICE_RETENTION = stringPreferencesKey("voice_retention")
        val G2 = booleanPreferencesKey("even_g2")
        val SUMMARIES = booleanPreferencesKey("save_summaries")
        val BLUETOOTH = booleanPreferencesKey("bluetooth_input_accepted")
        val G2_MODEL = stringPreferencesKey("g2_voice_model")
        val wearerKeys = VoiceModel.entries.associateWith { WearerKeys(if (it == VoiceModel.CAM) "" else "_redimnet2_b3") }
    }

    private class WearerKeys(suffix: String) {
        val contact = stringPreferencesKey("wearer_contact_id$suffix")
        val rms = floatPreferencesKey("wearer_rms_db$suffix")
        val profile = stringPreferencesKey("g2_calibration_profile_id$suffix")
    }
}
