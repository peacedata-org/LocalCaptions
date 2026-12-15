package org.localcaptions.audio

import android.util.Log
import java.security.MessageDigest
import java.util.UUID
import org.localcaptions.BuildConfig
import org.localcaptions.core.MatchDecision

/** No stable person identifier across processes; no audio, text, contact names or embeddings. */
internal object MatchLog {
    private val salt by lazy { UUID.randomUUID().toString() }
    private fun sink(mode: String): ((MatchDecision) -> Unit)? = if (!BuildConfig.DEBUG) null else { decision ->
        Log.d("PS-Match", line(mode, decision))
    }
    val lite = sink("LITE")
    val full = sink("FULL")
    val veto: ((MatchDecision) -> Unit)? = if (!BuildConfig.DEBUG) null else { d -> Log.d("PS-Match", "gate=veto " + line("LITE", d)) }
    private fun hash(id: String?) = id?.let { MessageDigest.getInstance("SHA-256").digest((salt + it).toByteArray())
        .take(6).joinToString("") { byte -> "%02x".format(byte) } } ?: "-"
    internal fun line(mode: String, d: MatchDecision): String {
        return "mode=$mode decision=${d.outcome} best=${hash(d.bestId)} score=${d.score ?: "-"} runner=${d.runnerUp ?: "-"} threshold=${d.threshold} speechMs=${d.speechMs}"
    }
    fun slot(outcome: String, ms: Long?, track: String? = null, contact: String? = null) {
        if (BuildConfig.DEBUG) Log.d("PS-Match", "mode=LITE decision=$outcome track=${hash(track)} contact=${hash(contact)} speechMs=${ms ?: "-"}")
    }
}
