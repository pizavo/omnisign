package cz.pizavo.omnisign

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.jetbrains.JBR
import com.jetbrains.WindowDecorations
import com.jetbrains.WindowMove
import cz.pizavo.omnisign.data.service.RenewalNotifier
import cz.pizavo.omnisign.data.service.Pkcs11CacheInvalidator
import cz.pizavo.omnisign.data.service.Pkcs11WarmupService
import cz.pizavo.omnisign.data.service.SelfExecutableResolver
import cz.pizavo.omnisign.data.service.TrustedListRefreshScheduler
import cz.pizavo.omnisign.di.appModule
import cz.pizavo.omnisign.di.jvmRepositoryModule
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.RenewBatchUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import cz.pizavo.omnisign.ui.platform.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToImageBitmap
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatform.getKoin
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.MouseAdapter
import java.io.File
import java.util.Locale
import javax.swing.Timer
import kotlin.io.path.absolutePathString
import kotlin.system.exitProcess

/**
 * Resolved native log directory, set as a system property before Logback initializes.
 *
 * Top-level `val`s are initialized in declaration order, so placing this above the
 * [logger] property guarantees `omnisign.log.dir` is visible when SLF4J/Logback
 * reads `logback.xml`.
 */
private val LOG_DIR: String = resolveLogDir().also { System.setProperty("omnisign.log.dir", it) }

/**
 * Dedicated subdirectory for JVM HotSpot crash dumps (`hs_err_pid*.log`).
 *
 * Created eagerly so that `-XX:ErrorFile` paths used by child processes
 * (e.g. [cz.pizavo.omnisign.data.service.Pkcs11ProbeWorker]) always resolve to an
 * existing directory. Exposed as the `omnisign.crash.dir` system property.
 */
@Suppress("unused")
private val CRASH_DIR: String = File(LOG_DIR, "crashes").apply { mkdirs() }
	.absolutePath.also { System.setProperty("omnisign.crash.dir", it) }

private val logger = KotlinLogging.logger {}

private const val TITLE_BAR_HEIGHT_DP = 40

/**
 * Height in dp of the macOS system auto-hide title bar that slides down from
 * the top of the screen when the window is in native full-screen mode.
 *
 * Used as the animation target for [LocalTitleBarTopPadding] and as the
 * hysteresis close-threshold for the cursor-tracking timer: the gap is kept
 * open as long as the cursor is within this many logical pixels of the window
 * top, collapsing only once the cursor moves clearly below it.
 */
private const val MAC_FULLSCREEN_TOP_INSET_DP = 28

/**
 * Cursor Y-position threshold (in logical pixels, relative to the window top)
 * at which the macOS full-screen gap is opened.
 *
 * A value of `2` means the gap appears only when the cursor is at the very top
 * edge of the screen — the same moment macOS shows its auto-hiding title bar —
 * rather than opening prematurely across the entire toolbar height. Negative
 * values (cursor above the window, inside the native title bar area) also
 * satisfy this condition, so the gap stays open while the user interacts with
 * the system title bar.
 */
private const val MAC_FULLSCREEN_TRIGGER_DP = 2

/**
 * Polling interval in milliseconds for the macOS full-screen cursor-tracking
 * [Timer].
 *
 * At 16 ms (~60 Hz) the gap responds within one frame of the cursor reaching
 * the top edge, giving a smooth transition that matches the native title bar
 * slide-in animation.
 */
private const val MAC_FULLSCREEN_CURSOR_POLL_MS = 16

/**
 * Interval in milliseconds for the [Timer] that primes
 * [WindowDecorations.CustomTitleBar.forceHitTest].
 */
private const val FORCE_HIT_TEST_POLL_MS = 8

/**
 * `true` when the app is running on Linux (or another non-Windows, non-macOS OS).
 *
 * On Linux the window defaults to **undecorated** CSD mode so the Compose toolbar
 * can occupy the full top edge (the WM's native title bar is removed). Users may
 * opt into the native title bar via Settings > Appearance > Window, in which case
 * the window is created decorated and CSD drag / controls are skipped — see
 * [isLinuxCsd].
 *
 * Unlike Windows and macOS, JBR's Custom Title Bar on X11 does **not** provide
 * native window-control buttons or working `forceHitTest` drag on an undecorated
 * frame, so [LinuxWindowControls] supplies minimize / maximize / close and
 * [JBR.getWindowMove] is used for WM-level drag with edge-snapping support.
 */
private val isLinux: Boolean = System.getProperty("os.name").lowercase().let {
	!it.contains("win") && !it.contains("mac")
}

/**
 * Whether the app is running on macOS.
 *
 * Only used to decide whether to register an Apple-event handler for file associations:
 * macOS delivers documents through `openFiles` events rather than on the command line
 * (see [OsDocumentOpenController]).
 */
private val isMacOs: Boolean = System.getProperty("os.name").lowercase().contains("mac")

/**
 * User preference for using the native (decorated) title bar on Linux instead of
 * the custom merged toolbar.
 *
 * When `true`, the window is created with `undecorated = false` on Linux and the
 * toolbar is rendered below the native title bar. When `false` (default), the window
 * is undecorated and the Compose toolbar acts as a CSD header with custom window
 * controls and WM-assisted drag.
 *
 * The preference is loaded once at startup from the UI preferences store, `preferences/ui.json`
 * in the application configuration directory (see [loadUseNativeTitleBar]), and can be changed
 * via the Settings dialog under Appearance > Window (requires restart).
 */
private val useNativeTitleBar: Boolean = if (isLinux) loadUseNativeTitleBar() ?: false else false

/**
 * Whether the Linux CSD mode is active: the window is undecorated and the Compose
 * toolbar acts as a custom title bar with window controls and WM-assisted drag.
 *
 * `true` when running on Linux and the user has **not** opted into the native title bar.
 */
private val isLinuxCsd: Boolean = isLinux && !useNativeTitleBar

/**
 * Resolves the platform-native log directory for the OmniSign desktop application, as
 * [desktopLogDirectory] describes, for this JVM's operating system, home directory and
 * environment.
 */
private fun resolveLogDir(): String =
	desktopLogDirectory(System.getProperty("os.name"), System.getProperty("user.home"), System::getenv)
		.absolutePathString()

/**
 * Make every X11 window this process opens report `WM_CLASS` "OmniSign".
 *
 * On Linux, JBR 25 sets `WM_CLASS` from `XToolkit.awtAppClassName`, which the `XToolkit`
 * constructor derives from the bottom frame of the call stack, the main class name; it no longer
 * reads `sun.awt.wmclass` for this. This forces the toolkit to initialize and then overrides that
 * private static field by reflection, which needs `--add-opens java.desktop/sun.awt.X11=ALL-UNNAMED`
 * in the JVM arguments (see `build.gradle.kts`). On a display that is not X11, or in a JVM that
 * refuses the reflection, nothing changes.
 *
 * [main] calls it only after the `renew` early exit: initializing the toolkit starts the AWT event
 * dispatch thread, which is not a daemon thread and would keep a headless renewal run from exiting.
 */
private fun overrideX11WmClass() {
	try {
		java.awt.Toolkit.getDefaultToolkit()
		val cls = Class.forName("sun.awt.X11.XToolkit")
		val fld = cls.getDeclaredField("awtAppClassName")
		fld.isAccessible = true
		fld.set(null, "OmniSign")
	} catch (_: Exception) {
	}
}

/**
 * Set the X11 `_NET_WM_WINDOW_TYPE` of [window] to `_NET_WM_WINDOW_TYPE_NORMAL`, so that the
 * window manager draws its shadows around the undecorated window.
 *
 * In a session that is not X11, or in a JVM that refuses the reflection, nothing changes and the
 * window may have no shadow.
 */
private fun markX11WindowTypeNormal(window: java.awt.Window) {
	try {
		val xWindow = Class.forName("sun.awt.X11.XToolkit")
			.getMethod("windowToXWindow", java.awt.Window::class.java)
			.invoke(null, window)
		val xAtomClass = Class.forName("sun.awt.X11.XAtom")
		val getMethod = xAtomClass.getMethod("get", String::class.java)
		val typeAtom = getMethod.invoke(null, "_NET_WM_WINDOW_TYPE")
		val normalAtom = getMethod.invoke(null, "_NET_WM_WINDOW_TYPE_NORMAL")
		val windowId = xWindow.javaClass.getMethod("getWindow").invoke(xWindow) as Long
		val atomValue = xAtomClass.getMethod("getAtom").invoke(normalAtom) as Long
		val setAtomListPropertyMethod = typeAtom.javaClass.getMethod(
			"setAtomListProperty", Long::class.javaPrimitiveType, LongArray::class.java,
		)
		setAtomListPropertyMethod.invoke(typeAtom, windowId, longArrayOf(atomValue))
	} catch (_: Throwable) {
	}
}

/**
 * JVM desktop entry point.
 *
 * Launches a [Window] with a JBR custom title bar — the OS handles snapping,
 * shadows, resize borders, and taskbar integration natively while Compose
 * renders its own toolbar in the title bar area. Native window-control buttons
 * (minimize, maximize, close) are provided by JBR on Windows and macOS; on
 * Linux the window is **undecorated** and [LinuxWindowControls] provides
 * custom buttons while [WindowMove.startMovingTogetherWithMouse] handles
 * WM-level drag with edge-snapping.
 *
 * The build toolchain guarantees JetBrains Runtime.
 *
 * Once the window has closed, [exitDesktopApp] stops Koin, which logs out the PKCS#11 tokens the
 * app still holds unlocked, and ends the process, which Compose's `application` would otherwise end
 * itself before Koin could stop.
 *
 * When invoked with the `renew` argument (e.g., by the OS scheduler), the app
 * runs the renewal batch in headless mode and exits without starting the GUI.
 *
 * When invoked with `probe <libraryPath>` (probe a single PKCS#11 library) or
 * `discover-modules` (enumerate the p11-kit-registered modules via libp11-kit), the app acts
 * as a thin wrapper around the corresponding isolated worker
 * ([cz.pizavo.omnisign.data.service.Pkcs11ProbeWorker] /
 * [cz.pizavo.omnisign.data.service.Pkcs11ModuleDiscoveryWorker]).  These modes are used by
 * the PKCS#11 discovery layer in jpackage distributions where the `java` binary is not
 * bundled in the runtime image.  Each exits immediately via [exitProcess] without starting
 * Koin, AWT, or the Compose UI.
 */
fun main(args: Array<String> = emptyArray()) {
	if (args.size >= 2 && args[0] == "probe") {
		cz.pizavo.omnisign.data.service.Pkcs11ProbeWorker.main(args.drop(1).toTypedArray())
		exitProcess(0)
	}
	if (args.isNotEmpty() && args[0] == "discover-modules") {
		cz.pizavo.omnisign.data.service.Pkcs11ModuleDiscoveryWorker.main(args.drop(1).toTypedArray())
		exitProcess(0)
	}

	cz.pizavo.omnisign.data.repository.DssServiceFactory.enableAiaCaIssuerFetching()
	cz.pizavo.omnisign.data.repository.LimitedKeyConverter.limitModulusSizes()
	cz.pizavo.omnisign.data.util.followSystemProxySettings()
	cz.pizavo.omnisign.data.util.allowSystemKerberosLogin()
	cz.pizavo.omnisign.data.util.routeJavaUtilLoggingToSlf4j()

	System.setProperty("sun.awt.wmclass", "OmniSign")

	applyPersistedDebugLogging()
	logUncaughtErrors()

	if (args.isNotEmpty() && args[0] == "renew") {
		runHeadlessRenewal()
		return
	}

	val displayServer: DisplayServer? = if (isLinux) {
		val ds = DisplayServer.detect()
		if (ds != DisplayServer.WAYLAND) overrideX11WmClass()
		ds
	} else null

	val documentOpenController = OsDocumentOpenController(OsDocumentOpenController.fromArgs(args))
	if (isMacOs) {
		runCatching {
			val desktop = java.awt.Desktop.getDesktop()
			if (desktop.isSupported(java.awt.Desktop.Action.APP_OPEN_FILE)) {
				desktop.setOpenFileHandler { event ->
					event.files.firstOrNull()?.let { documentOpenController.offer(PlatformFile(it)) }
				}
			}
		}.onFailure {
			logger.warn(it) { "Could not register the macOS open-file handler — associations will not open documents" }
		}
		runCatching { closeWindowsOnQuit(java.awt.Desktop.getDesktop()) }.onFailure {
			logger.warn(it) { "Could not set the macOS quit strategy — quitting will not save the window's place" }
		}
	}

	application(exitProcessOnExit = false) {
		startKoin {
			modules(
				appModule,
				jvmRepositoryModule,
				org.koin.dsl.module {
					single { MutableStateFlow(false) }
					single { ComposePasswordCallback() }
					single<PasswordCallback> { get<ComposePasswordCallback>() }
					single<PasswordDialogController> { get<ComposePasswordCallback>() }
					single<DocumentOpenController> { documentOpenController }
					single { WindowStateStore() }
					single { RenewalSchedulerRepair(get(), get(), get<SelfExecutableResolver>().resolve()) }
				},
			)
		}

		logger.info { "OmniSign desktop started — log directory: $LOG_DIR" }

		val koin = getKoin()
		runBlocking { migrateConfiguration(koin, headless = false) }

		val renewalSchedulerRepair = koin.get<RenewalSchedulerRepair>()
		CoroutineScope(Dispatchers.IO).launch {
			try {
				renewalSchedulerRepair.repair()
			} catch (e: Exception) {
				logger.warn(e) { "Checking the program the daily renewal job starts failed" }
			}
		}

		val warmupService = koin.get<Pkcs11WarmupService>()
		val warmupConfigRepo = koin.get<ConfigRepository>()

		koin.get<Pkcs11CacheInvalidator>()

		warmupService.launchIn(CoroutineScope(Dispatchers.IO)) { warmupConfigRepo.getCurrentConfig() }

		val trustedListScheduler = koin.get<TrustedListRefreshScheduler>()
		CoroutineScope(Dispatchers.IO).launch {
			try {
				logger.info { "Launching trusted-list background warmup and refresh cycle" }
				trustedListScheduler.run()
			} catch (e: Exception) {
				logger.warn(e) {
					"Trusted-list refresh cycle stopped — the trusted lists are refreshed only by hand until the " +
							"app restarts; one not loaded yet is still loaded when it is first needed"
				}
			}
		}

		if (isLinux) {
			logger.info {
				"Linux: displayServer=${displayServer?.label}, " +
						"useNativeTitleBar=$useNativeTitleBar, isLinuxCsd=$isLinuxCsd"
			}
			if (displayServer == DisplayServer.WAYLAND) {
				logger.warn {
					"Native Wayland session detected — WM-assisted drag (_NET_WM_MOVERESIZE) is " +
							"unavailable. Edge-snapping may not work. Consider launching with " +
							"-Dawt.toolkit.name=XToolkit to force XWayland for full functionality."
				}
			}
		}

		JbrDecoratedWindow(onCloseRequest = ::exitApplication)
	}
	exitDesktopApp()
}

/**
 * Headless renewal mode invoked by the OS scheduler.
 *
 * Bootstraps Koin with a no-op [PasswordCallback] (renewal never needs
 * interactive authentication), runs the migrations a headless run owes the configuration
 * ([migrateConfiguration]), runs all configured renewal jobs via
 * [RenewBatchUseCase], sends OS notifications for completed jobs, and
 * exits with code 0 on success or 1 if any errors occurred.
 *
 * The JVM default locale is first set from the persisted UI language preference, so the OS
 * notifications this run emits match the language chosen in the desktop app rather than only the
 * system locale. A `null` preference (system default) leaves the locale untouched.
 */
private fun runHeadlessRenewal() {
	loadUiPreferences().languageTag?.let { Locale.setDefault(Locale.forLanguageTag(it)) }

	val koinApp = startKoin {
		modules(
			appModule,
			jvmRepositoryModule,
			org.koin.dsl.module {
				single<PasswordCallback> {
					object : PasswordCallback {
						override fun requestPassword(
							prompt: LocalizableText,
							title: LocalizableText,
						): Sensitive<String>? = null
					}
				}
			},
		)
	}

	logger.info { "OmniSign headless renewal started — log directory: $LOG_DIR" }

	val koin = koinApp.koin
	val renewBatch = koin.get<RenewBatchUseCase>()
	val renewalNotifier = koin.get<RenewalNotifier>()

	val result = runBlocking {
		migrateConfiguration(koin, headless = true)
		renewBatch()
	}
	stopKoin()

	if (result?.alreadyRunning == true) {
		logger.info { "Another renewal run is already in progress — skipping." }
		renewalNotifier.notify(result)
		exitProcess(0)
	}

	if (result?.lockError != null) {
		logger.error { "Renewal aborted — could not acquire the renewal lock: ${result.lockError}" }
		renewalNotifier.notify(result)
		exitProcess(1)
	}

	if (result?.configError != null) {
		logger.error { "Renewal aborted — ${result.configError}" }
		renewalNotifier.notify(result)
		exitProcess(1)
	}

	if (result == null || result.jobs.isEmpty()) {
		logger.info { "No renewal jobs configured — exiting." }
		exitProcess(0)
	}

	logger.info {
		"Renewal complete: checked=${result.checked}, renewed=${result.renewed}, " +
				"skipped=${result.skipped}, errors=${result.errors}"
	}

	renewalNotifier.notify(result)

	exitProcess(if (result.success) 0 else 1)
}

/**
 * No-op [MouseAdapter] whose sole purpose is to exist on a component.
 *
 * JBR's custom title bar hit-test logic treats any AWT component that has a
 * mouse listener (or a custom cursor) as opaque — i.e. `HTCLIENT` rather than
 * `HTCAPTION`. Compose renders everything inside a single heavyweight
 * `ComposePanel` which already has its own Swing-level mouse listeners, so
 * the entire title bar zone is already `HTCLIENT` by default. This listener
 * is added as an explicit guarantee that the behavior stays consistent
 * regardless of internal Compose implementation changes.
 */
private val TitleBarClientAreaListener = object : MouseAdapter() {}

/**
 * The bounds of every screen connected now, in the AWT coordinates that Compose gives a window's position in as
 * density-independent pixels.
 */
private fun connectedScreenBounds(): List<Rectangle> =
	GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.defaultConfiguration.bounds }

/**
 * Window backed by JBR's Custom Title Bar API.
 *
 * On **Windows and macOS** the window is **decorated**: the OS keeps its native
 * frame (shadows, resize borders, snap assist) while JBR hides the title bar
 * and hands its pixels to Compose. The OS provides native window-control buttons
 * at `rightInset` / `leftInset`. Drag is handled via
 * [WindowDecorations.CustomTitleBar.forceHitTest] on a high-frequency polling
 * timer that primes the next hit-test to return `HTCAPTION` when the cursor
 * is over a registered drag area. The areas are held in [TitleBarDragAreas],
 * which converts them at the display scale the window has when Compose lays them
 * out, so they stay in place after the window moves to a monitor with another scale.
 *
 * On **Linux** the window is **undecorated**, so the Compose toolbar can occupy
 * the full top edge. JBR's `forceHitTest` does not work on X11, and the WM
 * does not render native buttons on undecorated frames. Instead:
 * - [LinuxWindowControls] provides minimize / maximize / close buttons.
 * - [WindowMove.startMovingTogetherWithMouse] initiates WM-level moves
 *   (via `_NET_WM_MOVERESIZE`), giving native drag with edge-snapping.
 * - Double-click on drag areas toggles maximize / restore.
 *
 * The window opens with the floating size and position, and the placement, that [WindowStateStore] saved when
 * it last closed. A saved position at which its title bar would be off every connected screen, as after the
 * monitor it was on was disconnected, gives way to the platform's default, and a minimised window records no
 * position, as Windows parks it off screen.
 *
 * @param onCloseRequest Callback invoked when the window close is requested.
 */
@Composable
private fun JbrDecoratedWindow(onCloseRequest: () -> Unit) {
	val windowStateStore = remember { getKoin().get<WindowStateStore>() }
	val persisted = remember { windowStateStore.load() }
	val initialPosition = remember {
		persisted?.reachablePosition(connectedScreenBounds()) ?: WindowPosition.PlatformDefault
	}
	val windowState = rememberWindowState(
		placement = persisted?.placement ?: WindowPlacement.Floating,
		position = initialPosition,
		size = persisted?.let { DpSize(it.width.dp, it.height.dp) }
			?: DpSize(800.dp, 600.dp),
	)
	
	var lastFloatingSize by remember { mutableStateOf(windowState.size) }
	var lastFloatingPosition by remember { mutableStateOf(windowState.position) }

	val windowIcon = remember {
		Thread.currentThread().contextClassLoader
			.getResourceAsStream("omnisign-logo.png")
			?.buffered()
			?.use { it.readAllBytes().decodeToImageBitmap() }
	}

	val windowIconPainter = remember(windowIcon) { windowIcon?.let { BitmapPainter(it) } }
	
	LaunchedEffect(Unit) {
		snapshotFlow { windowState.floatingGeometry() }
			.filterNotNull()
			.collect { (size, position) ->
				lastFloatingSize = size
				lastFloatingPosition = position
			}
	}
	
	Window(
		onCloseRequest = {
			windowStateStore.save(
				placement = windowState.placement,
				size = lastFloatingSize,
				position = lastFloatingPosition,
			)
			onCloseRequest()
		},
		icon = windowIconPainter,
		undecorated = isLinuxCsd,
		transparent = false,
		resizable = true,
		state = windowState,
		title = "OmniSign",
	) {
		val awtWindow = window

		remember(windowIcon) {
			windowIcon?.toAwtImage()?.let { awtWindow.iconImage = it }
		}

		if (isLinuxCsd) {
			remember(awtWindow) { markX11WindowTypeNormal(awtWindow) }
		}

		val isMacOs = remember { System.getProperty("os.name").lowercase().contains("mac") }
		val isFullscreen = windowState.placement == WindowPlacement.Fullscreen

		val titleBar: WindowDecorations.CustomTitleBar? =
			remember { installJbrTitleBar(awtWindow, TITLE_BAR_HEIGHT_DP.toFloat()) }

		val isMacTitleBarHoveringState = remember { mutableStateOf(false) }
		val isMacTitleBarHovering by isMacTitleBarHoveringState

		DisposableEffect(isMacOs, isFullscreen, awtWindow) {
			if (!isMacOs || !isFullscreen) {
				isMacTitleBarHoveringState.value = false
				return@DisposableEffect onDispose {}
			}
			val timer = Timer(MAC_FULLSCREEN_CURSOR_POLL_MS) {
				val pointer = MouseInfo.getPointerInfo() ?: return@Timer
				val windowTop = try {
					awtWindow.locationOnScreen.y
				} catch (_: Exception) {
					return@Timer
				}
				val cursorWindowY = pointer.location.y - windowTop
				val current = isMacTitleBarHoveringState.value
				val next = when {
					cursorWindowY <= MAC_FULLSCREEN_TRIGGER_DP -> true
					cursorWindowY > MAC_FULLSCREEN_TOP_INSET_DP -> false
					else -> current
				}
				if (current != next) isMacTitleBarHoveringState.value = next
			}
			timer.start()
			onDispose {
				timer.stop()
				isMacTitleBarHoveringState.value = false
			}
		}

		val macTitleBarPaddingDp by animateDpAsState(
			targetValue = if (isMacOs && isFullscreen && isMacTitleBarHovering) MAC_FULLSCREEN_TOP_INSET_DP.dp else 0.dp,
			animationSpec = tween(durationMillis = 200),
			label = "macTitleBarPadding",
		)

		remember(titleBar) {
			val contentPane = awtWindow.contentPane
			contentPane.addMouseListener(TitleBarClientAreaListener)
			contentPane.addMouseMotionListener(TitleBarClientAreaListener)
		}
		
		val hasTitleBar = titleBar != null
		
		val dragAreas = remember(awtWindow) {
			TitleBarDragAreas { awtWindow.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0 }
		}

		DisposableEffect(titleBar) {
			val timer = if (titleBar != null) {
				Timer(FORCE_HIT_TEST_POLL_MS) {
					val pointer = MouseInfo.getPointerInfo() ?: return@Timer
					val screen = pointer.location
					val panePos = try {
						awtWindow.contentPane.locationOnScreen
					} catch (_: Exception) {
						return@Timer
					}
					val localX = screen.x - panePos.x
					val localY = screen.y - panePos.y
					val hit = dragAreas.contains(localX, localY)
					if (hit) {
						titleBar.forceHitTest(false)
					}
				}.apply { start() }
			} else null
			
			onDispose { timer?.stop() }
		}
		
		val dragAreaCallback: ((String, LayoutCoordinates) -> Unit)? = remember(hasTitleBar, dragAreas) {
			if (!hasTitleBar) null
			else { key: String, coords: LayoutCoordinates ->
				dragAreas.register(key, coords.positionInWindow(), coords.size)
			}
		}
		
		val windowDragModifier = remember(awtWindow, hasTitleBar) {
			when {
				isLinuxCsd -> linuxWmDragModifier(awtWindow)
				hasTitleBar -> Modifier
				else -> fallbackDragModifier(awtWindow)
			}
		}

		val rightInsetPx = remember(isFullscreen, titleBar) { titleBar?.rightInset ?: 0f }
		val leftInsetPx = remember(isFullscreen, titleBar) { titleBar?.leftInset ?: 0f }
		
		val windowControlsContent: (@Composable () -> Unit)? = if (isLinuxCsd) {
			{ LinuxWindowControls(awtWindow) }
		} else null
		
		CompositionLocalProvider(
			LocalTitleBarHeight provides TITLE_BAR_HEIGHT_DP.dp + macTitleBarPaddingDp,
			LocalTitleBarRightInset provides rightInsetPx,
			LocalTitleBarLeftInset provides leftInsetPx,
			LocalTitleBarTopPadding provides macTitleBarPaddingDp,
			LocalIsMacOs provides isMacOs,
			LocalWindowDragModifier provides windowDragModifier,
			LocalDragAreaCallback provides dragAreaCallback,
			LocalWindowControls provides windowControlsContent,
			LocalTitleBarDarkControls provides { isDark ->
				val tb = titleBar ?: return@provides
				tb.putProperty("controls.dark", isDark)
				try {
					JBR.getWindowDecorations()?.setCustomTitleBar(awtWindow, tb)
				} catch (_: Throwable) {
				}
			},
		) {
			App()
		}
	}
}

/**
 * Creates a Compose-level drag [Modifier] used when JBR is unavailable.
 *
 * Drag gestures move the window via [java.awt.Window.setLocation]; double-tap
 * toggles maximize / restore via [Frame.extendedState].
 *
 * @param awtWindow The AWT frame to move.
 */
private fun fallbackDragModifier(awtWindow: Frame): Modifier =
	Modifier
		.pointerInput("double-tap") {
			detectTapGestures(
				onDoubleTap = {
					val maximised = awtWindow.extendedState and Frame.MAXIMIZED_BOTH != 0
					awtWindow.extendedState =
						if (maximised) Frame.NORMAL else Frame.MAXIMIZED_BOTH
				},
			)
		}
		.pointerInput("drag") {
			var startScreen = Point(0, 0)
			var startWindow = Point(0, 0)
			
			detectDragGestures(
				onDragStart = {
					startScreen = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
					startWindow = awtWindow.location
				},
				onDrag = { change, _ ->
					change.consume()
					val now = MouseInfo.getPointerInfo()?.location ?: return@detectDragGestures
					awtWindow.setLocation(
						startWindow.x + (now.x - startScreen.x),
						startWindow.y + (now.y - startScreen.y),
					)
				},
			)
		}

/**
 * Creates a drag [Modifier] for Linux that uses JBR's [WindowMove] API.
 *
 * On pointer press, [WindowMove.startMovingTogetherWithMouse] is called, which
 * sends a `_NET_WM_MOVERESIZE` client message to the X11 window manager. The
 * WM then takes over the drag operation, providing native behavior including
 * edge-snapping (tiling), drag-to-maximize, and workspace switching. Double-tap
 * toggles maximize / restore via [Frame.extendedState].
 *
 * If the [WindowMove] service is not available (e.g., on a native Wayland session
 * with JBR's `WLToolkit`), falls back to [fallbackDragModifier] which provides
 * Compose-level drag via [java.awt.Window.setLocation] — without WM-level
 * edge-snapping. Users on Wayland can work around this by launching with
 * `-Dawt.toolkit.name=XToolkit` to force XWayland.
 *
 * @param awtWindow The AWT frame to move.
 */
private fun linuxWmDragModifier(awtWindow: Frame): Modifier {
	val windowMove: WindowMove? = try {
		JBR.getWindowMove()
	} catch (_: Throwable) {
		null
	}
	if (windowMove == null) return fallbackDragModifier(awtWindow)
	
	return Modifier
		.pointerInput("double-tap") {
			detectTapGestures(
				onDoubleTap = {
					val maximised = awtWindow.extendedState and Frame.MAXIMIZED_BOTH != 0
					awtWindow.extendedState =
						if (maximised) Frame.NORMAL else Frame.MAXIMIZED_BOTH
				},
			)
		}
		.pointerInput("wm-drag") {
			awaitPointerEventScope {
				while (true) {
					val event = awaitPointerEvent()
					if (event.type == PointerEventType.Press &&
						event.changes.any { !it.isConsumed }
					) {
						windowMove.startMovingTogetherWithMouse(awtWindow, java.awt.event.MouseEvent.BUTTON1)
					}
				}
			}
		}
}

