package com.thunderstream.app.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.thunderstream.app.ui.theme.ThunderCyan
import kotlin.math.roundToLong

data class ScrubPreviewState(
    val isScrubbing: Boolean = false,
    val targetMs: Long = 0L,
    val deltaMs: Long = 0L,
    val precisionFactor: Float = 1.0f // 1.0f = normal, 0.25f = fine, 0.08f = ultra-fine
)

object ScrubPrecisionMath {
    /**
     * Maps vertical finger lift (in dp above the seekbar) to a smooth scrubbing sensitivity gear:
     * - 0..36 dp: 1.0x normal 1:1 finger tracking
     * - 36..84 dp: 0.25x fine scrubbing (4x precision)
     * - > 84 dp: 0.08x ultra-fine second-level scrubbing (12.5x precision)
     */
    fun precisionForLiftDp(liftDp: Float): Float = when {
        liftDp >= 84f -> 0.08f
        liftDp >= 36f -> 0.25f
        else -> 1.0f
    }

    fun precisionLabel(factor: Float): String = when {
        factor <= 0.10f -> "逐秒微调 0.08x"
        factor <= 0.30f -> "精细微调 0.25x"
        else -> "上滑可进入精细微调"
    }

    fun applyDeltaFraction(
        currentFraction: Float,
        deltaX: Float,
        trackWidthPx: Float,
        precisionFactor: Float
    ): Float {
        if (trackWidthPx <= 1f) return currentFraction.coerceIn(0f, 1f)
        val deltaFrac = (deltaX / trackWidthPx) * precisionFactor
        return (currentFraction + deltaFrac).coerceIn(0f, 1f)
    }
}

/**
 * Custom zero-latency video seekbar built specifically for mobile video playback:
 * - 44dp generous touch hit target with immediate first-down response (zero touch-slop delay)
 * - Consumes pointer events cleanly so parent video drag gestures never interfere
 * - Displays buffered/downloaded track progress alongside active playback track
 * - Supports vertical finger lift for continuous 0.25x / 0.08x precision scrubbing
 * - Optional throttled live-seek preview callback + exact final commit on pointer release
 */
@Composable
fun VideoSeekBar(
    positionMs: Long,
    durationMs: Long,
    bufferedFraction: Float,
    externalPreviewFraction: Float? = null,
    onScrubChange: (ScrubPreviewState) -> Unit,
    onLivePreviewSeek: ((Long) -> Unit)? = null,
    onScrubFinished: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current

    val currentPosState = rememberUpdatedState(positionMs)
    val currentDurationState = rememberUpdatedState(durationMs)
    val onScrubChangeState = rememberUpdatedState(onScrubChange)
    val onLivePreviewSeekState = rememberUpdatedState(onLivePreviewSeek)
    val onScrubFinishedState = rememberUpdatedState(onScrubFinished)

    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }

    val safeDuration = durationMs.coerceAtLeast(1L)
    val playedFraction = when {
        isScrubbing -> scrubFraction
        externalPreviewFraction != null -> externalPreviewFraction.coerceIn(0f, 1f)
        else -> (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    }

    val trackHeight by animateDpAsState(
        targetValue = if (isScrubbing || externalPreviewFraction != null) 6.dp else 4.dp,
        label = "seekbarTrackHeight"
    )
    val thumbRadius by animateDpAsState(
        targetValue = if (isScrubbing || externalPreviewFraction != null) 10.dp else 6.5.dp,
        label = "seekbarThumbRadius"
    )

    val horizontalInsetPx = with(density) { 10.dp.toPx() }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(playedFraction, 0f..1f)
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()

                    val dur = currentDurationState.value
                    if (dur <= 0L) return@awaitEachGesture

                    val trackWidth = (size.width - horizontalInsetPx * 2f).coerceAtLeast(1f)
                    val startPosMs = currentPosState.value
                    val initialFrac = ((down.position.x - horizontalInsetPx) / trackWidth).coerceIn(0f, 1f)
                    val downY = down.position.y

                    isScrubbing = true
                    scrubFraction = initialFrac
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)

                    var activeFraction = initialFrac
                    var lastPrecision = 1.0f
                    var lastPreviewAt = 0L

                    fun emitPreview(precision: Float, allowLiveSeek: Boolean) {
                        val targetMs = (activeFraction.toDouble() * dur.toDouble()).roundToLong()
                            .coerceIn(0L, dur)
                        onScrubChangeState.value(
                            ScrubPreviewState(
                                isScrubbing = true,
                                targetMs = targetMs,
                                deltaMs = targetMs - startPosMs,
                                precisionFactor = precision
                            )
                        )
                        if (allowLiveSeek) {
                            val now = System.currentTimeMillis()
                            if (now - lastPreviewAt >= 180L) {
                                lastPreviewAt = now
                                onLivePreviewSeekState.value?.invoke(targetMs)
                            }
                        }
                    }

                    emitPreview(1.0f, allowLiveSeek = false)

                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }

                        val delta = change.positionChange()
                        if (delta != Offset.Zero) {
                            change.consume()
                            val liftDp = ((downY - change.position.y) / density.density).coerceAtLeast(0f)
                            val precision = ScrubPrecisionMath.precisionForLiftDp(liftDp)
                            if (precision != lastPrecision) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                lastPrecision = precision
                            }

                            activeFraction = if (precision >= 0.99f) {
                                // Direct 1:1 finger tracking when directly on the seekbar
                                ((change.position.x - horizontalInsetPx) / trackWidth).coerceIn(0f, 1f)
                            } else {
                                // Continuous relative fine scrubbing when finger is lifted upward
                                ScrubPrecisionMath.applyDeltaFraction(
                                    currentFraction = activeFraction,
                                    deltaX = delta.x,
                                    trackWidthPx = trackWidth,
                                    precisionFactor = precision
                                )
                            }
                            scrubFraction = activeFraction
                            emitPreview(precision, allowLiveSeek = true)
                        }
                    }

                    val finalTargetMs = (activeFraction.toDouble() * dur.toDouble()).roundToLong()
                        .coerceIn(0L, dur)
                    isScrubbing = false
                    onScrubChangeState.value(ScrubPreviewState(isScrubbing = false))
                    onScrubFinishedState.value(finalTargetMs)
                }
            }
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
        ) {
            val trackH = trackHeight.toPx()
            val radiusPx = thumbRadius.toPx()
            val startX = horizontalInsetPx
            val endX = (size.width - horizontalInsetPx).coerceAtLeast(startX + 1f)
            val usableWidth = endX - startX
            val centerY = size.height / 2f
            val corner = CornerRadius(trackH / 2f, trackH / 2f)

            // 1) Background rail
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(startX, centerY - trackH / 2f),
                size = Size(usableWidth, trackH),
                cornerRadius = corner
            )

            // 2) Buffered / downloaded rail
            val clampedBuffered = bufferedFraction.coerceIn(0f, 1f)
            if (clampedBuffered > 0f) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.45f),
                    topLeft = Offset(startX, centerY - trackH / 2f),
                    size = Size(usableWidth * clampedBuffered, trackH),
                    cornerRadius = corner
                )
            }

            // 3) Played / active rail
            val activeWidth = usableWidth * playedFraction.coerceIn(0f, 1f)
            if (activeWidth > 0f) {
                drawRoundRect(
                    color = ThunderCyan,
                    topLeft = Offset(startX, centerY - trackH / 2f),
                    size = Size(activeWidth, trackH),
                    cornerRadius = corner
                )
            }

            // 4) Thumb with subtle glow halo when scrubbing
            val thumbCenter = Offset(startX + activeWidth, centerY)
            if (isScrubbing || externalPreviewFraction != null) {
                drawCircle(
                    color = ThunderCyan.copy(alpha = 0.28f),
                    radius = radiusPx * 1.75f,
                    center = thumbCenter
                )
            }
            drawCircle(
                color = Color.White,
                radius = radiusPx,
                center = thumbCenter
            )
            drawCircle(
                color = ThunderCyan,
                radius = radiusPx * 0.65f,
                center = thumbCenter
            )
        }
    }
}
