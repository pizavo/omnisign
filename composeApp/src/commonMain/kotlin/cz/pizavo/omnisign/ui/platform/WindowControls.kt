package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Callback invoked by toolbar-drag spacers whenever their layout position or
 * size changes.
 *
 * Each spacer passes a unique [String] key and its [LayoutCoordinates].
 * Where JBR's custom title bar is installed on the desktop window, as on
 * Windows and macOS, the implementation stores the bounds of every registered
 * drag area, and a timer polling the pointer every few milliseconds calls
 * `CustomTitleBar.forceHitTest(false)` while the cursor is inside **any** of
 * them — giving the OS full native title-bar behavior (drag with snap-assist,
 * double-click maximize, right-click system menu). Elsewhere, as on Linux and
 * on the web, the value is `null` and the spacers rely on
 * [LocalWindowDragModifier] alone.
 */
val LocalDragAreaCallback = staticCompositionLocalOf<((String, LayoutCoordinates) -> Unit)?> { null }

/**
 * [Modifier] that makes a composable behave as a window drag handle.
 *
 * On JVM desktop it takes one of three forms:
 * - **Linux with the custom title bar** (the undecorated window the toolbar
 *   heads): a press starts a move by the window manager through JBR's
 *   `WindowMove`, with edge snapping, and a double-tap toggles maximize /
 *   restore. Where `WindowMove` is not available, as on a native Wayland
 *   session, it is the Compose-level fallback below.
 * - **A window JBR's custom title bar is installed on**, as on Windows and
 *   macOS: a no-op [Modifier], because the OS drags the window itself over
 *   the areas registered through [LocalDragAreaCallback].
 * - **Any other window**, such as one under Linux's native title bar: a
 *   Compose-level fallback whose drag gestures call `Window.setLocation` and
 *   whose double-tap toggles maximize / restore.
 *
 * On non-desktop platforms (e.g., Wasm) the default value is an empty
 * [Modifier] (no-op).
 */
val LocalWindowDragModifier = staticCompositionLocalOf<Modifier> { Modifier }

/**
 * Height of the custom title bar area in [Dp].
 *
 * On JVM desktop this matches the height set on the JBR `CustomTitleBar` so that
 * the Compose toolbar and the native window-control buttons are always the same size.
 * Default is `40.dp`.
 */
val LocalTitleBarHeight = staticCompositionLocalOf { 40.dp }

/**
 * Right-side inset in **AWT logical pixels** reserved for native window controls
 * (minimize, maximize, close) rendered by the JBR custom title bar.
 *
 * On Compose Desktop, AWT logical pixels correspond directly to dp, so the
 * toolbar converts this value with [Float.dp]. Default is `0f` (no inset).
 */
val LocalTitleBarRightInset = staticCompositionLocalOf { 0f }

/**
 * Left-side inset in **AWT logical pixels** reserved for native window controls
 * rendered by the JBR custom title bar — on macOS these are the traffic-light
 * buttons (close / minimize / zoom). Toolbar content must not be placed behind
 * this region.
 *
 * On Compose Desktop, AWT logical pixels correspond directly to dp, so the
 * toolbar converts this value with [Float.dp]. Default is `0f` (no inset).
 */
val LocalTitleBarLeftInset = staticCompositionLocalOf { 0f }

/**
 * Whether the current host platform is macOS.
 *
 * Set once at startup from `System.getProperty("os.name")` on JVM desktop and
 * defaults to `false` on all other platforms (web, etc.). Used by toolbar
 * composables to apply platform-adaptive layout (e.g., logo placement) without
 * depending on transient inset values that change during fullscreen transitions.
 */
val LocalIsMacOs = staticCompositionLocalOf { false }

/**
 * Additional top padding in [Dp] that the toolbar must add above its interactive
 * content.
 *
 * On macOS full-screen this value is animated between `0.dp` and the height of
 * the OS auto-hiding title bar whenever the cursor approaches the top of the
 * window. Therefore, ensuring the toolbar's interactive controls remain accessible when the
 * system title bar slides into view. Outside of macOS full-screen the value is
 * always `0.dp`.
 */
val LocalTitleBarTopPadding = staticCompositionLocalOf { 0.dp }

/**
 * Callback that informs the native title bar whether the application background
 * is dark so the OS can render window-control icons (minimize, maximize, close)
 * with an appropriate contrast color.
 *
 * On JVM desktop this sets the JBR `controls.dark` property on the `CustomTitleBar`.
 * On other platforms the default value is `null` and callers skip the call.
 *
 * Pass `true` when the title bar area has a dark background (so the OS renders
 * light-colored icons) and `false` for a light background.
 */
val LocalTitleBarDarkControls = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

/**
 * Composable slot for custom window-control buttons (minimize, maximize/restore, close).
 *
 * `null` (the default) means the OS provides native window controls — either via the
 * native title bar or via JBR's Custom Title Bar API. When non-null the slot is
 * invoked at the trailing end of [cz.pizavo.omnisign.ui.layout.IslandToolbar].
 *
 * On JVM desktop with Linux the value is always set to a composable that renders
 * minimize / maximize / restore / close icon buttons backed by AWT `Frame` calls,
 * because JBR's Custom Title Bar on X11 does not provide native window-control
 * buttons on undecorated frames.
 */
val LocalWindowControls = staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

