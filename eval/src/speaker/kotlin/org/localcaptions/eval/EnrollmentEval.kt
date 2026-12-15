package org.localcaptions.eval

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem
import kotlin.math.abs
import org.localcaptions.core.*

internal fun evaluateEnrollment(dir: File, extract: (FloatArray) -> FloatArray) {
    fun read(file: File, max: Int): FloatArray {
        val bytes = AudioSystem.getAudioInputStream(file).use { it.readAllBytes() }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(minOf(b.remaining(), max)) { b.get()/32768f }
    }
    fun profile(id: String, x: FloatArray) = VoiceProfile(contactId=id, modelId="cam", modelVersion="1",
        embedding=extract(x), quality=ProfileQuality(x.size/16L))
    val groups = dir.listFiles()!!.sortedBy { it.name }.groupBy { it.name.substringBefore('-') }
    val sets = groups.mapValues { (id, files) ->
        val pcm = files.take(10).map { read(it, 80_000) }
        val old = pcm.take(6).map { profile(id,it) }; val prior = consistentTakes(old)
        pcm.forEach(::normalizeTake); val clean = pcm.map { profile(id,it) }; val keep = consistentTakes(clean)
        val views = enrollmentViews(clean,pcm,keep,extract)
        val retained = views.fold(emptyList<VoiceProfile>()) { acc, p -> retainedProfiles(acc,p) }
        listOf(listOf(averageTake(prior.map(old::get))), listOf(views.first()), retained)
    }
    for (split in listOf(10..17,18..37)) {
        data class Trial(val target: Boolean, val scores: List<Float>)
        val trials = buildList {
            for ((id,files) in groups) for (i in split) {
                val pcm = read(files[i], 32_000)
                // Unseen room response, not the enrollment RIR. Alternate near/distant queries.
                val query = profile(id, if (i%2 == 0) pcm else FloatArray(pcm.size) { j ->
                    .3f*pcm[j]+.14f*(pcm.getOrNull(j-571) ?: 0f)+.09f*(pcm.getOrNull(j-1389) ?: 0f) })
                for ((other,variants) in sets) add(Trial(other == id, variants.map { ps -> ps.maxOf { it.similarity(query)!!.toFloat() } }))
            }
        }
        for (k in 0..2) {
            val pos = trials.filter { it.target }.map { it.scores[k] }; val neg = trials.filterNot { it.target }.map { it.scores[k] }
            fun rates(t: Float) = (100.0*pos.count { it < t }/pos.size) to (100.0*neg.count { it >= t }/neg.size)
            val eer = (pos+neg).map(::rates).minBy { abs(it.first-it.second) }
            println("ENROLL split=$split variant=$k n=${pos.size}/${neg.size} EER=${(eer.first+eer.second)/2} FRR/FAR@.76=${rates(.76f)} @.60=${rates(.60f)} @.55=${rates(.55f)}")
        }
    }
}
