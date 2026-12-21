package org.localcaptions.audio

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.*
import org.localcaptions.ml.ModelRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Policy regressions exercise the real session store/alignment; no mocked inference or claims about model quality. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptionPipelineTest {
    @Test fun explicitGapKeepsTheWholeNewUtterance() {
        val first = CaptionPipeline.Input(AudioChunk("a", 0, 16000, FloatArray(800)), gap = true)
        val second = CaptionPipeline.Input(AudioChunk("a", 800, 16000, FloatArray(800)))
        val queue = kotlinx.coroutines.channels.Channel<CaptionPipeline.Input>(2)
        queue.trySend(second)
        assertSame(first.chunk, first.resume(queue, null) {})
        assertSame(second, queue.tryReceive().getOrNull())
    }

    @Test fun overflowResetsOnceThenAcceptsContiguousAudio() {
        fun input(i: Int) = CaptionPipeline.Input(AudioChunk("test", i * 800L, 16000, FloatArray(800)))
        val queue = kotlinx.coroutines.channels.Channel<CaptionPipeline.Input>(2,
            kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
        repeat(3) { queue.trySend(input(it)) }
        var resets = 0
        val latest = queue.tryReceive().getOrThrow().resume(queue, 0L) { resets++ }
        assertEquals(1600L, latest.startSample)
        queue.trySend(input(3)); queue.trySend(input(4))
        val next = queue.tryReceive().getOrThrow().resume(queue, 2400L) { resets++ }
        assertEquals(2400L, next.startSample)
        assertEquals(1, resets)
    }

    private val pipeline = CaptionPipeline(ModelRepository(RuntimeEnvironment.getApplication()))
    private fun updateContacts(contacts: List<Contact>, profiles: List<VoiceProfile> = emptyList()) =
        kotlinx.coroutines.runBlocking { pipeline.updateContacts(contacts, profiles) }

    @Test fun newlySavedProfileResetsAutomaticEvidenceInTheSameSession() {
        val owner = Contact.self(); updateContacts(listOf(owner))
        val vector = floatArrayOf(1f, 0f)
        val profile = VoiceProfile(contactId = owner.id, modelId = "cam", modelVersion = "1", embedding = vector, quality = ProfileQuality(2000))
        @Suppress("UNCHECKED_CAST") val matchers = field("matchers") as MutableMap<String, ContactMatcher>
        matchers["live"] = ContactMatcher(); pipeline.store.bindAutomatic("live", "old")
        pipeline.bind("manual", owner.id)
        updateContacts(listOf(owner), listOf(profile))
        assertNull(pipeline.store.binding("live")); assertEquals(owner.id, pipeline.store.binding("manual")?.contactId)
        assertTrue(matchers.isEmpty()); assertEquals(listOf(profile), field("profiles"))
        matchers["live"] = ContactMatcher()
        updateContacts(listOf(owner.copy(type=ContactType.EXCLUDED)), listOf(profile))
        assertTrue("Display muting must not restart recognition", matchers.containsKey("live"))
    }
    @After fun close() { pipeline.close() }

    @Test fun promotionRelabelsEarlierFinalCaptionsEvenForMutedContactsOnThisSlotOnly() {
        val owner = Contact.self().copy(type=ContactType.EXCLUDED); updateContacts(listOf(owner))
        activity().add(SpeakerActivity("a",0,4000)); activity().add(SpeakerActivity("b",4000,6000))
        call("recordLiteVoiceEvidence", "a", SpeechSpan(0,4000)); call("recordLiteVoiceEvidence", "b", SpeechSpan(4000,6000))
        accept(AsrResult("old",0,2000,"Одна",isFinal=true)); accept(AsrResult("other",4000,6000,"Другая",isFinal=true))
        call("confirmLite", "a", owner.id, SpeechSpan(2000,4000)); call("realign")
        val lines = pipeline.visibleCaptions(); assertEquals(owner.id, lines.first().contactId)
        assertFalse(lines.first().uncertain); assertNull(lines.last().contactId)
    }

    @Test fun matchLogHasOnlyDecisionMetricsAndAProcessLocalIdHash() {
        val d = MatchDecision("candidate", "private-contact-id", .72f, .35f, .60f, 1600)
        val line = MatchLog.line("LITE", d)
        assertTrue(line.matches(Regex("mode=LITE decision=candidate best=[0-9a-f]{12} score=0.72 runner=0.35 threshold=0.6 speechMs=1600")))
        assertEquals(line, MatchLog.line("LITE", d))
    }

    @Test fun delayedOverlapKeepsMutedTextWithoutChangingConfirmedAuthor() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        activity().add(SpeakerActivity("speaker-a", 0, 3000, score = .95f))
        accept(AsrResult("utterance", 0, 3000, "Ответ собеседника", isFinal = true))
        pipeline.bind("speaker-a", excluded.id)
        assertEquals(excluded.id, pipeline.visibleCaptions().single().contactId)

        activity().add(SpeakerActivity("speaker-b", 1500, 2000, score = .9f, overlap = true))
        call("realign")
        val restored = pipeline.visibleCaptions().single()
        assertEquals("Ответ собеседника", restored.text)
        assertEquals("speaker-a", restored.speakerId)
        assertTrue(restored.overlap)
        assertTrue(restored.uncertain)
    }

    @Test fun lateCompetingLiteEvidenceRemovesAnonymousColour() {
        activity().add(SpeakerActivity("lite-a", 0, 2000))
        call("recordLiteVoiceEvidence", "lite-a", SpeechSpan(0, 2000))
        accept(AsrResult("utterance", 0, 2000, "Текст", isFinal = true))
        assertEquals("lite-a", pipeline.visibleCaptions().single().speakerId)
        activity().add(SpeakerActivity("lite-b", 1000, 2000))
        call("recordLiteVoiceEvidence", "lite-b", SpeechSpan(1000, 2000))
        call("realign")
        assertNull(pipeline.visibleCaptions().single().speakerId)
    }

    @Test fun textOnlyDoesNotDelayUnknownSpeechForAnImpossibleIdentityDecision() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        set("active", true)
        accept(AsrResult("now", 0, 1000, "Не задерживайте этот текст", isFinal = true))
        assertEquals("Не задерживайте этот текст", pipeline.visibleCaptions().single().text)
    }

    @Test fun anUnknownSimilarVoiceCannotInheritEarlierExcludedAutomaticBinding() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        // Even if clustering keeps the same speaker ID, only the first interval has accepted identity evidence.
        activity().add(SpeakerActivity("lite-id", 0, 4000, score = .95f))
        call("recordLiteVoiceEvidence", "lite-id", SpeechSpan(0, 2000))
        call("recordLiteAutoEvidence", "lite-id", excluded.id, SpeechSpan(0, 2000))
        accept(AsrResult("excluded", 0, 2000, "Скрытая собственная речь", isFinal = true))
        // A historical span alone cannot hide an edge. Live confirmation realigns after binding.
        assertTrue(pipeline.visibleCaptions().single().uncertain)
        pipeline.store.bindAutomatic("lite-id", excluded.id)
        call("realign")
        assertEquals(excluded.id, pipeline.visibleCaptions().single().contactId)

        accept(AsrResult("unknown", 2000, 4000, "Важный ответ другого человека", isFinal = true))
        val visible = pipeline.visibleCaptions().last()
        assertEquals("Важный ответ другого человека", visible.text)
        assertTrue(visible.uncertain)
        assertNull(visible.contactId)

        pipeline.store.revokeAutomatic("lite-id")
        call("realign")
        assertEquals(listOf("Скрытая собственная речь", "Важный ответ другого человека"), pipeline.visibleCaptions().map { it.text })
        assertEquals(excluded.id, pipeline.store.allCaptions().first { it.id == "excluded" }.contactId)
    }

    @Test fun weakFullActivityNeverHidesAutomaticallyExcludedSpeech() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        activity().add(SpeakerActivity("full-id", 0, 3000, score = .51f))
        call("recordFullAutoEvidence", "full-id", excluded.id, SpeechSpan(0, 3000))
        pipeline.store.bindAutomatic("full-id", excluded.id)
        accept(AsrResult("weak-full", 0, 3000, "Этот ответ нельзя скрывать", isFinal = true))
        val visible = pipeline.visibleCaptions().single()
        assertTrue(visible.uncertain)
        assertEquals("Этот ответ нельзя скрывать", visible.text)
    }

    @Test fun fullMismatchRevokesFutureIdentityWhileKeepingEarlierConfirmedContact() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        activity().add(SpeakerActivity("full-id", 0, 2000, score = .95f))
        call("recordFullAutoEvidence", "full-id", excluded.id, SpeechSpan(0, 2000))
        pipeline.store.bindAutomatic("full-id", excluded.id)
        accept(AsrResult("known", 0, 2000, "Скрытая собственная речь", isFinal = true))
        assertEquals(excluded.id, pipeline.visibleCaptions().single().contactId)

        call("revokeFullAutomatic", "full-id", 2000L)
        activity().add(SpeakerActivity("full-id", 2000, 4000, score = .95f))
        accept(AsrResult("unknown-full", 2000, 4000, "Ответ неизвестного человека", isFinal = true))
        assertEquals(listOf("Скрытая собственная речь", "Ответ неизвестного человека"), pipeline.visibleCaptions().map { it.text })
        assertEquals(excluded.id, pipeline.store.allCaptions().first { it.id == "known" }.contactId)
    }

    @Test fun expiredFullIdentityCannotHideFutureSpeech() {
        val excluded = Contact(name = "Мой голос", type = ContactType.EXCLUDED)
        updateContacts(listOf(excluded))
        call("recordFullAutoEvidence", "full-id", excluded.id, SpeechSpan(0, 2000))
        pipeline.store.bindAutomatic("full-id", excluded.id)
        activity().add(SpeakerActivity("full-id", 20000, 22000, score = .95f))
        accept(AsrResult("expired-identity", 20000, 22000, "Голос нужно проверить заново", isFinal = true))
        assertEquals("Голос нужно проверить заново", pipeline.visibleCaptions().single().text)
        assertTrue(pipeline.visibleCaptions().single().uncertain)
    }

    @Test fun aCompetingSpeakerSplitsCleanEnrollmentEvidence() {
        activity().add(SpeakerActivity("target", 0, 25_000, score = .95f))
        activity().add(SpeakerActivity("interruption", 10_000, 11_000, score = .95f))
        @Suppress("UNCHECKED_CAST")
        val runs = call("cleanFullRuns", "target", 0L, .8f) as List<SpeechSpan>
        assertEquals(listOf(SpeechSpan(0, 10_000), SpeechSpan(11_000, 25_000)), runs)
        assertTrue(runs.none { it.endMs - it.startMs >= 20_000 })
    }

    @Test fun missingPcmCannotBeSplicedIntoAProfile() {
        set("sessionId", "session")
        @Suppress("UNCHECKED_CAST")
        val audio = field("recentAudio") as ArrayDeque<AudioChunk>
        audio.add(AudioChunk("session", 0, 16000, FloatArray(16000)))
        audio.add(AudioChunk("session", 32000, 16000, FloatArray(16000)))
        assertNull(call("samples", 0L, 3000L))
    }

    private fun liteMemory() = field("liteMemory") as LiteVoiceMemory
    private fun voiceEvidence() = LiteWindow.Decision.Evidence(SpeechSpan(0, 2000),
        floatArrayOf(1f, 0f), 2000, null, strict = true, clean = true)

    @Test fun restartingSpeakerModeClearsLiteMemory() {
        liteMemory().resolve(voiceEvidence(), { false }) { "old" }
        call("configureSpeaker", SpeakerMode.TEXT_ONLY)
        assertEquals("new", liteMemory().resolve(voiceEvidence(), { false }) { "new" })
    }

    @Test fun longSilenceDeactivatesButDoesNotForgetVoice() {
        liteMemory().resolve(voiceEvidence(), { false }) { "speaker-a" }
        set("lastLiteEvidenceMs", 500L)
        call("processLite", AudioChunk("session", 16000, 16000, FloatArray(1600)))
        assertEquals("speaker-a", liteMemory().id)
        call("processLite", AudioChunk("session", 320000, 16000, FloatArray(1600)))
        assertNull(liteMemory().id)
        assertEquals("speaker-a", liteMemory().resolve(voiceEvidence(), { false }) { "new" })
    }

    @Suppress("UNCHECKED_CAST")
    private fun activity() = field("activities") as MutableList<SpeakerActivity>
    private fun accept(result: AsrResult) { call("acceptResult", result) }
    private val implementation = listOf(CaptionPipeline::class.java, LiveCaptionSession::class.java)
    private fun member(name: String) = implementation.flatMap { it.declaredFields.toList() }.single { it.name == name }.apply { isAccessible = true }
    private fun field(name: String): Any? = member(name).get(pipeline)
    private fun set(name: String, value: Any) = member(name).set(pipeline, value)
    private fun call(name: String, vararg args: Any): Any? = implementation.flatMap { it.declaredMethods.toList() }
        .single { it.name == name && it.parameterCount == args.size }.let { it.isAccessible = true; it.invoke(pipeline, *args) }
}
