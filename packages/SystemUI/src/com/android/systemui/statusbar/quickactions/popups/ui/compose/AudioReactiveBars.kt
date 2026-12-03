/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.quickactions.popups.ui.compose

import android.graphics.drawable.Drawable
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val BAR_COUNT = 4
private const val CAPTURE_TIMEOUT_MS = 400L
private const val FALLBACK_STEP_MS = 600L

private val PausedRestLevels = floatArrayOf(0.20f, 0.35f, 0.35f, 0.20f)

private val BeatSpring = spring<Float>(
    dampingRatio = 0.50f,
    stiffness = 280f,
)

private val SettleSpring = spring<Float>(
    dampingRatio = 0.72f,
    stiffness = 140f,
)

private val FallbackLowLevels = floatArrayOf(0.22f, 0.35f, 0.28f, 0.18f)
private val FallbackHighLevels = floatArrayOf(0.88f, 1.00f, 0.95f, 0.82f)

@Composable
fun AudioReactiveBars(
    isPlaying: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    artworkDrawable: Drawable? = null,
    barWidth: Dp = 2.5.dp,
    maxBarHeight: Dp = 13.dp,
    spacing: Dp = 1.6.dp,
    startPadding: Dp = 0.dp,
) {
    var rawAccentColor by remember { mutableStateOf<Color?>(null) }
    var lastAudioCaptureMs by remember { mutableLongStateOf(0L) }
    var hasAudioCapture by remember { mutableStateOf(false) }

    LaunchedEffect(artworkDrawable) {
        rawAccentColor = null
        if (artworkDrawable == null) return@LaunchedEffect
        val extracted = withContext(Dispatchers.Default) {
            runCatching {
                val bmp = artworkDrawable.toBitmap(width = 64, height = 64)
                val palette = Palette.from(bmp).generate()
                palette.vibrantSwatch?.rgb
                    ?: palette.lightVibrantSwatch?.rgb
                    ?: palette.mutedSwatch?.rgb
                    ?: palette.dominantSwatch?.rgb
            }.getOrNull()
        }
        rawAccentColor = extracted?.let { Color(it) }
    }

    val accentColor by animateColorAsState(
        targetValue = rawAccentColor?.let { accent ->
            Color(
                red = color.red * 0.70f + accent.red * 0.30f,
                green = color.green * 0.70f + accent.green * 0.30f,
                blue = color.blue * 0.70f + accent.blue * 0.30f,
                alpha = color.alpha,
            )
        } ?: color,
        animationSpec = tween(durationMillis = 600),
        label = "visualizer_accent",
    )

    val rawLevels = remember {
        mutableStateListOf(*PausedRestLevels.toTypedArray())
    }

    val animatedLevels: List<Animatable<Float, AnimationVector1D>> = remember {
        List(BAR_COUNT) { i -> Animatable(PausedRestLevels[i]) }
    }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(isPlaying) {
        if (!isPlaying) {
            onDispose {}
        } else {
            var disposed = false
            var visualizer: Visualizer? = null
            val listener =
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int,
                    ) {
                        val safe = waveform ?: return
                        if (safe.isEmpty()) return

                        val captureTimeMs = SystemClock.elapsedRealtime()

                        val half = safe.size / 2
                        val windowSize = half / (BAR_COUNT / 2)
                        val leftBands =
                            FloatArray(BAR_COUNT / 2) { idx ->
                                val s = idx * windowSize
                                val e = if (idx == BAR_COUNT / 2 - 1) half else s + windowSize
                                safe.windowEnergy(s, e)
                            }
                        val mirrored =
                            floatArrayOf(
                                leftBands[0],
                                leftBands[1],
                                leftBands[1],
                                leftBands[0],
                            )

                        mainHandler.post {
                            if (disposed) return@post
                            lastAudioCaptureMs = captureTimeMs
                            for (i in mirrored.indices) {
                                rawLevels[i] =
                                    (rawLevels[i] * 0.55f + mirrored[i] * 0.45f)
                                        .coerceIn(0.08f, 1f)
                            }
                            hasAudioCapture = true
                        }
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int,
                    ) = Unit
                }

            runCatching {
                val capture = Visualizer(0)
                visualizer = capture
                val captureSizes = Visualizer.getCaptureSizeRange()
                capture.captureSize = captureSizes[1].coerceAtMost(256)
                capture.setDataCaptureListener(
                    listener,
                    Visualizer.getMaxCaptureRate() / 2,
                    /* waveform = */ true,
                    /* fft = */ false,
                )
                capture.enabled = true
            }.onFailure {
                disposed = true
                runCatching { visualizer?.release() }
                visualizer = null
            }

            onDispose {
                disposed = true
                hasAudioCapture = false
                PausedRestLevels.forEachIndexed { i, level -> rawLevels[i] = level }
                runCatching { visualizer?.enabled = false }
                runCatching { visualizer?.release() }
            }
        }
    }

    val capturing = isPlaying && hasAudioCapture
    LaunchedEffect(capturing) {
        if (!capturing) return@LaunchedEffect
        while (true) {
            val remainingMs = CAPTURE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - lastAudioCaptureMs)
            if (remainingMs <= 0L) break
            delay(remainingMs)
        }
        hasAudioCapture = false
    }

    LaunchedEffect(isPlaying, capturing) {
        when {
            !isPlaying -> coroutineScope {
                animatedLevels.forEachIndexed { index, level ->
                    launch { level.animateTo(PausedRestLevels[index], SettleSpring) }
                }
            }
            capturing -> snapshotFlow { rawLevels.toList() }.collectLatest { targets ->
                coroutineScope {
                    animatedLevels.forEachIndexed { index, level ->
                        launch { level.animateTo(targets[index], BeatSpring) }
                    }
                }
            }
            else -> coroutineScope {
                var evenBarsHigh = true
                while (true) {
                    animatedLevels.forEachIndexed { index, level ->
                        val target =
                            if ((index % 2 == 0) == evenBarsHigh) FallbackHighLevels[index]
                            else FallbackLowLevels[index]
                        launch { level.animateTo(target, SettleSpring) }
                    }
                    evenBarsHigh = !evenBarsHigh
                    delay(FALLBACK_STEP_MS)
                }
            }
        }
    }

    val totalWidth = barWidth * BAR_COUNT + spacing * (BAR_COUNT - 1)

    Canvas(
        modifier =
            modifier
                .padding(start = startPadding)
                .size(width = totalWidth, height = maxBarHeight),
    ) {
        val barPx = barWidth.toPx()
        val spacingPx = spacing.toPx()
        val maxH = size.height
        val radius = CornerRadius(barPx / 2f, barPx / 2f)

        for (index in 0 until BAR_COUNT) {
            val level = animatedLevels[index].value.coerceIn(0.08f, 1f)
            val barH = maxH * level
            val left = index * (barPx + spacingPx)
            val top = maxH - barH

            val peakAlpha = (0.65f + level * 0.35f).coerceIn(0.65f, 1.00f)
            val rootAlpha = (0.22f + level * 0.18f).coerceIn(0.22f, 0.40f)

            val brush =
                Brush.verticalGradient(
                    colorStops =
                        arrayOf(
                            0f to accentColor.copy(alpha = peakAlpha * accentColor.alpha),
                            1f to color.copy(alpha = rootAlpha * color.alpha),
                        ),
                    startY = top,
                    endY = maxH,
                )

            drawRoundRect(
                brush = brush,
                topLeft = Offset(left, top),
                size = Size(barPx, barH),
                cornerRadius = radius,
            )
        }
    }
}

private fun ByteArray.windowEnergy(start: Int, end: Int): Float {
    if (start >= end || start < 0 || end > size) return 0.12f
    var sum = 0f
    var count = 0
    for (i in start until end) {
        val unsigned = this[i].toInt() and 0xFF
        val amplitude = unsigned - 128
        val n = abs(amplitude) / 128f
        sum += n * n
        count++
    }
    if (count == 0) return 0.12f
    return sqrt(sqrt(sum / count)).coerceIn(0.08f, 1f)
}
