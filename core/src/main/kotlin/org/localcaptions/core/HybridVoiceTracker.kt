package org.localcaptions.core

import java.util.BitSet
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Multi-scale Track-First + Direct Hybrid HMM speaker tracker with causal wearer suppression.
 *
 * - 2.0 s purity-gated windows build same-mic session tracks (zero channel mismatch) and verify
 *   them against frozen contact profiles using pooled similarity, segment agreement, and a live
 *   in-session impostor cohort.
 * - 1.0 s fast windows (500 ms hop) drive a causal fixed-lag HMM over {contacts, stranger} with
 *   SPRT early-commit when forward posterior is already decisive, eliminating 2 s boundary smear.
 * - In glasses mode, a parallel 2-state wearer HMM fuses close-talk energy proximity with
 *   wearer-vs-guest track similarity so wearer captions can be hidden cleanly.
 */
internal class HybridVoiceTracker(private val tuning: NameTracking) : VoiceTracker {
    override val settleMs: Long get() = SETTLE_MS

    private class Step(val filtered: DoubleArray, val evidence: DoubleArray)
    private class Label(val name: String?, val leaning: String?)
    private class WStep(val filtered: DoubleArray, val evidence: DoubleArray)

    private class Track(
        val vecs: ArrayDeque<FloatArray>,
        val times: ArrayDeque<Long>,
        var cent: FloatArray,
        val rmsDbs: ArrayDeque<Double>,
        var hits: Int = 1,
        var bound: Int = -1,
        var isWearer: Boolean = false,
        /** Belongs to this voice for the session, even while it is mistaken for the wearer's. */
        var number: Int? = null,
    ) {
        val guestNum get() = number.takeUnless { isWearer }
    }

    private val audio2s = FloatArray(WINDOW_2S)
    private var filled = 0
    private var sinceReading = 0
    private var hopCount = 0
    private var people = emptyList<String>()
    private var ownerIdx = -1
    private var contactCentroids = emptyList<FloatArray>()
    private var prev2sVec: FloatArray? = null
    private var prev2sCentre = -100L

    private val tracks = mutableListOf<Track>()
    private val open = ArrayDeque<Step>()
    private val labels = ArrayDeque<Label>()
    private var firstLabel = 0L
    private var last: DoubleArray? = null

    private val guestLabels = ArrayDeque<Int?>()
    private var guestFirstLabel = 0L
    /** Never reused: the reader may have given «Собеседник 1» a name. */
    private var nextGuest = 1
    private var currentGuestTrack: Track? = null
    private var pendingGuestTrack: Track? = null
    private var pendingGuestStreak = 0
    private var afterPause = true

    private val wOpen = ArrayDeque<WStep>()
    /** Every decided 100 ms step of the session: old captions are filtered again on each redraw. */
    private val wDecided = BitSet()
    private val wSpoke = BitSet()
    private var wNext = 0
    private var wLast: DoubleArray? = null
    private val wHints = mutableMapOf<Long, Double>()
    private var wearerMismatchFlag = false
    private var endMs = 0L

    @Synchronized override fun clear() {
        contactsChanged()
        audio2s.fill(0f); filled = 0; sinceReading = 0; hopCount = 0
        prev2sVec = null; prev2sCentre = -100L
        tracks.clear()
        currentGuestTrack = null; pendingGuestTrack = null; pendingGuestStreak = 0; afterPause = true
        wLast = null; wHints.clear()
        wearerMismatchFlag = false
        endMs = 0L
    }

    /** The same people keep talking: their voices and guest numbers stay, only the names are decided anew. */
    @Synchronized override fun contactsChanged() {
        people = emptyList(); ownerIdx = -1; contactCentroids = emptyList()
        tracks.forEach { it.bound = -1 }
        open.clear(); labels.clear(); firstLabel = 0L; last = null
        guestLabels.clear(); guestFirstLabel = 0L
        // What the wearer already said stays hidden.
        while (wOpen.isNotEmpty()) decideWearer()
    }

    @Synchronized override fun wearerMismatch(): Boolean = wearerMismatchFlag

    @Synchronized override fun offerWearerHint(timeMs: Long, logOdds: Double) {
        if (!tuning.glassesMode || !logOdds.isFinite()) return
        val step = (timeMs / STEP_MS).coerceAtLeast(0L)
        wHints[step] = ((wHints[step] ?: 0.0) + logOdds).coerceIn(-6.0, 6.0)
        if (wHints.size > 1200) {
            val cutoff = step - 600
            wHints.keys.removeAll { it < cutoff }
        }
    }

    override fun accept(
        chunk: AudioChunk,
        contacts: List<String>,
        profiles: Map<String, List<FloatArray>>,
        ownerId: String?,
        extract: (FloatArray) -> FloatArray?,
    ): Boolean {
        val reset = synchronized(this) {
            val gap = chunk.startMs != endMs
            val need = gap || contacts != people
            if (need) {
                val keepHints = endMs == 0L && chunk.startMs == 0L
                val savedHints = if (keepHints) wHints.toMap() else emptyMap()
                if (gap) clear() else contactsChanged()
                if (chunk.startMs / STEP_MS < wNext) { wDecided.clear(); wSpoke.clear() } // the clock restarted
                if (keepHints) wHints.putAll(savedHints)
                people = contacts
                ownerIdx = ownerId?.let { contacts.indexOf(it) } ?: -1
                contactCentroids = contacts.map { id -> meanNorm(profiles[id].orEmpty()) }
            }
            endMs = chunk.endMs
            need
        }
        if (contacts.isEmpty() && !tuning.glassesMode) return reset
        var changed = false
        var offset = 0
        while (offset < chunk.pcm.size) {
            val n = minOf(chunk.pcm.size - offset, HOP - sinceReading)
            audio2s.copyInto(audio2s, 0, n, WINDOW_2S)
            chunk.pcm.copyInto(audio2s, WINDOW_2S - n, offset, offset + n)
            offset += n; filled += n; sinceReading += n
            if (sinceReading < HOP) continue
            sinceReading = 0
            hopCount++
            if (filled < WINDOW_1S) continue

            val win1 = audio2s.copyOfRange(WINDOW_2S - WINDOW_1S, WINDOW_2S)
            val rms1 = rms(win1)
            val rms1Db = 20.0 * log10(rms1 + 1e-8)
            val audible1 = rms1 >= MIN_RMS
            if (!audible1) synchronized(this) { afterPause = true }

            val promotedGuests = synchronized(this) { tracks.count { it.guestNum != null } }
            val runLong = filled >= WINDOW_2S && (promotedGuests < 2 || hopCount % 2 == 0)
            val vec2: FloatArray?
            val rms2Db: Double
            if (runLong) {
                val win2 = audio2s.copyOf()
                val r2 = rms(win2)
                rms2Db = 20.0 * log10(r2 + 1e-8)
                vec2 = if (r2 >= MIN_RMS) extract(win2)?.let(::normalizeEmbedding) else null
            } else {
                vec2 = null; rms2Db = -80.0
            }
            val vec1 = if (audible1) extract(win1)?.let(::normalizeEmbedding) else null

            val endNowMs = chunk.startMs + offset / 16
            val centre1 = (endNowMs - WINDOW_1S / 32) / STEP_MS
            val centre2 = (endNowMs - WINDOW_2S / 32) / STEP_MS
            advance(centre1, centre2, vec1, rms1Db, vec2, rms2Db, profiles)
            changed = true
        }
        return changed
    }

    @Synchronized private fun advance(
        centre1: Long,
        centre2: Long,
        vec1: FloatArray?,
        rms1Db: Double,
        vec2: FloatArray?,
        rms2Db: Double,
        profiles: Map<String, List<FloatArray>>,
    ) {
        if (vec2 != null) updateTracks(centre2, vec2, rms2Db, profiles)

        val scores: FloatArray?
        val wLlr: Double
        if (vec1 != null) {
            val k = people.size
            val direct = FloatArray(k) { i ->
                profiles[people[i]].orEmpty().maxOfOrNull { cosine(it, vec1) }?.toFloat() ?: -1f
            }
            val trScores = FloatArray(k) { -1f }
            var otherTrMax = -1f
            var wTrMax = -1f
            var gTrMax = -1f
            for (tr in tracks) {
                if (tr.vecs.size < 2) continue
                val s = cosine(vec1, tr.cent).toFloat()
                if (tr.isWearer) {
                    if (s > wTrMax) wTrMax = s
                } else {
                    if (s > gTrMax) gTrMax = s
                    if (tr.bound in 0 until k) {
                        if (s > trScores[tr.bound]) trScores[tr.bound] = s
                    } else if (s > otherTrMax) {
                        otherTrMax = s
                    }
                }
            }
            val eff = direct.copyOf()
            for (ci in 0 until k) {
                if (trScores[ci] > 0f && direct[ci] >= tuning.directVeto) {
                    var comp = otherTrMax
                    for (cj in 0 until k) if (cj != ci && trScores[cj] > comp) comp = trScores[cj]
                    if (trScores[ci] >= comp + 0.06f) {
                        val blended = (1f - TRACK_WEIGHT) * direct[ci] + TRACK_WEIGHT * trScores[ci]
                        if (blended > eff[ci]) eff[ci] = blended
                    }
                }
            }
            scores = eff
            val (_, wRmsMid) = adaptiveWearerThresholds()
            val cal = tuning.wearerCalibration
            if (cal != null && cal.embedding.size == vec1.size) {
                val calSim = cosine(vec1, cal.embedding).toFloat()
                if (calSim > wTrMax) wTrMax = calSim
            }
            wLlr = if (tuning.glassesMode) {
                val eEv = ((rms1Db - wRmsMid) * 0.35).coerceIn(-3.0, 3.0)
                val vEv = if (wTrMax > -0.5f) {
                    ((wTrMax - maxOf(0.32f, gTrMax)) * 12.0).coerceIn(-4.0, 4.0)
                } else 0.0
                eEv + vEv
            } else 0.0
        } else {
            scores = null
            wLlr = 0.0
        }

        val activeGuest = if (vec1 != null && rms1Db >= GUEST_SPEECH_FLOOR_DB) resolveGuest(vec1, rms1Db) else null

        val gap = if (labels.isEmpty() && open.isEmpty() && guestLabels.isEmpty()) WINDOW_1S / 32 / STEP_MS.toInt()
        else HOP / 16 / STEP_MS.toInt() - 1
        if (labels.isEmpty() && open.isEmpty() && guestLabels.isEmpty()) {
            firstLabel = centre1 - gap
            wNext = firstLabel.toInt()
            guestFirstLabel = firstLabel
        }
        val startStep = centre1 - gap
        repeat(gap) { i ->
            if (people.isNotEmpty()) push(null)
            if (tuning.glassesMode) pushWearer(wHints.remove(startStep + i) ?: 0.0)
            pushGuest(activeGuest)
        }
        if (people.isNotEmpty()) {
            push(scores)
            while (open.size > LAG) decide()
        }
        if (tuning.glassesMode) {
            pushWearer(wLlr + (wHints.remove(centre1) ?: 0.0))
            while (wOpen.size > W_LAG) decideWearer()
        }
        pushGuest(activeGuest)
    }

    private fun pushGuest(num: Int?) {
        guestLabels.addLast(num)
        if (guestLabels.size > 600) { guestLabels.removeFirst(); guestFirstLabel++ }
    }

    private fun resolveGuest(vec: FloatArray, rms1Db: Double): Int? {
        val promoted = tracks.filter { !it.isWearer && it.guestNum != null }
        if (promoted.isEmpty()) return null
        val (wTrackCut, _) = adaptiveWearerThresholds()
        if (tuning.glassesMode && rms1Db >= wTrackCut + 2.0) return null

        var bestTr: Track? = null
        var bestS = -1.0
        for (tr in promoted) {
            val s = cosine(vec, tr.cent)
            if (s > bestS) { bestS = s; bestTr = tr }
        }
        if (bestTr == null || bestS < GUEST_MATCH_FLOOR) return currentGuestTrack?.guestNum

        val cur = currentGuestTrack
        if (cur == null || promoted.none { it === cur }) {
            currentGuestTrack = bestTr
            pendingGuestTrack = null
            pendingGuestStreak = 0
        } else if (bestTr === cur) {
            pendingGuestTrack = null
            pendingGuestStreak = 0
        } else {
            val curS = cosine(vec, cur.cent)
            val margin = if (afterPause) GUEST_SWITCH_PAUSE else GUEST_SWITCH_MARGIN
            if (bestS >= curS + margin) {
                if (pendingGuestTrack === bestTr) pendingGuestStreak++ else {
                    pendingGuestTrack = bestTr; pendingGuestStreak = 1
                }
                val needed = if (afterPause || bestS >= curS + GUEST_FAST_MARGIN) 1 else 2
                if (pendingGuestStreak >= needed) {
                    currentGuestTrack = bestTr
                    pendingGuestTrack = null
                    pendingGuestStreak = 0
                }
            } else {
                pendingGuestTrack = null
                pendingGuestStreak = 0
            }
        }
        afterPause = false
        return currentGuestTrack?.guestNum
    }

    private fun updateTracks(
        centre2: Long,
        v2: FloatArray,
        rms2Db: Double,
        profiles: Map<String, List<FloatArray>>,
    ) {
        if (rms2Db < GUEST_SPEECH_FLOOR_DB) return
        val isPure = prev2sVec == null || centre2 - prev2sCentre > 5 ||
            cosine(v2, prev2sVec!!) >= TRACK_PURE
        prev2sVec = v2
        prev2sCentre = centre2

        var bestTr = -1
        var bestSim = -1.0
        for (i in tracks.indices) {
            val s = cosine(v2, tracks[i].cent)
            if (s > bestSim) { bestSim = s; bestTr = i }
        }
        val trId = when {
            bestTr >= 0 && bestSim >= tuning.trackJoin -> {
                val tr = tracks[bestTr]
                tr.hits++
                if (isPure && (tr.times.isEmpty() || centre2 - tr.times.last() >= 15)) {
                    tr.vecs.addLast(v2); tr.times.addLast(centre2); tr.rmsDbs.addLast(rms2Db)
                    if (tr.vecs.size > MAX_TRACK_VECS) {
                        tr.vecs.removeFirst(); tr.times.removeFirst(); tr.rmsDbs.removeFirst()
                    }
                    tr.cent = meanNorm(tr.vecs)
                }
                bestTr
            }
            // Dead-zone [trackNewMax .. trackJoin]: neither corrupts centroids nor spawns phantom speakers.
            bestSim < tuning.trackNewMax && (isPure || tracks.size < 2) -> {
                if (tracks.size >= MAX_TRACKS) {
                    val stale = tracks.indexOfFirst { it.guestNum == null && it.bound < 0 && it.hits == 1 }
                    if (stale >= 0) tracks.removeAt(stale)
                }
                if (tracks.size < MAX_TRACKS) {
                    tracks.add(Track(
                        ArrayDeque<FloatArray>().apply { addLast(v2) },
                        ArrayDeque<Long>().apply { addLast(centre2) },
                        v2.copyOf(),
                        ArrayDeque<Double>().apply { addLast(rms2Db) },
                    ))
                    tracks.lastIndex
                } else -1
            }
            else -> -1
        }

        val cal = tuning.wearerCalibration
        if (tuning.glassesMode) {
            val (wTrackCut, _) = adaptiveWearerThresholds()
            for (tr in tracks) {
                val medRms = median(tr.rmsDbs)
                val ownerMatch = ownerIdx >= 0 && tr.vecs.size >= 2 &&
                    contactScore(tr.cent, ownerIdx, profiles) >= 0.50
                val calMatch = cal != null && cal.embedding.size == tr.cent.size &&
                    cosine(tr.cent, cal.embedding) >= 0.52
                tr.isWearer = medRms >= wTrackCut ||
                    (medRms >= wTrackCut - 4.0 && (ownerMatch || calMatch)) ||
                    (calMatch && medRms >= cal.rmsDb - 8.0)
                if (cal != null && cal.embedding.size == tr.cent.size && tr.vecs.size >= 3 && medRms >= wTrackCut) {
                    val sim = cosine(tr.cent, cal.embedding)
                    if (sim < 0.35) wearerMismatchFlag = true
                    else if (sim >= 0.52) wearerMismatchFlag = false
                }
            }
        }

        // Promote clean non-wearer tracks to neutral guest numbers (1, 2, ...).
        var guests = tracks.count { it.guestNum != null }
        for (tr in tracks) {
            if (tr.isWearer || tr.number != null) continue
            val medRms = median(tr.rmsDbs)
            val neededHits = if (tuning.glassesMode && medRms in GUEST_SPEECH_FLOOR_DB..-22.0 && guests < 2) 2 else 3
            if (tr.hits < neededHits) continue
            if (tuning.glassesMode && medRms >= -21.0 && tracks.size < 2 && cal == null) continue
            tr.number = nextGuest++
            guests++
        }

        mergeTracks()

        val k = people.size
        val activeTr = if (trId in tracks.indices) tracks[trId] else null
        if (activeTr != null && !activeTr.isWearer && k > 0) {
            val tr = activeTr
            if (tr.bound < 0 && tr.vecs.size >= VERIFY_MIN_SEGS) {
                val sc = DoubleArray(k) { ci -> contactScore(tr.cent, ci, profiles) }
                val top = sc.indices.maxBy { sc[it] }
                if (!(tuning.glassesMode && top == ownerIdx)) {
                    val topSc = sc[top]
                    val secSc = sc.indices.filter { it != top }.maxOfOrNull { sc[it] } ?: 0.0
                    val segScores = tr.vecs.map { v ->
                        DoubleArray(k) { ci -> profiles[people[ci]].orEmpty().maxOfOrNull { cosine(it, v) } ?: -1.0 }
                    }
                    val segMed = median(segScores.map { it[top] })
                    val segAgree = segScores.count { it.indices.maxBy { j -> it[j] } == top }.toDouble() / segScores.size
                    val otherSc = tracks.filter { o -> o !== tr && o.vecs.size >= 2 && !o.isWearer }
                        .maxOfOrNull { o -> contactScore(o.cent, top, profiles) } ?: 0.0
                    if (topSc >= tuning.verifyPoolTh && segMed >= tuning.verifySegTh && segAgree >= 0.80 &&
                        topSc - secSc >= VERIFY_MARGIN && topSc - otherSc >= COHORT_MARGIN
                    ) {
                        tr.bound = top
                    }
                }
            }
        }
    }

    private fun mergeTracks() {
        var i = 0
        while (i < tracks.size) {
            var j = i + 1
            while (j < tracks.size) {
                var a = tracks[i]
                var b = tracks[j]
                if (a.isWearer == b.isWearer && cosine(a.cent, b.cent) >= TRACK_MERGE) {
                    if (a.number == null && b.number != null) {
                        tracks[i] = b; tracks[j] = a; a = b; b = tracks[j]
                    }
                    for (k in b.vecs.indices) {
                        a.vecs.addLast(b.vecs[k]); a.times.addLast(b.times[k]); a.rmsDbs.addLast(b.rmsDbs[k])
                        if (a.vecs.size > MAX_TRACK_VECS) {
                            a.vecs.removeFirst(); a.times.removeFirst(); a.rmsDbs.removeFirst()
                        }
                    }
                    a.hits += b.hits
                    if (a.bound < 0) a.bound = b.bound
                    a.cent = meanNorm(a.vecs)
                    if (currentGuestTrack === b) currentGuestTrack = a
                    if (pendingGuestTrack === b) pendingGuestTrack = a
                    tracks.removeAt(j)
                } else j++
            }
            i++
        }
    }

    private fun adaptiveWearerThresholds(): Pair<Double, Double> {
        val cal = tuning.wearerCalibration
        val meds = tracks.filter { it.vecs.size >= 2 }.map { median(it.rmsDbs) }
        val hi = maxOf(meds.maxOrNull() ?: Double.NEGATIVE_INFINITY, cal?.rmsDb ?: Double.NEGATIVE_INFINITY)
        if (hi.isFinite()) {
            val far = meds.filter { it < hi - 6.0 }
            if (far.isNotEmpty()) {
                val lo = median(far)
                if (hi - lo >= 8.0) {
                    val mid = 0.65 * hi + 0.35 * lo
                    return (mid + 0.5).coerceIn(-20.0, -15.5) to mid.coerceIn(-20.0, -16.0)
                }
            }
            if (cal != null) {
                val mid = (cal.rmsDb - 5.0).coerceIn(-21.0, -15.5)
                return (mid + 0.5) to mid
            }
        }
        return WEARER_TRACK_RMS to WEARER_RMS_MID
    }

    private fun contactScore(vec: FloatArray, ci: Int, profiles: Map<String, List<FloatArray>>): Double {
        val views = profiles[people[ci]].orEmpty()
        if (views.isEmpty()) return -1.0
        val centSc = if (contactCentroids.getOrNull(ci)?.isNotEmpty() == true) cosine(contactCentroids[ci], vec) else -1.0
        val maxSc = views.maxOf { cosine(it, vec) }
        return 0.5 * centSc + 0.5 * maxSc
    }

    @Synchronized override fun flush() {
        while (open.isNotEmpty()) decide()
        while (wOpen.isNotEmpty()) decideWearer()
    }

    override fun name(start: Long, end: Long): String? {
        val a = (start - tuning.emissionLagMs - tuning.guardMs).coerceAtLeast(0)
        val b = (end - tuning.emissionLagMs + tuning.guardMs).coerceAtLeast(a + 1)
        return over(a, b, earlyCommit = true) { it.name }
    }

    override fun leaning(start: Long, end: Long): String? {
        val a = (start - tuning.emissionLagMs).coerceAtLeast(0)
        val b = (end - tuning.emissionLagMs).coerceAtLeast(a + 1)
        return over(a, b, earlyCommit = false) { it.leaning }
    }

    @Synchronized override fun isWearer(start: Long, end: Long): Boolean {
        if (!tuning.glassesMode) return false
        val a = (start - tuning.emissionLagMs).coerceAtLeast(0)
        val b = (end - tuning.emissionLagMs).coerceAtLeast(a + 1)
        val first = (a / STEP_MS).toInt()
        val until = ((b - 1) / STEP_MS).toInt() + 1
        return wSpoke.get(first, until).cardinality() * 2 > wDecided.get(first, until).cardinality()
    }

    @Synchronized override fun guestNumber(start: Long, end: Long): Int? {
        if (guestLabels.isEmpty()) return null
        val a = (start - tuning.emissionLagMs).coerceAtLeast(0)
        val b = (end - tuning.emissionLagMs).coerceAtLeast(a + 1)
        val first = (a / STEP_MS - guestFirstLabel).toInt().coerceAtLeast(0)
        val lastIdx = ((b - 1) / STEP_MS - guestFirstLabel).toInt().coerceAtMost(guestLabels.size - 1)
        if (lastIdx < first) return null
        val counts = mutableMapOf<Int, Int>()
        for (i in first..lastIdx) guestLabels[i]?.let { counts[it] = (counts[it] ?: 0) + 1 }
        val top = counts.maxByOrNull { it.value } ?: return null
        return top.key.takeIf { top.value * 2 >= (lastIdx - first + 1) }
    }

    @Synchronized override fun exportGuestProfiles(guestNumber: Int, maxSamples: Int): List<FloatArray> {
        if (maxSamples <= 0) return emptyList()
        val tr = tracks.firstOrNull { !it.isWearer && it.guestNum == guestNumber } ?: return emptyList()
        if (tr.vecs.size < EXPORT_MIN_SEGS) return emptyList()
        if (tr.vecs.size <= maxSamples) return tr.vecs.map { it.copyOf() }
        return List(maxSamples) { i ->
            val idx = i * (tr.vecs.size - 1) / (maxSamples - 1).coerceAtLeast(1)
            tr.vecs[idx].copyOf()
        }
    }

    @Synchronized private fun over(start: Long, end: Long, earlyCommit: Boolean, value: (Label) -> String?): String? {
        val first = (start / STEP_MS - firstLabel).toInt()
        val lastIdx = ((end - 1) / STEP_MS - firstLabel).toInt()
        if (first < 0 || lastIdx < first) return null
        val totalAvailable = labels.size + if (earlyCommit) open.size else 0
        if (lastIdx >= totalAvailable) return null
        fun labelAt(i: Int): String? {
            if (i < labels.size) return value(labels[i])
            // SPRT anytime early-commit: only if causal forward posterior is already decisive.
            val f = open[i - labels.size].filtered
            val best = f.indices.maxBy { f[it] }
            val id = people.getOrNull(best) ?: return null
            return id.takeIf { f[best] >= EARLY_SURE }
        }
        val id = labelAt(first) ?: return null
        return id.takeIf { (first..lastIdx).all { i -> labelAt(i) == id } }
    }

    private fun push(similarity: FloatArray?) {
        val n = people.size + 1
        val evidence = DoubleArray(n) { i ->
            when {
                similarity == null || i == people.size -> 1.0
                tuning.glassesMode && i == ownerIdx -> 1e-4
                else -> exp((SHARPNESS * (similarity[i] - tuning.floor).toDouble()).coerceIn(-25.0, 25.0))
            }
        }
        val before = open.lastOrNull()?.filtered ?: last ?: DoubleArray(n) { 1.0 / n }
        open.addLast(Step(normalized(DoubleArray(n) { i -> moved(before, i) * evidence[i] }), evidence))
    }

    private fun decide() {
        var back = DoubleArray(people.size + 1) { 1.0 }
        for (i in minOf(LAG, open.size - 1) downTo 1) {
            val ahead = DoubleArray(back.size) { open[i].evidence[it] * back[it] }
            back = normalized(DoubleArray(back.size) { moved(ahead, it) })
        }
        val step = open.removeFirst()
        last = step.filtered
        val p = normalized(DoubleArray(back.size) { step.filtered[it] * back[it] })
        val best = p.indices.maxBy { p[it] }
        val id = people.getOrNull(best)
        labels.addLast(Label(id.takeIf { p[best] >= tuning.sure }, id))
        if (labels.size > 600) { labels.removeFirst(); firstLabel++ }
    }

    private fun pushWearer(llr: Double) {
        val ev = doubleArrayOf(1.0, exp(llr.coerceIn(-10.0, 10.0)))
        val before = wOpen.lastOrNull()?.filtered ?: wLast ?: doubleArrayOf(0.6, 0.4)
        val pred = doubleArrayOf(
            before[0] * W_STAY + before[1] * (1.0 - W_STAY),
            before[1] * W_STAY + before[0] * (1.0 - W_STAY),
        )
        wOpen.addLast(WStep(normalized(doubleArrayOf(pred[0] * ev[0], pred[1] * ev[1])), ev))
    }

    private fun decideWearer() {
        var back = doubleArrayOf(1.0, 1.0)
        for (i in minOf(W_LAG, wOpen.size - 1) downTo 1) {
            val a0 = wOpen[i].evidence[0] * back[0]
            val a1 = wOpen[i].evidence[1] * back[1]
            back = normalized(doubleArrayOf(
                a0 * W_STAY + a1 * (1.0 - W_STAY),
                a1 * W_STAY + a0 * (1.0 - W_STAY),
            ))
        }
        val step = wOpen.removeFirst()
        wLast = step.filtered
        val p = normalized(doubleArrayOf(step.filtered[0] * back[0], step.filtered[1] * back[1]))
        wDecided.set(wNext)
        wSpoke.set(wNext++, p[1] >= WEARER_SURE)
    }

    private fun moved(p: DoubleArray, to: Int): Double {
        val other = (1.0 - STAY) / maxOf(1, people.size)
        return p[to] * STAY + (p.sum() - p[to]) * other
    }

    private fun normalized(p: DoubleArray): DoubleArray {
        val s = p.sum().coerceAtLeast(1e-30)
        return DoubleArray(p.size) { p[it] / s }
    }

    private fun rms(x: FloatArray): Double = sqrt(x.sumOf { (it * it).toDouble() } / x.size)

    private fun meanNorm(vecs: List<FloatArray>): FloatArray {
        if (vecs.isEmpty()) return FloatArray(0)
        val sum = FloatArray(vecs.first().size)
        for (v in vecs) for (i in sum.indices) sum[i] += v[i]
        return normalizeEmbedding(sum)
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        return s[s.size / 2]
    }

    companion object {
        const val SETTLE_MS = 1800L
        private const val WINDOW_1S = 16_000
        private const val WINDOW_2S = 32_000
        private const val HOP = 8_000
        private const val STEP_MS = 100L
        private const val MIN_RMS = 0.003
        private const val LAG = 8
        private const val STAY = 0.995
        private const val SHARPNESS = 20.0
        private const val EARLY_SURE = 0.997
        private const val TRACK_MERGE = 0.56
        private const val TRACK_PURE = 0.40
        private const val MAX_TRACKS = 10
        private const val MAX_TRACK_VECS = 40
        private const val GUEST_SPEECH_FLOOR_DB = -36.0
        private const val GUEST_MATCH_FLOOR = 0.36
        private const val GUEST_SWITCH_MARGIN = 0.11
        private const val GUEST_SWITCH_PAUSE = 0.07
        private const val GUEST_FAST_MARGIN = 0.22
        private const val EXPORT_MIN_SEGS = 6
        private const val VERIFY_MIN_SEGS = 3
        private const val VERIFY_MARGIN = 0.12
        private const val COHORT_MARGIN = 0.08
        private const val TRACK_WEIGHT = 0.50f
        private const val W_LAG = 3
        private const val W_STAY = 0.97
        private const val WEARER_RMS_MID = -17.5
        private const val WEARER_TRACK_RMS = -17.0
        private const val WEARER_SURE = 0.85
    }
}
