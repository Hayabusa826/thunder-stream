package com.thunderstream.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thunderstream.app.ui.FormatUtils
import kotlin.math.roundToInt

/**
 * Desktop video seekbar with hover timestamp preview, click-to-seek, drag scrubbing,
 * and a subtle contiguous buffered progress bar for 边下边播.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DesktopSeekBar(
    positionMs: Long,
    durationMs: Long,
    bufferedFraction: Float,
    onSeekPreview: (Long) -> Unit,
    onSeekCommit: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var widthPx by remember { mutableStateOf(1f) }
    var isHovered by remember { mutableStateOf(false) }
    var hoverX by remember { mutableStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var dragMs by remember { mutableStateOf(0L) }

    val safeDuration = durationMs.coerceAtLeast(1L)
    val shownMs = if (isDragging) dragMs else positionMs
    val playedFraction = (shownMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val clampedBuffered = bufferedFraction.coerceIn(playedFraction, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .onPointerEvent(PointerEventType.Enter) { isHovered = true }
            .onPointerEvent(PointerEventType.Exit) { isHovered = false }
            .onPointerEvent(PointerEventType.Move) { ev ->
                hoverX = ev.changes.firstOrNull()?.position?.x?.coerceIn(0f, widthPx) ?: hoverX
            }
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs > 0L) {
                        val frac = (offset.x / widthPx).coerceIn(0f, 1f)
                        val target = (frac * durationMs).toLong()
                        onSeekCommit(target)
                    }
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (durationMs > 0L) {
                            isDragging = true
                            val frac = (offset.x / widthPx).coerceIn(0f, 1f)
                            dragMs = (frac * durationMs).toLong()
                            onSeekPreview(dragMs)
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        if (isDragging && durationMs > 0L) {
                            change.consume()
                            val x = change.position.x.coerceIn(0f, widthPx)
                            hoverX = x
                            dragMs = ((x / widthPx) * durationMs).toLong()
                            onSeekPreview(dragMs)
                        }
                    },
                    onDragEnd = {
                        if (isDragging) {
                            isDragging = false
                            onSeekCommit(dragMs)
                        }
                    },
                    onDragCancel = {
                        isDragging = false
                    }
                )
            },
        contentAlignment = Alignment.CenterStart
    ) {
        if ((isHovered || isDragging) && durationMs > 0L) {
            val previewFraction = (hoverX / widthPx).coerceIn(0f, 1f)
            val previewMs = if (isDragging) dragMs else (previewFraction * durationMs).toLong()
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset {
                        IntOffset(
                            x = (hoverX - 28f).roundToInt().coerceIn(0, (widthPx - 64f).roundToInt().coerceAtLeast(0)),
                            y = -22
                        )
                    }
                    .background(Color(0xE6101B2E), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = FormatUtils.formatDuration(previewMs),
                    color = ThunderCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Canvas(modifier = Modifier.fillMaxWidth().height(20.dp)) {
            val trackHeight = if (isHovered || isDragging) 6.dp.toPx() else 4.dp.toPx()
            val centerY = size.height / 2f
            val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            // Base track
            drawRoundRect(
                color = Color.White.copy(alpha = 0.20f),
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(size.width, trackHeight),
                cornerRadius = corner
            )
            // Contiguous buffered track
            if (clampedBuffered > 0f) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.42f),
                    topLeft = Offset(0f, centerY - trackHeight / 2f),
                    size = Size(size.width * clampedBuffered, trackHeight),
                    cornerRadius = corner
                )
            }
            // Played progress track
            if (playedFraction > 0f) {
                drawRoundRect(
                    color = ThunderCyan,
                    topLeft = Offset(0f, centerY - trackHeight / 2f),
                    size = Size(size.width * playedFraction, trackHeight),
                    cornerRadius = corner
                )
            }
            // Thumb
            val thumbRadius = if (isHovered || isDragging) 7.dp.toPx() else 5.dp.toPx()
            val thumbX = (size.width * playedFraction).coerceIn(thumbRadius, size.width - thumbRadius)
            drawCircle(color = Color.White, radius = thumbRadius, center = Offset(thumbX, centerY))
            drawCircle(color = ThunderCyan, radius = thumbRadius * 0.62f, center = Offset(thumbX, centerY))
        }
    }
}

/**
 * Minimalist slim desktop volume bar (3dp track + subtle circular dot) matching YouTube / PotPlayer style.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CompactVolumeSlider(
    volumePercent: Int,
    maxVolumePercent: Int = 150,
    onVolumeChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var widthPx by remember { mutableStateOf(1f) }
    var isHovered by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }

    val safeMax = maxVolumePercent.coerceAtLeast(100)
    val fraction = (volumePercent.toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)

    fun updateFromX(x: Float) {
        val frac = (x / widthPx).coerceIn(0f, 1f)
        onVolumeChange((frac * safeMax).roundToInt())
    }

    Box(
        modifier = modifier
            .height(26.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .onPointerEvent(PointerEventType.Enter) { isHovered = true }
            .onPointerEvent(PointerEventType.Exit) { isHovered = false }
            .pointerInput(safeMax) {
                detectTapGestures { offset -> updateFromX(offset.x) }
            }
            .pointerInput(safeMax) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        isDragging = true
                        updateFromX(offset.x)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        updateFromX(change.position.x)
                    },
                    onDragEnd = { isDragging = false },
                    onDragCancel = { isDragging = false }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(16.dp)) {
            val trackHeight = if (isHovered || isDragging) 4.dp.toPx() else 3.dp.toPx()
            val centerY = size.height / 2f
            val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            // Base subtle track
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(size.width, trackHeight),
                cornerRadius = corner
            )
            // Active fill
            if (fraction > 0f) {
                drawRoundRect(
                    color = if (volumePercent > 100) ThunderAmber else ThunderCyan,
                    topLeft = Offset(0f, centerY - trackHeight / 2f),
                    size = Size(size.width * fraction, trackHeight),
                    cornerRadius = corner
                )
            }
            // Minimalist small circular thumb
            val thumbRadius = if (isHovered || isDragging) 5.5.dp.toPx() else 4.dp.toPx()
            val thumbX = (size.width * fraction).coerceIn(thumbRadius, size.width - thumbRadius)
            drawCircle(color = Color.White, radius = thumbRadius, center = Offset(thumbX, centerY))
        }
    }
}
