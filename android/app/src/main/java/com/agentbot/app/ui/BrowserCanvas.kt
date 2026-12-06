package com.agentbot.app.ui

import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.agentbot.app.data.BrowserViewport
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Edge-to-edge browser viewport canvas with:
 *  - Dual-mode touch engine (`zoom == 1f` -> smooth throttled scroll + inertia fling;
 *    `zoom > 1f` -> free 2D local pan across all corners + 2-finger remote scroll)
 *  - Centroid-anchored pinch-to-zoom & double-tap `1x <-> 2x` toggle
 *  - User tap feedback ring & live AI cursor ripple + action subtitle pill
 */
@Composable
internal fun BrowserCanvas(
    vm: AppViewModel,
    urlDraft: String,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val session = vm.browserSession
    val hasSession = session != null
    val canControl = hasSession && session?.control == "user"
    val viewport = session?.viewport ?: BrowserViewport()
    val frame = vm.browserFrame
    val zoom = vm.browserZoom
    val panOffset = vm.browserPanOffset

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var overscrollY by remember { mutableStateOf(0f) }
    val animatedOverscroll by animateOffsetAsState(
        targetValue = Offset(0f, overscrollY),
        animationSpec = tween(durationMillis = 120),
        label = "overscroll",
    )
    var tapAt by remember { mutableStateOf<Offset?>(null) }
    // Throttle for the "the AI is driving" hint: a tap that silently does nothing reads as broken
    var lastControlHintAt by remember { mutableStateOf(0L) }
    val tapAlpha = animateFloatAsState(if (tapAt != null) 1f else 0f, tween(180), label = "tap")
    var flingJob by remember { mutableStateOf<Job?>(null) }

    val pulseTransition = rememberInfiniteTransition(label = "agentCursor")
    val agentPulse by pulseTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "pulse",
    )

    LaunchedEffect(tapAt) {
        if (tapAt != null) {
            delay(220)
            tapAt = null
        }
    }

    LaunchedEffect(canvasSize, session?.id, session?.viewport?.mobile) {
        if (canvasSize.width > 120 && canvasSize.height > 120 && session != null) {
            vm.syncBrowserViewportToCanvas(canvasSize.width, canvasSize.height)
        }
    }

    val recentAgentAction = session?.lastAction?.takeIf {
        it.actor == "agent" && vm.serverNow() - it.at in -5_000L..4_500L
    }

    Box(
        modifier = modifier
            .background(SurfaceHigh, RoundedCornerShape(10.dp))
            .clipToBounds()
            .onSizeChanged { canvasSize = it }
            // zoom/pan are read live from `vm`; keying on them restarted the detector mid-gesture
            .pointerInput(viewport, canvasSize, canControl) {
                detectTapGestures(
                    onPress = { point ->
                        // The click waits out the double-tap window; the ring must not
                        if (canControl) tapAt = point
                    },
                    onDoubleTap = { point ->
                        flingJob?.cancel()
                        if (vm.browserZoom > 1.05f) {
                            vm.resetBrowserZoom()
                        } else {
                            val targetZoom = 2f
                            val cx = canvasSize.width / 2f
                            val cy = canvasSize.height / 2f
                            val rawPan = Offset((cx - point.x) * (targetZoom - 1f), (cy - point.y) * (targetZoom - 1f))
                            vm.setBrowserZoomAndPan(targetZoom, clampBrowserPan(rawPan, canvasSize, viewport, targetZoom))
                        }
                    },
                    onTap = { point ->
                        if (!canControl) {
                            val now = SystemClock.uptimeMillis()
                            if (hasSession && now - lastControlHintAt > 3_000) {
                                lastControlHintAt = now
                                vm.showToast("AI 正在操作浏览器，点「接管操作」后即可手动点击")
                            }
                            return@detectTapGestures
                        }
                        flingJob?.cancel()
                        mapCanvasTouchToViewport(point, canvasSize, viewport, vm.browserZoom, vm.browserPanOffset)
                            ?.let { (vx, vy) ->
                                tapAt = point
                                vm.browserClick(vx, vy, "left")
                            }
                    },
                    onLongPress = { point ->
                        if (!hasSession) return@detectTapGestures
                        flingJob?.cancel()
                        mapCanvasTouchToViewport(point, canvasSize, viewport, vm.browserZoom, vm.browserPanOffset)
                            ?.let { (vx, vy) ->
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                tapAt = point
                                vm.inspectBrowserLongPress(vx, vy)
                            }
                    },
                )
            }
            .pointerInput(viewport, canvasSize, canControl) {
                var accScrollX = 0f
                var accScrollY = 0f
                var lastFlushMs = 0L

                fun flushScroll(force: Boolean) {
                    if (!canControl) return
                    val scale = browserScale(canvasSize, viewport) ?: return
                    if (!force && abs(accScrollX) < 24f && abs(accScrollY) < 24f) return
                    if (abs(accScrollX) <= 2f && abs(accScrollY) <= 2f) return
                    val effectiveScale = scale * max(1f, vm.browserZoom)
                    vm.browserScroll(-accScrollX / effectiveScale, -accScrollY / effectiveScale)
                    accScrollX = 0f
                    accScrollY = 0f
                    lastFlushMs = SystemClock.uptimeMillis()
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    flingJob?.cancel()
                    val velocityTracker = VelocityTracker()
                    velocityTracker.addPosition(down.uptimeMillis, down.position)
                    var moved = false
                    var pinchedOrMulti = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val pressedChanges = event.changes.filter { it.pressed }
                        if (pressedChanges.isEmpty()) break

                        val gestureZoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        val centroid = event.calculateCentroid(useCurrent = true)

                        if (pressedChanges.size >= 2) {
                            if (!moved) {
                                if (canControl) vm.beginBrowserDrag()
                                moved = true
                            }
                            pinchedOrMulti = true
                            if (abs(gestureZoom - 1f) > 0.008f) {
                                val oldZoom = vm.browserZoom
                                val newZoom = (oldZoom * gestureZoom).coerceIn(1f, 3f)
                                val ratio = newZoom / oldZoom
                                val cx = canvasSize.width / 2f
                                val cy = canvasSize.height / 2f
                                val focusShift = if (centroid != Offset.Unspecified) {
                                    Offset((centroid.x - cx) * (1f - ratio), (centroid.y - cy) * (1f - ratio))
                                } else {
                                    Offset.Zero
                                }
                                val nextPan = clampBrowserPan(
                                    vm.browserPanOffset * ratio + focusShift + pan,
                                    canvasSize,
                                    viewport,
                                    newZoom,
                                )
                                vm.setBrowserZoomAndPan(newZoom, nextPan)
                            } else if (canControl) {
                                // Two-finger parallel drag scrolls the webpage even while zoomed in!
                                accScrollX += pan.x
                                accScrollY += pan.y
                                if (SystemClock.uptimeMillis() - lastFlushMs >= 65L) flushScroll(force = false)
                            }
                            event.changes.forEach { it.consume() }
                            continue
                        }

                        val primary = pressedChanges.first()
                        velocityTracker.addPosition(primary.uptimeMillis, primary.position)

                        if (!moved && pan.getDistance() <= viewConfiguration.touchSlop) continue
                        if (!moved) {
                            if (canControl) vm.beginBrowserDrag()
                            moved = true
                        }

                        if (vm.browserZoom > 1.02f) {
                            // Zoomed mode: single-finger freely pans the magnified viewport to any corner!
                            val nextPan = clampBrowserPan(
                                vm.browserPanOffset + pan,
                                canvasSize,
                                viewport,
                                vm.browserZoom,
                            )
                            vm.setBrowserZoomAndPan(vm.browserZoom, nextPan)
                        } else if (canControl) {
                            // 1x mode: single-finger smoothly scrolls the remote webpage
                            accScrollX += pan.x
                            accScrollY += pan.y
                            overscrollY = (overscrollY + pan.y * 0.18f).coerceIn(-22f, 22f)
                            if (SystemClock.uptimeMillis() - lastFlushMs >= 65L) flushScroll(force = false)
                        }
                        event.changes.forEach { it.consume() }
                    }

                    overscrollY = 0f
                    if (moved && !pinchedOrMulti && vm.browserZoom <= 1.02f && canControl) {
                        flushScroll(force = true)
                        val velocity = velocityTracker.calculateVelocity()
                        val vy = velocity.y.coerceIn(-4_800f, 4_800f)
                        val scale = browserScale(canvasSize, viewport)
                        if (scale != null && abs(vy) > 340f) {
                            flingJob = scope.launch {
                                var stepVy = vy * 0.11f
                                repeat(4) {
                                    delay(55)
                                    if (abs(stepVy) < 18f) return@launch
                                    vm.browserScroll(0f, -stepVy / scale)
                                    stepVy *= 0.58f
                                }
                                vm.endBrowserDrag()
                            }
                        } else {
                            vm.endBrowserDrag()
                        }
                    } else if (moved && canControl) {
                        flushScroll(force = true)
                        vm.endBrowserDrag()
                    }
                    accScrollX = 0f
                    accScrollY = 0f
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            val activeTranslation = panOffset + animatedOverscroll
            Image(
                bitmap = frame,
                contentDescription = "浏览器实时画面",
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = zoom,
                        scaleY = zoom,
                        translationX = activeTranslation.x,
                        translationY = activeTranslation.y,
                    ),
                contentScale = ContentScale.Fit,
            )

            // User tap ripple + AI live cursor target overlay
            val primaryColor = MaterialTheme.colorScheme.primary
            Canvas(modifier = Modifier.fillMaxSize()) {
                tapAt?.let { mark ->
                    val tapRadius = 24.dp.toPx()
                    drawCircle(
                        color = Color.White.copy(alpha = 0.28f * tapAlpha.value),
                        radius = tapRadius,
                        center = mark,
                    )
                    drawCircle(
                        color = primaryColor.copy(alpha = 0.75f * tapAlpha.value),
                        radius = tapRadius,
                        center = mark,
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                }

                if (recentAgentAction?.x != null && recentAgentAction.y != null) {
                    mapViewportToCanvasPoint(
                        recentAgentAction.x.toFloat(),
                        recentAgentAction.y.toFloat(),
                        canvasSize,
                        viewport,
                        zoom,
                        activeTranslation,
                    )?.let { aiPoint ->
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.24f),
                            radius = 28.dp.toPx() * agentPulse,
                            center = aiPoint,
                        )
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.9f),
                            radius = 20.dp.toPx() * agentPulse,
                            center = aiPoint,
                            style = Stroke(width = 2.5.dp.toPx()),
                        )
                        drawCircle(
                            color = primaryColor,
                            radius = 5.dp.toPx(),
                            center = aiPoint,
                        )
                    }
                }

                // Subtle right-edge scroll position thumb on long documents
                if (session != null && session.scrollHeight > viewport.height * 1.15f && size.height > 80f) {
                    val totalH = session.scrollHeight.toFloat().coerceAtLeast(1f)
                    val viewH = viewport.height.toFloat().coerceAtLeast(1f)
                    val thumbRatio = (viewH / totalH).coerceIn(0.06f, 0.9f)
                    val thumbH = size.height * thumbRatio
                    val maxScroll = (totalH - viewH).coerceAtLeast(1f)
                    val progress = (session.scrollY.toFloat() / maxScroll).coerceIn(0f, 1f)
                    val thumbTop = (size.height - thumbH) * progress
                    drawRoundRect(
                        color = primaryColor.copy(alpha = 0.55f),
                        topLeft = Offset(size.width - 5.dp.toPx(), thumbTop),
                        size = androidx.compose.ui.geometry.Size(3.5.dp.toPx(), thumbH),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                }
            }

            if (canControl && session != null && session.scrollY > viewport.height && zoom <= 1.05f) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.62f),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .clickable { vm.scrollBrowserToTop() },
                ) {
                    Text(
                        text = "⬆ 顶部",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            if (zoom > 1.05f) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.62f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clickable { vm.resetBrowserZoom() },
                ) {
                    Text(
                        text = "${String.format(Locale.US, "%.1f", zoom)}x · 双指滚页 / 点此还原",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            if (recentAgentAction != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.68f),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(10.dp),
                ) {
                    Text(
                        text = "🤖 ${recentAgentAction.summary}",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        } else if (!hasSession && !vm.browserBusy) {
            BrowserQuickStartOverlay(
                vm = vm,
                hasSession = false,
                canNavigate = true,
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text("正在连接高清浏览器画面…", color = TextSecondary)
                if (hasSession && vm.browserError != null) {
                    QuietButton(text = "立即重试", onClick = { vm.retryBrowserStream() })
                }
            }
        }

        if (hasSession && !vm.browserBusy && session?.status == "ready" && cleanBrowserUrl(session.url).isEmpty() && vm.browserUrl.isBlank()) {
            BrowserQuickStartOverlay(
                vm = vm,
                hasSession = true,
                canNavigate = canControl,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

internal fun browserScale(canvas: IntSize, viewport: BrowserViewport): Float? {
    if (canvas.width <= 0 || canvas.height <= 0 || viewport.width <= 0 || viewport.height <= 0) return null
    val scale = min(canvas.width.toFloat() / viewport.width, canvas.height.toFloat() / viewport.height)
    return scale.takeIf { it > 0f }
}

internal fun clampBrowserPan(
    pan: Offset,
    canvas: IntSize,
    viewport: BrowserViewport,
    zoom: Float,
): Offset {
    if (zoom <= 1.01f || canvas.width <= 0 || canvas.height <= 0) return Offset.Zero
    val scale = browserScale(canvas, viewport) ?: return Offset.Zero
    val fittedW = viewport.width * scale * zoom
    val fittedH = viewport.height * scale * zoom
    val maxX = max(0f, (fittedW - canvas.width) / 2f + 24f)
    val maxY = max(0f, (fittedH - canvas.height) / 2f + 24f)
    return Offset(pan.x.coerceIn(-maxX, maxX), pan.y.coerceIn(-maxY, maxY))
}

/** Maps a screen touch coordinate onto server viewport `(x, y)` accounting for zoom & 2D pan. */
internal fun mapCanvasTouchToViewport(
    touch: Offset,
    canvas: IntSize,
    viewport: BrowserViewport,
    zoom: Float,
    pan: Offset,
): Pair<Float, Float>? {
    val scale = browserScale(canvas, viewport) ?: return null
    val cx = canvas.width / 2f
    val cy = canvas.height / 2f
    val unzoomedX = (touch.x - pan.x - cx) / zoom + cx
    val unzoomedY = (touch.y - pan.y - cy) / zoom + cy
    val left = (canvas.width - viewport.width * scale) / 2f
    val top = (canvas.height - viewport.height * scale) / 2f
    if (
        unzoomedX < left ||
        unzoomedY < top ||
        unzoomedX > left + viewport.width * scale ||
        unzoomedY > top + viewport.height * scale
    ) {
        return null
    }
    val vx = ((unzoomedX - left) / scale).coerceIn(0f, (viewport.width - 1).toFloat())
    val vy = ((unzoomedY - top) / scale).coerceIn(0f, (viewport.height - 1).toFloat())
    return vx to vy
}

/** Maps a server viewport `(x, y)` coordinate onto the phone's canvas for AI cursor rendering. */
internal fun mapViewportToCanvasPoint(
    vx: Float,
    vy: Float,
    canvas: IntSize,
    viewport: BrowserViewport,
    zoom: Float,
    pan: Offset,
): Offset? {
    val scale = browserScale(canvas, viewport) ?: return null
    val left = (canvas.width - viewport.width * scale) / 2f
    val top = (canvas.height - viewport.height * scale) / 2f
    val baseX = left + vx * scale
    val baseY = top + vy * scale
    val cx = canvas.width / 2f
    val cy = canvas.height / 2f
    return Offset((baseX - cx) * zoom + cx + pan.x, (baseY - cy) * zoom + cy + pan.y)
}
