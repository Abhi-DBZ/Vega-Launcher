package com.quicklauncher.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A short message at the bottom of Vega, with an optional action such as Undo. */
object VegaMessage {
    class Item(val id: Long, val text: String, val action: String?, val onAction: (() -> Unit)?)

    var current by mutableStateOf<Item?>(null)
        private set
    private var nextId = 0L

    /** Call on the main thread. A new message replaces the one on screen. */
    fun show(text: String, action: String? = null, onAction: (() -> Unit)? = null) {
        current = Item(++nextId, text, action, onAction)
    }

    fun clear(id: Long) {
        if (current?.id == id) current = null
    }
}

/** Draws the current [VegaMessage]; placed last on the screen so it sits above everything. */
@Composable
fun VegaMessageHost() {
    val item = VegaMessage.current ?: return
    LaunchedEffect(item.id) {
        delay(if (item.action != null) 6000L else 3000L)
        VegaMessage.clear(item.id)
    }
    val glass = rememberSheetGlass()
    val bg = if (glass) Color(0xF21C1C22) else MaterialTheme.colorScheme.inverseSurface
    val ink = if (glass) Glass.Ink else MaterialTheme.colorScheme.inverseOnSurface
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 92.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = bg,
            contentColor = ink,
            border = if (glass) BorderStroke(1.dp, Glass.Edge) else null,
            shadowElevation = 6.dp,
            modifier = Modifier
                .widthIn(max = 480.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        ) {
            Row(
                modifier = Modifier.padding(start = 18.dp, end = if (item.action != null) 6.dp else 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ink,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(vertical = 14.dp)
                )
                if (item.action != null) {
                    Text(
                        text = item.action,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = ink,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clip(CircleShape)
                            .clickable {
                                VegaMessage.clear(item.id)
                                item.onAction?.invoke()
                            }
                            .padding(horizontal = 14.dp, vertical = 14.dp)
                    )
                }
            }
        }
    }
}

/**
 * True when the picked accent is too dark to read as text or thin icons on a dark surface
 * (Navy, Plum, Maroon...). The accent itself is never changed: such accents are used as a
 * filled colour, and text and lone icons turn to the normal text colour instead.
 */
internal fun isDimAccent(accent: Color, surface: Color): Boolean {
    val s = surface.luminance()
    if (s > 0.2f) return false
    val a = accent.luminance()
    val hi = maxOf(a, s)
    val lo = minOf(a, s)
    return (hi + 0.05f) / (lo + 0.05f) < 3f
}

@Composable
private fun rememberDimAccent(): Boolean {
    val cs = MaterialTheme.colorScheme
    return remember(cs.primary, cs.surface) { isDimAccent(cs.primary, cs.surface) }
}

/** The accent for text and lone icons; the text colour where the accent is too dark to read. */
@Composable
internal fun accentInk(): Color =
    if (rememberDimAccent()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary

/** Fill of the small round icon backgrounds: a light accent tint, or the full accent when it is very dark. */
@Composable
internal fun accentTint(alpha: Float = 0.14f): Color =
    if (rememberDimAccent()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = alpha)

/** Icon colour on top of [accentTint]. */
@Composable
internal fun onAccentTint(): Color =
    if (rememberDimAccent()) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary

/** Material's text button, readable with every accent (see [accentInk]). */
@Composable
internal fun TextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit
) {
    androidx.compose.material3.TextButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = accentInk()),
        content = content
    )
}

/** The card of a pop-up or sheet: a frosted panel in the Glass style, the plain raised card in Solid. */
@Composable
internal fun PanelSurface(
    glass: Boolean,
    shape: Shape,
    shadowElevation: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    MaybeGlass(glass) {
        Surface(
            shape = shape,
            color = if (glass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (glass) Glass.Ink else MaterialTheme.colorScheme.onSurface,
            tonalElevation = if (glass) 0.dp else 8.dp,
            shadowElevation = if (glass) 0.dp else shadowElevation,
            modifier = modifier.then(if (glass) Modifier.glassPanel(shape) else Modifier),
            content = content
        )
    }
}

/**
 * Drag a bottom sheet down by its handle: the sheet follows the finger through [anim]
 * (1 = open, 0 = gone) and closes when pulled past a quarter of its height or flicked.
 */
@Composable
internal fun Modifier.dragDownToClose(
    anim: Animatable<Float, AnimationVector1D>,
    sheetHeightPx: () -> Int,
    onClose: () -> Unit
): Modifier {
    val scope = rememberCoroutineScope()
    val close by rememberUpdatedState(onClose)
    val height by rememberUpdatedState(sheetHeightPx)
    val flickPx = with(LocalDensity.current) { 500.dp.toPx() }
    val state = rememberDraggableState { dy ->
        scope.launch {
            anim.snapTo((anim.value - dy / height().coerceAtLeast(1)).coerceIn(0f, 1f))
        }
    }
    return this.draggable(
        state = state,
        orientation = Orientation.Vertical,
        onDragStopped = { velocity ->
            if (velocity > flickPx || anim.value < 0.75f) {
                close()
            } else {
                scope.launch { anim.animateTo(1f, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMedium)) }
            }
        }
    )
}

/** One row of equal, thumb-sized segments, e.g. the tabs on the Look page. */
@Composable
internal fun <T> EqualSegments(
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(3.dp)
    ) {
        options.forEach { option ->
            val on = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(CircleShape)
                    .background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onSelect(option) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = labelOf(option),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** "1 folder", "2 folders". */
internal fun countOf(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"
