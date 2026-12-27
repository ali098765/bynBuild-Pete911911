package com.faqxd.livesub.android.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

enum class AudioState { SPEECH, NOISE, WHISPER, SHOUT, QUIET, MUSIC, EFFECTS, OVERLAP, SILENCE, DISTORTED }

/** Manual controls, read live by the capture thread. */
object AudioControls {
    @Volatile var auto = true
    @Volatile var gainDb = 0      // -12..12
    @Volatile var noise = 0       // 0..100
    @Volatile var clarity = 0     // 0..100
}

/**
 * Real-time DSP on 16 kHz mono PCM16: 512-point STFT with 50% overlap (16 ms hop).
 * Classification is heuristic (no trained model). One instance per capture thread.
 */
class AudioIntelligence(
    sensitivity: Int,
    private val onState: (AudioState, Int) -> Unit,
) {
    private val n = 512
    private val hop = 256
    private val bins = n / 2 + 1
    private val gainScale = 1.0 - 0.4 * sensitivity.coerceIn(0, 100) / 100.0
    private val window = DoubleArray(n) { sin(PI * (it + 0.5) / n) }
    private val frame = DoubleArray(n)
    private val overlap = DoubleArray(n)
    private var pending = DoubleArray(0)
    private val noiseMag = DoubleArray(bins) { -1.0 }
    private val specGain = DoubleArray(bins) { 1.0 }
    private val levels = DoubleArray(64) // ~1 s of levels
    private var levelIndex = 0
    private var levelCount = 0
    private var avgRms = 0.0
    private var floorRms = 0.002
    private var gain = 1.0
    private var confidence = 0.0
    private var state = AudioState.SILENCE
    private var candidate = AudioState.SILENCE
    private var candidateHops = 0
    private var holdHops = 0
    private var clipHold = 0
    private var sinceReport = 0

    fun process(pcm: ByteArray): ByteArray {
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val x = DoubleArray(input.remaining()) { input.get(it) / 32768.0 }
        if (declip(x) > x.size / 200) clipHold = 30
        val all = pending + x
        val hops = all.size / hop
        val out = ByteArray(hops * hop * 2)
        val sink = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (h in 0 until hops) {
            System.arraycopy(frame, hop, frame, 0, hop)
            System.arraycopy(all, h * hop, frame, hop, hop)
            processFrame()
            for (i in 0 until hop) sink.put((limit(overlap[i]) * 32767).toInt().toShort())
            System.arraycopy(overlap, hop, overlap, 0, hop)
            overlap.fill(0.0, hop, n)
        }
        pending = all.copyOfRange(hops * hop, all.size)
        return out
    }

    /** Rebuild flat-topped runs with a Hermite curve. Returns clipped sample count. */
    private fun declip(x: DoubleArray): Int {
        var i = 2
        var clipped = 0
        while (i < x.size - 2) {
            if (abs(x[i]) < 0.98) { i++; continue }
            var end = i
            while (end < x.size - 2 && abs(x[end + 1]) >= 0.98 && x[end + 1] * x[i] > 0) end++
            val len = end - i + 1
            if (len in 2..48) {
                clipped += len
                val a = i - 1
                val b = end + 1
                val span = (b - a).toDouble()
                val m0 = (x[a] - x[a - 1]) * span
                val m1 = (x[b + 1] - x[b]) * span
                val p0 = x[a]
                val p1 = x[b]
                for (k in i..end) {
                    val t = (k - a) / span
                    val t2 = t * t
                    val t3 = t2 * t
                    x[k] = ((2 * t3 - 3 * t2 + 1) * p0 + (t3 - 2 * t2 + t) * m0 +
                        (-2 * t3 + 3 * t2) * p1 + (t3 - t2) * m1).coerceIn(-1.3, 1.3)
                }
            }
            i = end + 1
        }
        return clipped
    }

    private fun processFrame() {
        var energy = 0.0
        for (i in hop until n) energy += frame[i] * frame[i]
        val rms = sqrt(energy / hop)

        val re = DoubleArray(n) { frame[it] * window[it] }
        val im = DoubleArray(n)
        fft(re, im)
        val mag = DoubleArray(bins) { hypot(re[it], im[it]) }

        var total = 1e-12
        var speech = 1e-12
        var low = 0.0
        var high = 0.0
        var logSum = 0.0
        for (k in 1 until bins) {
            val hz = k * 31.25
            val p = mag[k] * mag[k]
            total += p
            logSum += ln(p + 1e-12)
            if (hz in 250.0..4000.0) speech += p
            if (hz < 250) low += p
            if (hz > 1500) high += p
            noiseMag[k] = when {
                noiseMag[k] < 0 -> mag[k]
                mag[k] < noiseMag[k] -> 0.7 * noiseMag[k] + 0.3 * mag[k]
                else -> noiseMag[k] * 1.004
            }
        }
        val flatness = exp(logSum / (bins - 1)) / (total / (bins - 1))
        floorRms = if (rms < floorRms) 0.8 * floorRms + 0.2 * rms else floorRms * 1.003
        floorRms = floorRms.coerceIn(0.0001, 0.05)
        val snrDb = 20 * log10((rms + 1e-9) / floorRms)

        levels[levelIndex] = rms
        levelIndex = (levelIndex + 1) % levels.size
        levelCount = min(levelCount + 1, levels.size)
        var mean = 0.0
        for (i in 0 until levelCount) mean += levels[i]
        mean /= levelCount
        var variance = 0.0
        for (i in 0 until levelCount) variance += (levels[i] - mean).pow(2)
        val modulation = sqrt(variance / levelCount) / (mean + 1e-9)

        val (pitch, secondPitch) = periodicity()
        val speechRatio = speech / total
        val silent = rms < max(0.0004, min(floorRms * 1.4, 0.0025))
        val wanted = if (silent) 0.0 else (0.35 * speechRatio +
            0.25 * min(1.0, pitch * 1.4) + 0.25 * min(1.0, modulation * 1.6) +
            0.15 * (snrDb / 20).coerceIn(0.0, 1.0))
        confidence += (wanted - confidence) * if (wanted > confidence) 0.35 else 0.06
        val hasSpeech = confidence > 0.45

        val burst = avgRms > 0.0005 && rms > avgRms * 4 && rms > 0.08
        avgRms = 0.95 * avgRms + 0.05 * rms
        if (clipHold > 0) clipHold--

        val seen = when {
            clipHold > 0 -> AudioState.DISTORTED
            silent -> AudioState.SILENCE
            burst && (pitch < 0.4 || low / total > 0.5) -> AudioState.EFFECTS
            pitch > 0.6 && modulation < 0.35 && flatness < 0.15 && levelCount > 40 -> AudioState.MUSIC
            flatness > 0.35 && modulation < 0.3 -> AudioState.NOISE
            !hasSpeech -> AudioState.NOISE
            rms > 0.2 && high / total > 0.15 -> AudioState.SHOUT
            pitch > 0.45 && secondPitch > 0.4 -> AudioState.OVERLAP
            pitch < 0.3 && rms < 0.05 && high / total > 0.12 -> AudioState.WHISPER
            rms < 0.025 -> AudioState.QUIET
            else -> AudioState.SPEECH
        }
        stabilize(seen)
        applyProcessing(re, im, mag, rms, snrDb, burst && !hasSpeech)

        if (++sinceReport >= 16) {
            sinceReport = 0
            onState(state, (confidence * 100).toInt().coerceIn(0, 100))
        }
    }

    /** Normalized autocorrelation: best pitch strength and an unrelated second one. */
    private fun periodicity(): Pair<Double, Double> {
        val corr = DoubleArray(229)
        for (lag in 40..228) { // 400 Hz .. 70 Hz
            var xy = 0.0
            var xx = 1e-9
            var yy = 1e-9
            for (i in 0 until n - lag step 2) {
                xy += frame[i] * frame[i + lag]
                xx += frame[i] * frame[i]
                yy += frame[i + lag] * frame[i + lag]
            }
            corr[lag] = xy / sqrt(xx * yy)
        }
        var best = 40
        for (lag in 41..228) if (corr[lag] > corr[best]) best = lag
        var second = 0.0
        for (lag in 41..227) {
            val ratio = lag.toDouble() / best
            val related = listOf(0.33, 0.5, 1.0, 2.0, 3.0, 4.0).any { abs(ratio - it) < 0.12 }
            if (!related && corr[lag] > corr[lag - 1] && corr[lag] > corr[lag + 1]) {
                second = max(second, corr[lag])
            }
        }
        return max(0.0, corr[best]) to second
    }

    private fun stabilize(seen: AudioState) {
        if (holdHops > 0) holdHops--
        if (seen == state) { candidateHops = 0; return }
        if (seen == candidate) candidateHops++ else { candidate = seen; candidateHops = 1 }
        val urgent = seen == AudioState.EFFECTS || seen == AudioState.DISTORTED
        val needed = if (urgent) 1 else if (seen == AudioState.SILENCE) 25 else 10
        if (candidateHops >= needed && (urgent || holdHops == 0)) {
            state = seen
            holdHops = if (urgent) 30 else 8
            candidateHops = 0
        }
    }

    private fun applyProcessing(
        re: DoubleArray, im: DoubleArray, mag: DoubleArray,
        rms: Double, snrDb: Double, transient: Boolean,
    ) {
        val auto = AudioControls.auto
        val preserve = state == AudioState.MUSIC || state == AudioState.EFFECTS
        // Gentle floors keep consonants and whispers from being erased.
        val floor = when (state) {
            AudioState.WHISPER, AudioState.QUIET -> 0.6
            AudioState.NOISE -> 0.5
            else -> 0.55
        }
        val strength = if (preserve && confidence < 0.45 || snrDb > 25) 0.0 else AudioControls.noise / 50.0
        val talking = !auto || confidence > 0.45
        for (k in 0 until bins) {
            val hz = k * 31.25
            val target = max(floor, 1.0 - strength * noiseMag[k] / (mag[k] + 1e-9))
            specGain[k] += (target - specGain[k]) * if (target > specGain[k]) 0.7 else 0.3
            var g = specGain[k]
            if (hz < 80) g *= 0.3
            if (talking) {
                if (hz in 1800.0..4500.0) g *= 1.0 + 0.6 * AudioControls.clarity / 100.0
                // Dialogue priority over music/effects under the voice.
                if (preserve && (hz < 200 || hz > 6000)) g *= 0.6
            }
            re[k] *= g
            im[k] *= g
            if (k in 1 until n / 2) { re[n - k] = re[k]; im[n - k] = -im[k] }
        }
        val maxGain = gainScale * when (state) {
            AudioState.WHISPER -> 8.0
            AudioState.QUIET -> 6.0
            AudioState.SPEECH, AudioState.OVERLAP -> 3.0
            AudioState.NOISE -> 2.5
            AudioState.MUSIC, AudioState.EFFECTS -> if (confidence > 0.3) 2.0 else 1.0
            else -> 1.0
        }
        var wanted = if (!auto || maxGain <= 1.0 || rms < 0.0004) 1.0
            else (0.11 / (rms + 1e-9)).coerceIn(1.0, max(1.0, maxGain))
        if (auto && state == AudioState.SHOUT) wanted = min(1.0, 0.14 / rms)
        if (auto && state == AudioState.DISTORTED) wanted = 0.75
        gain += (wanted - gain) * if (wanted < gain) 0.5 else 0.08
        var total = gain * 10.0.pow(AudioControls.gainDb / 20.0)
        if (auto && transient) total *= (avgRms * 3 / rms).coerceIn(0.4, 1.0)

        // Inverse FFT through the conjugate.
        for (i in 0 until n) im[i] = -im[i]
        fft(re, im)
        for (i in 0 until n) overlap[i] += re[i] / n * window[i] * total
    }

    private fun limit(v: Double): Double {
        val a = abs(v)
        return if (a <= 0.85) v else sign(v) * (0.85 + 0.15 * tanh((a - 0.85) / 0.15))
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= n) {
            val wr = cos(-2 * PI / len)
            val wi = sin(-2 * PI / len)
            for (start in 0 until n step len) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = start + k
                    val b = a + len / 2
                    val tr = re[b] * cr - im[b] * ci
                    val ti = re[b] * ci + im[b] * cr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                    cr = (cr * wr - ci * wi).also { ci = cr * wi + ci * wr }
                }
            }
            len = len shl 1
        }
    }
}
