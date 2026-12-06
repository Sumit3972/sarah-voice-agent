package com.voiceagent.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.voiceagent.MainActivity
import com.voiceagent.config.PipelineConfig
import com.voiceagent.config.SecretsProvider
import com.voiceagent.memory.AutonomousTaskEntity
import com.voiceagent.orchestrator.ConversationPhase
import com.voiceagent.orchestrator.PipelineUiSnapshot
import com.voiceagent.orchestrator.SarahRuntime
import com.voiceagent.tts.EmotionTagNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class OverlayDisplayMode {
    BUBBLE,
    PILL,
    CARD
}

object FloatingOverlayLogic {
    fun isActivePhase(phase: ConversationPhase): Boolean {
        return phase == ConversationPhase.WAKE_CHECK ||
            phase == ConversationPhase.LISTENING ||
            phase == ConversationPhase.SPEAKING ||
            phase == ConversationPhase.PAUSE_WAIT ||
            phase == ConversationPhase.THINKING ||
            phase == ConversationPhase.SPEAKING_REPLY
    }

    fun shouldShowOverlay(
        enabled: Boolean,
        hasPermission: Boolean,
        appInForeground: Boolean,
        temporarilyDismissed: Boolean,
        autoHideWhenIdle: Boolean,
        phase: ConversationPhase,
        activeAutonomousCount: Int,
        hasPendingConfirmation: Boolean,
        callPaused: Boolean = false,
        withinPostTurnGrace: Boolean = false,
        userExpandedCard: Boolean = false,
        landscapeOrFullscreen: Boolean = false
    ): Boolean {
        if (!enabled || !hasPermission || appInForeground || temporarilyDismissed || callPaused || landscapeOrFullscreen) {
            return false
        }
        if (autoHideWhenIdle) {
            return isActivePhase(phase) ||
                activeAutonomousCount > 0 ||
                hasPendingConfirmation ||
                withinPostTurnGrace ||
                userExpandedCard
        }
        return true
    }

    fun resolveOverlayMode(
        userExpandedCard: Boolean,
        phase: ConversationPhase,
        activeAutonomousCount: Int,
        hasPendingConfirmation: Boolean,
        withinPostTurnGrace: Boolean
    ): OverlayDisplayMode {
        if (hasPendingConfirmation) return OverlayDisplayMode.CARD
        if (userExpandedCard) return OverlayDisplayMode.CARD
        if (isActivePhase(phase) || activeAutonomousCount > 0 || withinPostTurnGrace) {
            return OverlayDisplayMode.PILL
        }
        return OverlayDisplayMode.BUBBLE
    }

    fun doesPointOverlapBounds(
        x: Int,
        y: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        marginPx: Int = 24
    ): Boolean {
        if (right <= left || bottom <= top) return false
        return x >= (left - marginPx) &&
            x <= (right + marginPx) &&
            y >= (top - marginPx) &&
            y <= (bottom + marginPx)
    }
}

object FloatingOverlayCoordinator {
    private val _appInForeground = MutableStateFlow(false)
    val appInForeground = _appInForeground.asStateFlow()

    private val _overlayEnabled = MutableStateFlow(true)
    val overlayEnabled = _overlayEnabled.asStateFlow()

    private val _autoHideIdle = MutableStateFlow(true)
    val autoHideIdle = _autoHideIdle.asStateFlow()

    private val _isDarkTheme = MutableStateFlow(false)
    val isDarkTheme = _isDarkTheme.asStateFlow()

    private val _temporarilyDismissed = MutableStateFlow(false)
    val temporarilyDismissed = _temporarilyDismissed.asStateFlow()

    @Volatile
    var activeController: FloatingOverlayController? = null

    fun init(context: Context) {
        _overlayEnabled.value = SecretsProvider.isFloatingOverlayEnabled(context)
        _autoHideIdle.value = SecretsProvider.isFloatingOverlayAutoHideIdle(context)
        _isDarkTheme.value = SecretsProvider.isDarkTheme(context)
    }

    fun setAppInForeground(inForeground: Boolean) {
        _appInForeground.value = inForeground
    }

    fun setOverlayEnabled(context: Context, enabled: Boolean) {
        SecretsProvider.setFloatingOverlayEnabled(context, enabled)
        _overlayEnabled.value = enabled
        if (enabled) {
            _temporarilyDismissed.value = false
        }
        activeController?.syncPermissionAndVisibilityNow()
    }

    fun setAutoHideIdle(context: Context, autoHide: Boolean) {
        SecretsProvider.setFloatingOverlayAutoHideIdle(context, autoHide)
        _autoHideIdle.value = autoHide
        activeController?.syncPermissionAndVisibilityNow()
    }

    fun setDarkTheme(dark: Boolean) {
        _isDarkTheme.value = dark
    }

    fun setTemporarilyDismissed(dismissed: Boolean) {
        _temporarilyDismissed.value = dismissed
    }

    fun restoreIfDismissed() {
        _temporarilyDismissed.value = false
        activeController?.syncPermissionAndVisibilityNow()
    }

    suspend fun hideBrieflyIfOverlapping(x: Int, y: Int, durationMs: Long = 240L) {
        val controller = activeController ?: return
        controller.hideBrieflyIfOverlapping(x, y, durationMs)
    }
}

private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateController.savedStateRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    fun onAttach() {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun onDestroy() {
        runCatching {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        store.clear()
    }
}

private data class OverlayUiState(
    val snapshot: PipelineUiSnapshot = PipelineUiSnapshot(),
    val activeTasks: List<AutonomousTaskEntity> = emptyList(),
    val mode: OverlayDisplayMode = OverlayDisplayMode.BUBBLE,
    val darkTheme: Boolean = false,
    val geometry: CutoutGeometry = CutoutGeometryResolver.resolveFromMetrics(
        screenWidthPx = 1080,
        screenHeightPx = 2400,
        density = 3f,
        isLandscape = false,
        statusBarTopPx = 96,
        topCutoutRects = emptyList()
    )
)

private data class OverlayStateUpdate(
    val show: Boolean,
    val uiState: OverlayUiState
)

class FloatingOverlayController(
    private val service: LifecycleService,
    private val runtime: SarahRuntime
) {
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val stateCollectorScope = service.lifecycleScope

    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var rootContainer: FrameLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private val uiState = MutableStateFlow(OverlayUiState())
    private val userExpandedCard = MutableStateFlow(false)
    private val withinPostTurnGrace = MutableStateFlow(false)
    private val hasOverlayPermission = MutableStateFlow(Settings.canDrawOverlays(service))
    private val cutoutGeometry = MutableStateFlow(CutoutGeometryResolver.resolve(service))

    private var collectorJob: Job? = null
    private var graceJob: Job? = null
    private var collapseSettleJob: Job? = null
    private var lastPhase: ConversationPhase = ConversationPhase.STOPPED
    private var isOverlayAttached = false
    private var currentWindowMode: OverlayDisplayMode? = null
    private var lastAppliedGeometry: CutoutGeometry? = null

    @Volatile
    private var temporarilyHiddenForTap = false

    fun start() {
        FloatingOverlayCoordinator.activeController = this
        FloatingOverlayCoordinator.init(service)
        hasOverlayPermission.value = Settings.canDrawOverlays(service)
        cutoutGeometry.value = CutoutGeometryResolver.resolve(service)

        collectorJob?.cancel()
        collectorJob = stateCollectorScope.launch {
            launch {
                while (true) {
                    val granted = Settings.canDrawOverlays(service)
                    if (hasOverlayPermission.value != granted) {
                        hasOverlayPermission.value = granted
                    }
                    delay(1500L)
                }
            }

            combine(
                runtime.stateMachine.state,
                runtime.dao.observeAllAutonomousTasks(),
                FloatingOverlayCoordinator.appInForeground,
                FloatingOverlayCoordinator.overlayEnabled,
                FloatingOverlayCoordinator.autoHideIdle,
                FloatingOverlayCoordinator.isDarkTheme,
                FloatingOverlayCoordinator.temporarilyDismissed,
                userExpandedCard,
                withinPostTurnGrace,
                hasOverlayPermission,
                cutoutGeometry
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val snap = values[0] as PipelineUiSnapshot
                @Suppress("UNCHECKED_CAST")
                val tasks = values[1] as List<AutonomousTaskEntity>
                val appInFg = values[2] as Boolean
                val enabled = values[3] as Boolean
                val autoHideIdle = values[4] as Boolean
                val darkTheme = values[5] as Boolean
                val dismissed = values[6] as Boolean
                val expanded = values[7] as Boolean
                val inGrace = values[8] as Boolean
                val permitted = values[9] as Boolean
                val geo = values[10] as CutoutGeometry

                val activeTasks = tasks.filter {
                    it.status == "ACTIVE" || it.status == "WAITING_UNLOCK"
                }

                val wasActive = FloatingOverlayLogic.isActivePhase(lastPhase)
                val nowActive = FloatingOverlayLogic.isActivePhase(snap.phase)
                if (!wasActive && nowActive) {
                    FloatingOverlayCoordinator.restoreIfDismissed()
                }
                if (snap.pendingConfirmation != null) {
                    FloatingOverlayCoordinator.restoreIfDismissed()
                }

                val returningToIdle = wasActive && !nowActive && snap.phase == ConversationPhase.IDLE_STANDBY
                var effectiveGrace = inGrace
                var effectiveExpanded = expanded
                if (snap.callPaused) {
                    if (expanded) userExpandedCard.value = false
                    effectiveExpanded = false
                    clearPostTurnGrace()
                    effectiveGrace = false
                } else if (returningToIdle) {
                    if (expanded) userExpandedCard.value = false
                    effectiveExpanded = false
                    val stoppedOrIgnored = snap.routingReason == "stopped" ||
                        snap.routingReason == "voice stop" ||
                        snap.routingReason == "ignored_noise"
                    val hasTurnOutput = snap.assistantReply.isNotBlank() || snap.recentActionSteps.isNotEmpty()
                    val finishedTurn = (lastPhase == ConversationPhase.THINKING || lastPhase == ConversationPhase.SPEAKING_REPLY) && hasTurnOutput
                    if (!stoppedOrIgnored && finishedTurn) {
                        triggerPostTurnGrace()
                        effectiveGrace = true
                    } else {
                        clearPostTurnGrace()
                        effectiveGrace = false
                    }
                }
                lastPhase = snap.phase

                val show = FloatingOverlayLogic.shouldShowOverlay(
                    enabled = enabled,
                    hasPermission = permitted,
                    appInForeground = appInFg,
                    temporarilyDismissed = dismissed,
                    autoHideWhenIdle = autoHideIdle,
                    phase = snap.phase,
                    activeAutonomousCount = activeTasks.size,
                    hasPendingConfirmation = snap.pendingConfirmation != null,
                    callPaused = snap.callPaused,
                    withinPostTurnGrace = effectiveGrace,
                    userExpandedCard = effectiveExpanded,
                    landscapeOrFullscreen = geo.shouldHide
                )

                val mode = FloatingOverlayLogic.resolveOverlayMode(
                    userExpandedCard = effectiveExpanded,
                    phase = snap.phase,
                    activeAutonomousCount = activeTasks.size,
                    hasPendingConfirmation = snap.pendingConfirmation != null,
                    withinPostTurnGrace = effectiveGrace
                )

                OverlayStateUpdate(
                    show = show,
                    uiState = OverlayUiState(
                        snapshot = snap,
                        activeTasks = activeTasks,
                        mode = mode,
                        darkTheme = darkTheme,
                        geometry = geo
                    )
                )
            }.collect { update ->
                withContext(Dispatchers.Main) {
                    applyOverlayUpdate(update)
                }
            }
        }
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        cutoutGeometry.value = CutoutGeometryResolver.resolve(service, newConfig)
    }

    fun syncPermissionAndVisibilityNow() {
        hasOverlayPermission.value = Settings.canDrawOverlays(service)
    }

    suspend fun hideBrieflyIfOverlapping(x: Int, y: Int, durationMs: Long = 240L) {
        if (!isOverlayAttached) return
        val container = rootContainer ?: return
        val overlaps = withContext(Dispatchers.Main) {
            if (container.visibility != View.VISIBLE || container.width <= 0 || container.height <= 0) {
                false
            } else {
                val loc = IntArray(2)
                container.getLocationOnScreen(loc)
                FloatingOverlayLogic.doesPointOverlapBounds(
                    x = x,
                    y = y,
                    left = loc[0],
                    top = loc[1],
                    right = loc[0] + container.width,
                    bottom = loc[1] + container.height,
                    marginPx = dpToPx(16)
                )
            }
        }
        if (!overlaps) return

        withContext(Dispatchers.Main) {
            temporarilyHiddenForTap = true
            rootContainer?.visibility = View.GONE
        }
        delay(durationMs.coerceIn(120L, 1000L))
        withContext(Dispatchers.Main) {
            temporarilyHiddenForTap = false
            if (isOverlayAttached) {
                rootContainer?.visibility = View.VISIBLE
            }
        }
    }

    fun stop() {
        collectorJob?.cancel()
        graceJob?.cancel()
        collapseSettleJob?.cancel()
        FloatingOverlayCoordinator.activeController = null
        stateCollectorScope.launch(Dispatchers.Main.immediate) {
            detachOverlayViews()
        }
    }

    private fun clearPostTurnGrace() {
        graceJob?.cancel()
        graceJob = null
        if (withinPostTurnGrace.value) {
            withinPostTurnGrace.value = false
        }
    }

    private fun triggerPostTurnGrace() {
        graceJob?.cancel()
        withinPostTurnGrace.value = true
        graceJob = stateCollectorScope.launch {
            delay(2000L)
            withinPostTurnGrace.value = false
        }
    }

    private fun modeRank(mode: OverlayDisplayMode): Int = when (mode) {
        OverlayDisplayMode.BUBBLE -> 0
        OverlayDisplayMode.PILL -> 1
        OverlayDisplayMode.CARD -> 2
    }

    private fun applyOverlayUpdate(update: OverlayStateUpdate) {
        if (!update.show) {
            collapseSettleJob?.cancel()
            collapseSettleJob = null
            userExpandedCard.value = false
            uiState.value = update.uiState
            detachOverlayViews()
            return
        }
        val targetMode = update.uiState.mode
        val geo = update.uiState.geometry
        if (!isOverlayAttached) {
            uiState.value = update.uiState
            attachOverlayViews(targetMode, geo)
        } else {
            val prevMode = currentWindowMode ?: targetMode
            val isExpanding = modeRank(targetMode) > modeRank(prevMode)
            val isShrinking = modeRank(targetMode) < modeRank(prevMode)
            when {
                isExpanding -> {
                    collapseSettleJob?.cancel()
                    collapseSettleJob = null
                    applyWindowBoundsForMode(targetMode, geo)
                    uiState.value = update.uiState
                }
                isShrinking -> {
                    uiState.value = update.uiState
                    scheduleWindowShrinkAfterCollapse(targetMode)
                }
                else -> {
                    uiState.value = update.uiState
                    if (lastAppliedGeometry != geo) {
                        applyWindowBoundsForMode(targetMode, geo)
                    }
                }
            }
        }
        if (!temporarilyHiddenForTap && rootContainer?.visibility != View.VISIBLE) {
            rootContainer?.visibility = View.VISIBLE
        }
    }

    private fun scheduleWindowShrinkAfterCollapse(targetMode: OverlayDisplayMode) {
        collapseSettleJob?.cancel()
        collapseSettleJob = stateCollectorScope.launch(Dispatchers.Main) {
            delay(280L)
            if (isOverlayAttached && uiState.value.mode == targetMode) {
                applyWindowBoundsForMode(targetMode, cutoutGeometry.value)
            }
        }
    }

    private fun baseWindowFlags(watchOutsideTouch: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (watchOutsideTouch) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        return flags
    }

    private fun configureLayoutParamsForMode(
        params: WindowManager.LayoutParams,
        mode: OverlayDisplayMode,
        geo: CutoutGeometry
    ) {
        when (mode) {
            OverlayDisplayMode.BUBBLE -> {
                params.width = dpToPx(geo.bubbleWidthDp + 8)
                params.height = dpToPx(geo.bubbleHeightDp + 8)
                params.x = geo.horizontalOffsetPx
                params.y = geo.bubbleTopYPx
                params.flags = baseWindowFlags(watchOutsideTouch = false)
            }
            OverlayDisplayMode.PILL -> {
                params.width = dpToPx(geo.pillWidthDp + 8)
                params.height = dpToPx(76)
                params.x = 0
                params.y = geo.expandedTopYPx
                params.flags = baseWindowFlags(watchOutsideTouch = true)
            }
            OverlayDisplayMode.CARD -> {
                params.width = dpToPx(geo.cardWidthDp + 8)
                params.height = dpToPx(440).coerceAtMost((geo.screenHeightPx * 0.72f).toInt().coerceAtLeast(dpToPx(240)))
                params.x = 0
                params.y = geo.expandedTopYPx
                params.flags = baseWindowFlags(watchOutsideTouch = true)
            }
        }
        params.gravity = when (geo.anchorGravity) {
            IslandAnchorGravity.TOP_LEFT -> Gravity.TOP or Gravity.START
            IslandAnchorGravity.TOP_RIGHT -> Gravity.TOP or Gravity.END
            IslandAnchorGravity.TOP_CENTER -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            params.fitInsetsTypes = 0
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun applyWindowBoundsForMode(mode: OverlayDisplayMode, geo: CutoutGeometry) {
        val container = rootContainer ?: return
        val params = overlayParams ?: return
        configureLayoutParamsForMode(params, mode, geo)
        currentWindowMode = mode
        lastAppliedGeometry = geo
        if (isOverlayAttached) {
            runCatching { windowManager.updateViewLayout(container, params) }
        }
    }

    private fun attachOverlayViews(initialMode: OverlayDisplayMode, initialGeo: CutoutGeometry) {
        if (isOverlayAttached) return
        runCatching {
            val owner = OverlayLifecycleOwner().also { it.onAttach() }
            lifecycleOwner = owner

            val params = WindowManager.LayoutParams(
                dpToPx(initialGeo.bubbleWidthDp + 8),
                dpToPx(initialGeo.bubbleHeightDp + 8),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                baseWindowFlags(watchOutsideTouch = false),
                PixelFormat.TRANSLUCENT
            ).apply {
                configureLayoutParamsForMode(this, initialMode, initialGeo)
            }
            overlayParams = params
            currentWindowMode = initialMode
            lastAppliedGeometry = initialGeo

            val container = object : FrameLayout(service) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    if (ev.action == MotionEvent.ACTION_OUTSIDE && userExpandedCard.value) {
                        userExpandedCard.value = false
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }
            container.setViewTreeLifecycleOwner(owner)
            container.setViewTreeSavedStateRegistryOwner(owner)
            container.setViewTreeViewModelStoreOwner(owner)

            val composeView = ComposeView(service).apply {
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setViewTreeViewModelStoreOwner(owner)
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setContent {
                    val state by uiState.collectAsState()
                    DynamicIslandOverlayContent(
                        state = state,
                        onExpandCard = { userExpandedCard.value = true },
                        onCollapseCard = { userExpandedCard.value = false },
                        onSpeakNow = {
                            userExpandedCard.value = false
                            runtime.stateMachine.triggerManualWake()
                        },
                        onStopTurn = {
                            runtime.stateMachine.stopActiveTurn()
                        },
                        onApproveConfirmation = { approved ->
                            runtime.stateMachine.resolvePendingConfirmation(approved)
                        },
                        onOpenSarahApp = {
                            userExpandedCard.value = false
                            runCatching {
                                service.startActivity(
                                    Intent(service, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    }
                                )
                            }
                        },
                        onHideOverlay = {
                            userExpandedCard.value = false
                            FloatingOverlayCoordinator.setTemporarilyDismissed(true)
                        }
                    )
                }
            }

            container.addView(
                composeView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            rootContainer = container
            windowManager.addView(container, params)
            isOverlayAttached = true
            Log.i(PipelineConfig.LOG_TAG, "[Overlay] Attached Dynamic Island overlay window (cutout=${initialGeo.type}, mode=$initialMode)")
        }.onFailure {
            Log.e(PipelineConfig.LOG_TAG, "[Overlay] Failed to attach Dynamic Island: ${it.message}", it)
            detachOverlayViews()
        }
    }

    private fun detachOverlayViews() {
        collapseSettleJob?.cancel()
        collapseSettleJob = null
        val container = rootContainer
        if (isOverlayAttached && container != null) {
            runCatching { windowManager.removeViewImmediate(container) }
            Log.i(PipelineConfig.LOG_TAG, "[Overlay] Detached Dynamic Island overlay window")
        }
        isOverlayAttached = false
        temporarilyHiddenForTap = false
        currentWindowMode = null
        lastAppliedGeometry = null
        rootContainer = null
        overlayParams = null
        lifecycleOwner?.onDestroy()
        lifecycleOwner = null
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            service.resources.displayMetrics
        ).toInt()
    }
}

@Composable
private fun DynamicIslandOverlayContent(
    state: OverlayUiState,
    onExpandCard: () -> Unit,
    onCollapseCard: () -> Unit,
    onSpeakNow: () -> Unit,
    onStopTurn: () -> Unit,
    onApproveConfirmation: (Boolean) -> Unit,
    onOpenSarahApp: () -> Unit,
    onHideOverlay: () -> Unit
) {
    val palette = if (state.darkTheme) ObsidianDark else WarmAlabasterLight
    val mode = state.mode
    val geo = state.geometry
    val isActive = FloatingOverlayLogic.isActivePhase(state.snapshot.phase)

    val morphSpring = spring<androidx.compose.ui.unit.Dp>(
        dampingRatio = 0.85f,
        stiffness = 620f
    )
    val targetWidth by animateDpAsState(
        targetValue = when (mode) {
            OverlayDisplayMode.BUBBLE -> geo.bubbleWidthDp.dp
            OverlayDisplayMode.PILL -> geo.pillWidthDp.dp
            OverlayDisplayMode.CARD -> geo.cardWidthDp.dp
        },
        animationSpec = morphSpring,
        label = "island_width"
    )
    val surfaceColor by animateColorAsState(
        targetValue = if (mode == OverlayDisplayMode.BUBBLE) Color(0xFF141413) else palette.card,
        animationSpec = tween(160),
        label = "island_surface"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            mode == OverlayDisplayMode.BUBBLE && isActive -> palette.sienna.copy(alpha = 0.72f)
            mode == OverlayDisplayMode.BUBBLE -> Color(0xFF2D2B28)
            isActive -> palette.sienna.copy(alpha = 0.55f)
            else -> palette.hairline
        },
        animationSpec = tween(160),
        label = "island_border"
    )

    val fixedShape = RoundedCornerShape(24.dp)
    val outerModifier = if (mode == OverlayDisplayMode.CARD && state.snapshot.pendingConfirmation == null) {
        Modifier
            .fillMaxSize()
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onCollapseCard
            )
    } else {
        Modifier.fillMaxSize()
    }

    Box(
        modifier = outerModifier,
        contentAlignment = Alignment.TopCenter
    ) {
        Surface(
            shape = fixedShape,
            color = surfaceColor,
            shadowElevation = 0.dp,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .width(targetWidth)
                .animateContentSize(
                    animationSpec = spring(
                        dampingRatio = 0.85f,
                        stiffness = 620f
                    )
                )
                .clip(fixedShape)
                .let { mod ->
                    if (mode == OverlayDisplayMode.CARD) {
                        mod.clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = {}
                        )
                    } else {
                        mod.clickable(onClick = onExpandCard)
                    }
                }
        ) {
            when (mode) {
                OverlayDisplayMode.BUBBLE -> CompactDynamicIslandRow(
                    palette = palette,
                    snapshot = state.snapshot,
                    activeTasksCount = state.activeTasks.size,
                    centerGapWidthDp = geo.centerGapWidthDp
                )
                OverlayDisplayMode.PILL -> Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    ActiveDynamicIslandPill(
                        palette = palette,
                        snapshot = state.snapshot,
                        activeTasks = state.activeTasks,
                        pillWidthDp = geo.pillWidthDp,
                        onStopTurn = onStopTurn,
                        onSpeakNow = onSpeakNow
                    )
                }
                OverlayDisplayMode.CARD -> {
                    val density = androidx.compose.ui.platform.LocalDensity.current.density.coerceAtLeast(1f)
                    val maxCardHeightDp = ((geo.screenHeightPx / density) * 0.70f)
                        .toInt()
                        .coerceIn(220, 420)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxCardHeightDp.dp)
                            .verticalScroll(rememberScrollState()),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        ExpandedDynamicIslandCard(
                            palette = palette,
                            snapshot = state.snapshot,
                            activeTasks = state.activeTasks,
                            cardWidthDp = geo.cardWidthDp,
                            onCollapse = onCollapseCard,
                            onSpeakNow = onSpeakNow,
                            onStopTurn = onStopTurn,
                            onApproveConfirmation = onApproveConfirmation,
                            onOpenSarahApp = onOpenSarahApp,
                            onHideOverlay = onHideOverlay
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactDynamicIslandRow(
    palette: SarahPalette,
    snapshot: PipelineUiSnapshot,
    activeTasksCount: Int,
    centerGapWidthDp: Int
) {
    val isActive = FloatingOverlayLogic.isActivePhase(snapshot.phase) || activeTasksCount > 0
    val dotScale = if (isActive) {
        val pulseTransition = rememberInfiniteTransition(label = "island_compact_pulse")
        val animated by pulseTransition.animateFloat(
            initialValue = 0.88f,
            targetValue = 1.18f,
            animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
            label = "island_compact_dot_scale"
        )
        animated
    } else {
        1.0f
    }
    val dotColor by animateColorAsState(
        targetValue = when {
            snapshot.micMuted || snapshot.callPaused -> Color(0xFF8B8980)
            isActive -> palette.sienna
            else -> palette.sage
        },
        animationSpec = tween(160),
        label = "island_compact_dot"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        SarahBrandMark(
            size = 18.dp,
            outerColor = Color(0xFFF5F4EF),
            centerColor = palette.sienna
        )

        if (centerGapWidthDp > 0) {
            // Straddles the top-center camera punch-hole
            Spacer(Modifier.width(centerGapWidthDp.dp))
        } else {
            Spacer(Modifier.width(10.dp))
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (activeTasksCount > 0) {
                Text(
                    text = activeTasksCount.coerceAtMost(9).toString(),
                    color = Color(0xFFF5F4EF),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .scale(dotScale)
                    .clip(CircleShape)
                    .background(dotColor)
            )
        }
    }
}

@Composable
private fun ActiveDynamicIslandPill(
    palette: SarahPalette,
    snapshot: PipelineUiSnapshot,
    activeTasks: List<AutonomousTaskEntity>,
    pillWidthDp: Int,
    onStopTurn: () -> Unit,
    onSpeakNow: () -> Unit
) {
    val isActive = FloatingOverlayLogic.isActivePhase(snapshot.phase)
    val badgeScale = if (isActive) {
        val pulseTransition = rememberInfiniteTransition(label = "island_pill_pulse")
        val animated by pulseTransition.animateFloat(
            initialValue = 0.92f,
            targetValue = 1.10f,
            animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
            label = "island_pill_scale"
        )
        animated
    } else {
        1.0f
    }

    val titleText = when {
        snapshot.pendingConfirmation != null -> "Confirm action"
        isActive -> friendlyPhaseLabel(snapshot.phase, snapshot.micMuted, snapshot.callPaused)
        activeTasks.isNotEmpty() -> "${activeTasks.size} background task active"
        else -> "Done"
    }

    val detailText = when {
        snapshot.recentActionSteps.isNotEmpty() -> snapshot.recentActionSteps.last()
        snapshot.phase == ConversationPhase.LISTENING || snapshot.phase == ConversationPhase.SPEAKING ->
            snapshot.liveTranscript.ifBlank { "Speak normally..." }
        snapshot.assistantReply.isNotBlank() ->
            EmotionTagNormalizer.stripTagsForDisplay(snapshot.assistantReply)
        activeTasks.isNotEmpty() -> activeTasks.first().title
        else -> snapshot.liveTranscript.ifBlank { "Ready" }
    }

    Row(
        modifier = Modifier
            .requiredWidth(pillWidthDp.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .scale(badgeScale)
                .clip(CircleShape)
                .background(if (isActive) palette.siennaSoft else palette.sageSoft),
            contentAlignment = Alignment.Center
        ) {
            SarahBrandMark(
                size = 19.dp,
                outerColor = palette.ink,
                centerColor = palette.sienna
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = titleText,
                color = palette.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (detailText.isNotBlank()) {
                Text(
                    text = detailText,
                    color = palette.muted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (isActive) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(palette.dangerSoft)
                    .clickable(onClick = onStopTurn),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Stop,
                    contentDescription = "Stop",
                    tint = palette.danger,
                    modifier = Modifier.size(18.dp)
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(palette.siennaSoft)
                    .clickable(onClick = onSpeakNow),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Mic,
                    contentDescription = "Speak",
                    tint = palette.sienna,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun ExpandedDynamicIslandCard(
    palette: SarahPalette,
    snapshot: PipelineUiSnapshot,
    activeTasks: List<AutonomousTaskEntity>,
    cardWidthDp: Int,
    onCollapse: () -> Unit,
    onSpeakNow: () -> Unit,
    onStopTurn: () -> Unit,
    onApproveConfirmation: (Boolean) -> Unit,
    onOpenSarahApp: () -> Unit,
    onHideOverlay: () -> Unit
) {
    val isActive = FloatingOverlayLogic.isActivePhase(snapshot.phase)
    val confirmation = snapshot.pendingConfirmation
    val cleanReply = EmotionTagNormalizer.stripTagsForDisplay(snapshot.assistantReply)

    Column(
        modifier = Modifier
            .requiredWidth(cardWidthDp.dp)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(if (isActive) palette.siennaSoft else palette.stone),
                contentAlignment = Alignment.Center
            ) {
                SarahBrandMark(
                    size = 19.dp,
                    outerColor = palette.ink,
                    centerColor = palette.sienna
                )
            }
            Spacer(Modifier.width(9.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Sarah",
                    color = palette.ink,
                    fontFamily = EditorialSerif,
                    fontSize = 17.sp
                )
                Text(
                    text = friendlyPhaseLabel(snapshot.phase, snapshot.micMuted, snapshot.callPaused),
                    color = if (isActive) palette.sienna else palette.muted,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(palette.stone)
                    .clickable(onClick = onCollapse),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.ExpandLess,
                    contentDescription = "Collapse",
                    tint = palette.ink,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        if (confirmation != null) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.siennaSoft,
                border = BorderStroke(1.dp, palette.sienna.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = palette.sienna,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Approval Needed",
                            color = palette.ink,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = confirmation.actionDesc,
                        color = palette.ink,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    val confirmDetail = listOf(confirmation.targetLabel, confirmation.reason)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    if (confirmDetail.isNotBlank()) {
                        Text(
                            text = confirmDetail,
                            color = palette.muted,
                            fontSize = 11.5.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onApproveConfirmation(true) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.sage,
                                contentColor = palette.card
                            ),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Check, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Approve", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            onClick = { onApproveConfirmation(false) },
                            border = BorderStroke(1.dp, palette.danger),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Close, null, tint = palette.danger, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Deny", color = palette.danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        if (snapshot.liveTranscript.isNotBlank() || cleanReply.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = palette.stone,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (snapshot.liveTranscript.isNotBlank()) {
                        Text(
                            text = "You: ${snapshot.liveTranscript}",
                            color = palette.muted,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (cleanReply.isNotBlank()) {
                        Text(
                            text = cleanReply,
                            color = palette.ink,
                            fontSize = 12.5.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (snapshot.recentActionSteps.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "Live Progress",
                    color = palette.muted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                val steps = snapshot.recentActionSteps.takeLast(5)
                steps.forEachIndexed { idx, step ->
                    val isLatest = idx == steps.lastIndex && isActive
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (isLatest) palette.sienna else palette.sage)
                        )
                        Text(
                            text = step,
                            color = if (isLatest) palette.ink else palette.muted,
                            fontSize = 12.sp,
                            fontWeight = if (isLatest) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (activeTasks.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = palette.sageSoft,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = null,
                        tint = palette.sage,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "${activeTasks.size} background task(s): ${activeTasks.first().title}",
                        color = palette.ink,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        HorizontalDivider(color = palette.hairline)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OverlayQuickActionButton(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Mic,
                label = "Speak",
                fg = palette.sienna,
                bg = palette.siennaSoft,
                onClick = onSpeakNow
            )
            OverlayQuickActionButton(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Stop,
                label = "Stop",
                fg = if (isActive) palette.danger else palette.muted,
                bg = if (isActive) palette.dangerSoft else palette.stone,
                onClick = onStopTurn
            )
            OverlayQuickActionButton(
                modifier = Modifier.weight(1f),
                icon = Icons.AutoMirrored.Rounded.OpenInNew,
                label = "Open",
                fg = palette.ink,
                bg = palette.stone,
                onClick = onOpenSarahApp
            )
            OverlayQuickActionButton(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.VisibilityOff,
                label = "Hide",
                fg = palette.muted,
                bg = palette.stone,
                onClick = onHideOverlay
            )
        }
    }
}

@Composable
private fun OverlayQuickActionButton(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    fg: Color,
    bg: Color,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = fg, modifier = Modifier.size(16.dp))
        Text(text = label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}
