package cz.pizavo.omnisign.lumo.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.debugInspectorInfo
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.PopupPositionProvider
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.lumo.components.TooltipDefaults.SpacingBetweenTooltipAndAnchor
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TooltipBox(
	modifier: Modifier = Modifier,
	positionProvider: PopupPositionProvider = rememberTooltipPositionProvider(),
	tooltip: @Composable TooltipScope.() -> Unit,
	state: TooltipState = rememberTooltipState(),
	focusable: Boolean = true,
	enableUserInput: Boolean = true,
	content: @Composable () -> Unit,
) {
	val transition = rememberTransition(state.transition, label = "tooltip transition")
	val anchorBounds: MutableState<LayoutCoordinates?> = remember { mutableStateOf(null) }
	val scope = remember { DefaultTooltipScope { anchorBounds.value } }
	
	val wrappedContent: @Composable () -> Unit = {
		Box(modifier = Modifier.onGloballyPositioned { anchorBounds.value = it }) {
			content()
		}
	}
	
	BasicTooltipBox(
		positionProvider = positionProvider,
		tooltip = {
			Box(Modifier.animateTooltip(transition)) {
				scope.tooltip()
			}
		},
		focusable = focusable,
		enableUserInput = enableUserInput,
		state = state,
		modifier = modifier,
		content = wrappedContent,
	)
}

/**
 * The bubble of a tooltip, with a caret that points at its anchor.
 *
 * @param modifier Modifier applied to the bubble.
 * @param caretSize The width of the caret's base and how far its tip reaches; [DpSize.Unspecified] draws no caret.
 * @param maxWidth The widest the bubble grows before its content wraps.
 * @param shape The shape of the bubble.
 * @param containerColor The colour of the bubble and its caret.
 * @param shadowElevation The elevation of the bubble's shadow.
 * @param placement The side of its anchor on which the tooltip's [TooltipBox] puts it, which has to be the
 *   [TooltipPlacement] given to [rememberTooltipPositionProvider], so that the caret leaves the edge that faces the
 *   anchor: the bottom or top edge for [TooltipPlacement.Top], a side edge, level with the anchor, otherwise.
 * @param content The content of the bubble.
 */
@Composable
fun TooltipScope.Tooltip(
	modifier: Modifier = Modifier,
	caretSize: DpSize = TooltipDefaults.CaretSize,
	maxWidth: Dp = TooltipDefaults.MaxWidth,
	shape: Shape = TooltipDefaults.Shape,
	containerColor: Color = LumoTheme.colors.surface,
	shadowElevation: Dp = TooltipDefaults.ShadowElevation,
	placement: TooltipPlacement = TooltipPlacement.Top,
	content: @Composable () -> Unit,
) {
	val drawCaretModifier =
		if (caretSize.isSpecified) {
			val density = LocalDensity.current
			val windowContainerSize = LocalWindowInfo.current.containerSize
			Modifier
				.drawCaret { anchorLayoutCoordinates ->
					drawCaretWithPath(
						density,
						windowContainerSize,
						containerColor,
						caretSize,
						placement,
						anchorLayoutCoordinates,
					)
				}
				.then(modifier)
		} else {
			modifier
		}
	
	Surface(
		modifier = drawCaretModifier,
		shape = shape,
		color = containerColor,
		shadowElevation = shadowElevation,
	) {
		Box(
			modifier =
				Modifier
					.sizeIn(
						minWidth = TooltipDefaults.MinWidth,
						maxWidth = maxWidth,
						minHeight = TooltipDefaults.MinHeight,
					)
					.padding(TooltipDefaults.ContentPadding),
		) {
			content()
		}
	}
}

sealed interface TooltipScope {
	fun Modifier.drawCaret(draw: CacheDrawScope.(LayoutCoordinates?) -> DrawResult): Modifier
}

internal class DefaultTooltipScope(val getAnchorBounds: () -> LayoutCoordinates?) : TooltipScope {
	override fun Modifier.drawCaret(
		draw: CacheDrawScope.(LayoutCoordinates?) -> DrawResult,
	): Modifier = this.drawWithCache { draw(getAnchorBounds()) }
}

@OptIn(ExperimentalFoundationApi::class)
interface TooltipState : BasicTooltipState {
	val transition: MutableTransitionState<Boolean>
}

@Stable
private class TooltipStateImpl(
	initialIsVisible: Boolean,
	override val isPersistent: Boolean,
	private val mutatorMutex: MutatorMutex,
) : TooltipState {
	override val transition: MutableTransitionState<Boolean> = MutableTransitionState(initialIsVisible)
	private var job: CancellableContinuation<Unit>? = null
	
	override val isVisible: Boolean
		get() = transition.currentState || transition.targetState
	
	@OptIn(ExperimentalFoundationApi::class)
	override suspend fun show(mutatePriority: MutatePriority) {
		val cancellableShow: suspend () -> Unit = {
			suspendCancellableCoroutine { continuation ->
				transition.targetState = true
				job = continuation
			}
		}
		
		mutatorMutex.mutate(mutatePriority) {
			try {
				if (isPersistent) {
					cancellableShow()
				} else {
					withTimeout(TooltipDefaults.ShowDuration.milliseconds) { cancellableShow() }
				}
			} finally {
				if (mutatePriority != MutatePriority.PreventUserInput) {
					dismiss()
				}
			}
		}
	}
	
	override fun dismiss() {
		transition.targetState = false
	}
	
	override fun onDispose() {
		job?.cancel()
	}
}

object TooltipDefaults {
	/**
	 * How long a non-persistent tooltip stays visible before it auto-dismisses,
	 * in milliseconds. Applies app-wide via [rememberTooltipState]. Kept
	 * deliberately long so users have time to read longer hints; moving the
	 * pointer away still dismisses the tooltip earlier.
	 */
	val ShowDuration: Long = 30_000L

	val CaretSize = DpSize(12.dp, 6.dp)
	val MaxWidth = 300.dp
	val ShadowElevation = 4.dp
	val SpacingBetweenTooltipAndAnchor = 4.dp
	val MinHeight = 24.dp
	val MinWidth = 40.dp
	val PlainTooltipVerticalPadding = 4.dp
	val PlainTooltipHorizontalPadding = 8.dp
	val ContentPadding = PaddingValues(PlainTooltipHorizontalPadding, PlainTooltipVerticalPadding)
	val Shape = RoundedCornerShape(4.dp)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun rememberTooltipState(
	initialIsVisible: Boolean = false,
	isPersistent: Boolean = false,
	mutatorMutex: MutatorMutex = BasicTooltipDefaults.GlobalMutatorMutex,
): TooltipState =
	remember(isPersistent, mutatorMutex) {
		TooltipStateImpl(
			initialIsVisible = initialIsVisible,
			isPersistent = isPersistent,
			mutatorMutex = mutatorMutex,
		)
	}

@Composable
fun rememberTooltipPositionProvider(
	spacingBetweenTooltipAndAnchor: Dp = SpacingBetweenTooltipAndAnchor,
): PopupPositionProvider {
	val tooltipAnchorSpacing =
		with(LocalDensity.current) {
			spacingBetweenTooltipAndAnchor.roundToPx()
		}
	return remember(tooltipAnchorSpacing) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset {
				var x = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
				if (x < 0) {
					x = anchorBounds.left
				} else if (x + popupContentSize.width > windowSize.width) {
					x = anchorBounds.right - popupContentSize.width
				}
				
				var y = anchorBounds.top - popupContentSize.height - tooltipAnchorSpacing
				if (y < 0) y = anchorBounds.bottom + tooltipAnchorSpacing
				return IntOffset(x, y)
			}
		}
	}
}

/**
 * Preferred edge on which a tooltip should appear relative to its anchor.
 */
enum class TooltipPlacement {
	/** Above the anchor (default behaviour). */
	Top,
	
	/** To the trailing side of the anchor (right in LTR). */
	End,
	
	/** To the leading side of the anchor (left in LTR). */
	Start,
}

/**
 * Creates a [PopupPositionProvider] that places the tooltip on the given [placement] edge.
 *
 * Falls back to the opposite side when there is not enough room.
 *
 * @param placement Preferred edge relative to the anchor.
 * @param spacingBetweenTooltipAndAnchor Gap between the anchor bounds and the tooltip popup.
 */
@Composable
fun rememberTooltipPositionProvider(
	placement: TooltipPlacement,
	spacingBetweenTooltipAndAnchor: Dp = SpacingBetweenTooltipAndAnchor,
): PopupPositionProvider {
	val spacing = with(LocalDensity.current) { spacingBetweenTooltipAndAnchor.roundToPx() }
	return remember(placement, spacing) {
		object : PopupPositionProvider {
			override fun calculatePosition(
				anchorBounds: IntRect,
				windowSize: IntSize,
				layoutDirection: LayoutDirection,
				popupContentSize: IntSize,
			): IntOffset = when (placement) {
				TooltipPlacement.Top -> {
					val x = (anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2)
						.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
					var y = anchorBounds.top - popupContentSize.height - spacing
					if (y < 0) y = anchorBounds.bottom + spacing
					IntOffset(x, y)
				}
				
				TooltipPlacement.End -> {
					val isLtr = layoutDirection == LayoutDirection.Ltr
					val y = (anchorBounds.top + (anchorBounds.height - popupContentSize.height) / 2)
						.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0))
					val preferred = if (isLtr) anchorBounds.right + spacing
					else anchorBounds.left - popupContentSize.width - spacing
					val fallback = if (isLtr) anchorBounds.left - popupContentSize.width - spacing
					else anchorBounds.right + spacing
					val x = if (isLtr) {
						if (preferred + popupContentSize.width <= windowSize.width) preferred else fallback
					} else {
						if (preferred >= 0) preferred else fallback
					}
					IntOffset(x, y)
				}
				
				TooltipPlacement.Start -> {
					val isLtr = layoutDirection == LayoutDirection.Ltr
					val y = (anchorBounds.top + (anchorBounds.height - popupContentSize.height) / 2)
						.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0))
					val preferred = if (isLtr) anchorBounds.left - popupContentSize.width - spacing
					else anchorBounds.right + spacing
					val fallback = if (isLtr) anchorBounds.right + spacing
					else anchorBounds.left - popupContentSize.width - spacing
					val x = if (isLtr) {
						if (preferred >= 0) preferred else fallback
					} else {
						if (preferred + popupContentSize.width <= windowSize.width) preferred else fallback
					}
					IntOffset(x, y)
				}
			}
		}
	}
}

internal fun Modifier.animateTooltip(transition: Transition<Boolean>): Modifier =
	composed(
		inspectorInfo =
			debugInspectorInfo {
				name = "animateTooltip"
				properties["transition"] = transition
			},
	) {
		val inOutScaleAnimationSpec = tween<Float>(durationMillis = 100, easing = FastOutLinearInEasing)
		val inOutAlphaAnimationSpec = tween<Float>(durationMillis = 50, easing = FastOutSlowInEasing)
		
		val scale by transition.animateFloat(
			transitionSpec = { inOutScaleAnimationSpec },
			label = "tooltip transition: scaling",
		) {
			if (it) 1f else 0.8f
		}
		
		val alpha by transition.animateFloat(
			transitionSpec = { inOutAlphaAnimationSpec },
			label = "tooltip transition: alpha",
		) {
			if (it) 1f else 0f
		}
		
		this.graphicsLayer(scaleX = scale, scaleY = scale, alpha = alpha)
	}

/**
 * Draws the tooltip's content with a caret of [caretSize] in [containerColor] that points at the anchor laid out at
 * [anchorLayoutCoordinates]: from the tooltip's bottom or top edge for [TooltipPlacement.Top], and from the edge
 * that [sideCaretCorners] picks for a tooltip put beside its anchor. Nothing is drawn while the anchor has not been
 * laid out.
 */
private fun CacheDrawScope.drawCaretWithPath(
	density: Density,
	windowContainerSize: IntSize,
	containerColor: Color,
	caretSize: DpSize,
	placement: TooltipPlacement,
	anchorLayoutCoordinates: LayoutCoordinates?,
): DrawResult {
	val path = Path()
	
	if (anchorLayoutCoordinates != null) {
		val caretHeightPx: Int
		val caretWidthPx: Int
		val screenWidthPx: Int
		val tooltipAnchorSpacing: Int
		with(density) {
			caretHeightPx = caretSize.height.roundToPx()
			caretWidthPx = caretSize.width.roundToPx()
			screenWidthPx = windowContainerSize.width
			tooltipAnchorSpacing = SpacingBetweenTooltipAndAnchor.roundToPx()
		}
		val anchorBounds = anchorLayoutCoordinates.boundsInWindow()
		val anchorLeft = anchorBounds.left
		val anchorRight = anchorBounds.right
		val anchorTop = anchorBounds.top
		val anchorMid = (anchorRight + anchorLeft) / 2
		val anchorWidth = anchorRight - anchorLeft
		val tooltipWidth = this.size.width
		val tooltipHeight = this.size.height
		val isCaretTop = anchorTop - tooltipHeight - tooltipAnchorSpacing < 0
		val caretY =
			if (isCaretTop) {
				0f
			} else {
				tooltipHeight
			}
		
		var position: Offset =
			if (anchorLeft - tooltipWidth / 2 + anchorWidth / 2 <= 0) {
				Offset(anchorMid, caretY)
			} else if (anchorRight + tooltipWidth / 2 - anchorWidth / 2 >= screenWidthPx) {
				val anchorMidFromRightScreenEdge = screenWidthPx - anchorMid
				val caretX = tooltipWidth - anchorMidFromRightScreenEdge
				Offset(caretX, caretY)
			} else {
				Offset(tooltipWidth / 2, caretY)
			}
		if (anchorMid - tooltipWidth / 2 < 0) {
			position = Offset(anchorMid - anchorLeft, caretY)
		} else if (anchorMid + tooltipWidth / 2 > screenWidthPx) {
			position = Offset(anchorMid - (anchorRight - tooltipWidth), caretY)
		}
		
		val sideCaret = sideCaretCorners(
			placement = placement,
			layoutDirection = layoutDirection,
			anchorBounds = anchorBounds,
			tooltipSize = size,
			windowSize = windowContainerSize,
			caretWidthPx = caretWidthPx,
			caretHeightPx = caretHeightPx,
			spacingPx = tooltipAnchorSpacing,
		)
		
		if (sideCaret != null) {
			path.apply {
				moveTo(x = sideCaret[0].x, y = sideCaret[0].y)
				lineTo(x = sideCaret[1].x, y = sideCaret[1].y)
				lineTo(x = sideCaret[2].x, y = sideCaret[2].y)
				close()
			}
		} else if (isCaretTop) {
			path.apply {
				moveTo(x = position.x, y = position.y)
				lineTo(x = position.x + caretWidthPx / 2, y = position.y)
				lineTo(x = position.x, y = position.y - caretHeightPx)
				lineTo(x = position.x - caretWidthPx / 2, y = position.y)
				close()
			}
		} else {
			path.apply {
				moveTo(x = position.x, y = position.y)
				lineTo(x = position.x + caretWidthPx / 2, y = position.y)
				lineTo(x = position.x, y = position.y + caretHeightPx.toFloat())
				lineTo(x = position.x - caretWidthPx / 2, y = position.y)
				close()
			}
		}
	}
	
	return onDrawWithContent {
		if (anchorLayoutCoordinates != null) {
			drawContent()
			drawPath(path = path, color = containerColor)
		}
	}
}

/**
 * The corners of the caret by which a tooltip put beside its anchor points at it, in the tooltip's own coordinates:
 * one end of the caret's base, its tip, and the other end of its base. The base lies on the edge that faces the
 * anchor, level with the anchor's middle, and the tip reaches [caretHeightPx] beyond it.
 *
 * The tooltip sits where [rememberTooltipPositionProvider] puts it: on the side that [placement] names for
 * [layoutDirection], or on the other side where it does not fit into the window there, and level with the anchor's
 * middle as far as the window lets it.
 *
 * @param anchorBounds The anchor's bounds in the window.
 * @param tooltipSize The size of the tooltip's bubble.
 * @param windowSize The size of the window the tooltip is placed in.
 * @param caretWidthPx The width of the caret's base.
 * @param caretHeightPx How far the caret's tip reaches beyond the bubble's edge.
 * @param spacingPx The gap the position provider leaves between the anchor and the tooltip.
 * @return The three corners, or `null` for [TooltipPlacement.Top], whose caret leaves the bubble's bottom or top edge.
 */
internal fun sideCaretCorners(
	placement: TooltipPlacement,
	layoutDirection: LayoutDirection,
	anchorBounds: Rect,
	tooltipSize: Size,
	windowSize: IntSize,
	caretWidthPx: Int,
	caretHeightPx: Int,
	spacingPx: Int,
): List<Offset>? {
	if (placement == TooltipPlacement.Top) return null
	val prefersRight = (placement == TooltipPlacement.End) == (layoutDirection == LayoutDirection.Ltr)
	val sitsRight = if (prefersRight) {
		anchorBounds.right + spacingPx + tooltipSize.width <= windowSize.width
	} else {
		anchorBounds.left - spacingPx - tooltipSize.width < 0
	}
	val tooltipTop = (anchorBounds.center.y - tooltipSize.height / 2)
		.coerceIn(0f, (windowSize.height - tooltipSize.height).coerceAtLeast(0f))
	val middle = anchorBounds.center.y - tooltipTop
	val edge = if (sitsRight) 0f else tooltipSize.width
	val tip = if (sitsRight) edge - caretHeightPx else edge + caretHeightPx
	return listOf(
		Offset(edge, middle - caretWidthPx / 2f),
		Offset(tip, middle),
		Offset(edge, middle + caretWidthPx / 2f),
	)
}


@Preview
@Composable
fun PlainTooltipWithCaret() {
	val tooltipState = rememberTooltipState(isPersistent = true)
	Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
		TooltipBox(
			tooltip = {
				Tooltip {
					BasicText(
						text = "This is a tooltip",
					)
				}
			},
			state = tooltipState,
		) {
			Box(
				modifier =
					Modifier
						.size(40.dp)
						.background(Color.Blue),
			)
		}
	}
}
