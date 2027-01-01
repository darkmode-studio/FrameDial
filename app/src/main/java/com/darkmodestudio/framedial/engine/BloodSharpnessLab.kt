package com.darkmodestudio.framedial.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Experimental side-by-side scorer. The Rust score always remains authoritative. */
object BloodSharpnessLab {
    data class Stats(
        val calls: Long = 0,
        val mismatches: Long = 0,
        val failures: Long = 0,
        val rustNs: Long = 0,
        val bloodNs: Long = 0
    )
    val available: Boolean = try {
        System.loadLibrary("framedial_blood")
        System.loadLibrary("framedial_blood_jni")
        true
    } catch (_: LinkageError) {
        false
    }
    @Volatile var enabled = false
        private set
    private val order = AtomicLong()
    private val _stats = MutableStateFlow(Stats())
    val stats = _stats.asStateFlow()

    @Synchronized fun toggle() {
        if (!available) return
        enabled = !enabled
        _stats.value = Stats()
    }

    @JvmStatic private external fun scoreNative(
        pixels: IntArray, width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int
    ): Double

    fun compare(pixels: IntArray, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): Double {
        if (!enabled) return FrameDialNative.computeTenengrad(pixels, w, h, l, t, r, b)
        var rustScore = 0.0
        var bloodScore = Double.NaN
        var rustNs = 0L
        var bloodNs = 0L
        fun rust() {
            val start = System.nanoTime()
            rustScore = FrameDialNative.computeTenengrad(pixels, w, h, l, t, r, b)
            rustNs = System.nanoTime() - start
        }
        fun blood() {
            val start = System.nanoTime()
            bloodScore = try {
                scoreNative(pixels, w, h, l, t, r, b)
            } catch (_: LinkageError) {
                Double.NaN
            } catch (_: Exception) {
                Double.NaN
            }
            bloodNs = System.nanoTime() - start
        }
        if (order.getAndIncrement() % 2L == 0L) { rust(); blood() } else { blood(); rust() }
        synchronized(this) {
            if (enabled) {
                val old = _stats.value
                val valid = bloodScore.isFinite()
                _stats.value = old.copy(
                    calls = old.calls + 1,
                    failures = old.failures + if (valid) 0 else 1,
                    mismatches = old.mismatches + if (valid && rustScore != bloodScore) 1 else 0,
                    rustNs = old.rustNs + rustNs,
                    bloodNs = old.bloodNs + bloodNs
                )
            }
        }
        return rustScore
    }
}
