package com.android.systemui.axdynamicbar.ui

import android.os.SystemClock
import com.android.systemui.animation.Expandable
import com.android.systemui.axdynamicbar.domain.AxDynamicBarInteractor
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.biometrics.AuthController
import com.android.systemui.biometrics.domain.interactor.UdfpsOverlayInteractor
import com.android.systemui.classifier.domain.interactor.FalsingInteractor
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.statusbar.KeyguardIndicationController
import com.android.systemui.statusbar.chips.ui.model.OngoingActivityChipModel
import com.android.systemui.statusbar.pipeline.battery.domain.interactor.BatteryInteractor
import com.android.systemui.statusbar.policy.BatteryController
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class AxDynamicBarChipState(
    val event: IslandEvent,
    val eventCount: Int,
    /** Persistent user pin — khong doi khi FG suppress tam. */
    val pinnedIndex: Int,
    /**
     * Index UI visible (topEvent) — co the khac [pinnedIndex] khi pin dang suppress.
     */
    val visibleSelectedIndex: Int = pinnedIndex,
    val allEvents: List<IslandEvent>,
    val notificationAlert: IslandEvent.Notification? = null,
    /**
     * Hidden for owner foreground or pending run confirmation; composition survives.
     * Khac event remove / dummy↔real handoff.
     */
    val ownerAppVisualHidden: Boolean = false,
    /** Number of IDs suppressed by actual foreground ownership. */
    val foregroundSuppressedCount: Int = 0,
    /** Package FG that (raw) — Chip tokenize khi log AxDbAppPill. */
    val foregroundPackage: String? = null,
    /** Total visually suppressed IDs; owner and pending sets can overlap. */
    val visuallySuppressedCount: Int = foregroundSuppressedCount,
)

data class KeyguardBatteryInfo(
    val level: Int,
    val isCharging: Boolean,
    val isPowerSave: Boolean,
    val isWireless: Boolean,
    val timeRemaining: String?,
)

@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class AxDynamicBarChipViewModel
@Inject
constructor(
    @Application private val applicationScope: CoroutineScope,
    val interactor: AxDynamicBarInteractor,
    batteryInteractor: BatteryInteractor,
    private val batteryController: BatteryController,
    authController: AuthController,
    udfpsOverlayInteractor: UdfpsOverlayInteractor,
    private val keyguardIndicationController: KeyguardIndicationController,
    val keyguardExpansion: AxDynamicBarKeyguardExpansion,
    val statusBarExpansion: AxDynamicBarStatusBarExpansion,
    private val falsingInteractor: FalsingInteractor,
) {
    /** Goi ngay ACTION_DOWN (pointerInteropFilter) — tranh falsing FP unlock. */
    fun avoidFalsingGesture() {
        falsingInteractor.avoidGesture()
    }

    val isLowUdfps: StateFlow<Boolean> =
        udfpsOverlayInteractor.udfpsOverlayParams
            .map { params ->
                if (!authController.isUdfpsSupported) return@map false
                val sensorBottom = params.sensorBounds.bottom
                val displayHeight = params.naturalDisplayHeight
                if (displayHeight <= 0) return@map false
                sensorBottom > displayHeight * LOW_UDFPS_THRESHOLD
            }
            .distinctUntilChanged()
            .stateIn(applicationScope, SharingStarted.Eagerly, false)

    val chipState: StateFlow<AxDynamicBarChipState?> =
        interactor.uiState
            .map { uiState ->
                val alert = uiState.notificationAlert
                val ownerAppHidden =
                    uiState.visuallySuppressedIds.isNotEmpty() &&
                        uiState.visibleEvents.isEmpty() &&
                        alert == null &&
                        uiState.events.any { it.id in uiState.visuallySuppressedIds }
                // Keep the same composition while hidden or awaiting Clock confirmation.
                if (!uiState.shouldShow && !ownerAppHidden) return@map null
                if (!uiState.hasUnderlyingChipEvents && alert == null) return@map null
                val topEvent =
                    uiState.topEvent
                        ?: alert
                        ?: uiState.events.firstOrNull { it.id in uiState.visuallySuppressedIds }
                        ?: return@map null
                AxDynamicBarChipState(
                    event = topEvent,
                    eventCount = uiState.events.count { it !is IslandEvent.Notification },
                    pinnedIndex = uiState.pinnedEventIndex,
                    visibleSelectedIndex = uiState.visibleSelectedIndex,
                    allEvents = uiState.events,
                    notificationAlert = alert,
                    ownerAppVisualHidden = ownerAppHidden,
                    foregroundSuppressedCount = uiState.foregroundSuppressedIds.size,
                    foregroundPackage = uiState.foregroundPackage,
                    visuallySuppressedCount = uiState.visuallySuppressedIds.size,
                )
            }
            .distinctUntilChanged()
            .stateIn(applicationScope, SharingStarted.Lazily, null)

    val isEnabled: StateFlow<Boolean> = interactor.settings.isEnabled
    val isKeyguardEnabled: StateFlow<Boolean> = interactor.settings.isKeyguardEnabled
    val keyguardBatteryChipMode: StateFlow<Int> = interactor.settings.keyguardBatteryChipMode
    val isKeyguardMusicPillEnabled: StateFlow<Boolean> = interactor.settings.isKeyguardMusicPillEnabled
    val mediaUseWaveform: StateFlow<Boolean> = interactor.mediaUseWaveform
    val chipStyle: StateFlow<Int> = interactor.settings.chipStyle

    val keyguardBatteryInfo: StateFlow<KeyguardBatteryInfo> =
        combine(
            batteryInteractor.level,
            batteryInteractor.isCharging,
            batteryInteractor.powerSave,
            batteryInteractor.batteryTimeRemainingEstimate,
        ) { level, charging, powerSave, timeRemaining ->
            KeyguardBatteryInfo(
                level = level ?: 0,
                isCharging = charging,
                isPowerSave = powerSave,
                isWireless = batteryController.isPluggedInWireless,
                timeRemaining = timeRemaining,
            )
        }.stateIn(
            applicationScope,
            SharingStarted.Lazily,
            KeyguardBatteryInfo(0, false, false, false, null),
        )

    init {
        interactor.onKeyguardCollapseRequested = { keyguardExpansion.collapse() }
        applicationScope.launch {
            var previousCallId: String? = null
            interactor.uiState
                .map { state ->
                    state.events.firstNotNullOfOrNull { event ->
                        (event as? IslandEvent.Call)?.takeIf { it.callType == "Phone:incoming" }
                    }
                }
                .distinctUntilChangedBy { it?.id }
                .collect { call ->
                    if (call != null) {
                        interactor.dismissAllNotificationAlertsImmediate(notifyExpansion = false)
                        if (interactor.isOnKeyguard.value) {
                            keyguardExpansion.expand(incomingCall = call)
                        } else {
                            statusBarExpansion.expand(incomingCall = call)
                        }
                    } else {
                        previousCallId?.let { id ->
                            if (statusBarExpansion.incomingCall.value?.id == id) {
                                statusBarExpansion.collapse()
                            }
                            if (keyguardExpansion.incomingCall.value?.id == id) {
                                keyguardExpansion.collapse()
                            }
                        }
                    }
                    previousCallId = call?.id
                }
        }
        // Dem nguoc het gio → mo pill dung timer do (giong cuoc goi den; multi-timer dung onlyEventId).
        observeTimerExpiryAutoExpand()
    }

    /**
     * Schedule expand 1 lan / (event.id + moc end). Khong restart job neu cung stamp dang chay.
     * Bo qua khi co cuoc goi den (collector call dang giu expand/collapse).
     */
    private fun observeTimerExpiryAutoExpand() {
        applicationScope.launch {
            val expiryJobs = ConcurrentHashMap<String, Job>()
            val scheduledStamp = ConcurrentHashMap<String, String>()
            val firedStamps = ConcurrentHashMap.newKeySet<String>()
            interactor.uiState
                .map { state ->
                    state.events
                        .filterIsInstance<IslandEvent.Timer>()
                        .mapNotNull { timer ->
                            if (timer.isPaused) return@mapNotNull null
                            val endEr = timer.endElapsedRealtimeMs
                            val endWall = timer.endTimeMs
                            if (endEr <= 0L && endWall <= 0L) null
                            else TimerExpiryWatch(timer.id, endEr, endWall)
                        }
                        .associateBy { it.id }
                }
                .distinctUntilChanged()
                .collect { watches ->
                    for (id in expiryJobs.keys - watches.keys) {
                        expiryJobs.remove(id)?.cancel()
                        scheduledStamp.remove(id)
                        firedStamps.removeIf { it.startsWith("$id#") }
                    }
                    for ((id, watch) in watches) {
                        val stamp = watch.stamp()
                        if (stamp in firedStamps) continue
                        if (scheduledStamp[id] == stamp && expiryJobs[id]?.isActive == true) {
                            continue
                        }
                        val remainingMs = watch.remainingMs()
                        expiryJobs.remove(id)?.cancel()
                        scheduledStamp[id] = stamp
                        expiryJobs[id] =
                            launch {
                                if (remainingMs > 0L) delay(remainingMs)
                                if (!shouldFireTimerExpiryExpand(id, stamp)) return@launch
                                if (!firedStamps.add(stamp)) return@launch
                                expandForTimerExpiry(id)
                            }
                    }
                }
        }
    }

    private fun shouldFireTimerExpiryExpand(eventId: String, stamp: String): Boolean {
        if (hasIncomingCall()) return false
        val current =
            interactor.uiState.value.events
                .filterIsInstance<IslandEvent.Timer>()
                .firstOrNull { it.id == eventId } ?: return false
        if (current.isPaused) return false
        return TimerExpiryWatch(
                current.id,
                current.endElapsedRealtimeMs,
                current.endTimeMs,
            )
            .stamp() == stamp
    }

    private fun hasIncomingCall(): Boolean =
        interactor.uiState.value.events.any {
            it is IslandEvent.Call && it.callType == "Phone:incoming"
        }

    private fun expandForTimerExpiry(eventId: String) {
        interactor.dismissAllNotificationAlertsImmediate(notifyExpansion = false)
        interactor.pinEventById(eventId)
        if (interactor.isOnKeyguard.value) {
            keyguardExpansion.expand(eventId)
        } else {
            statusBarExpansion.expand(eventId)
        }
    }

    /** Moc het gio timer — schedule expand 1 lan / (id + end). */
    private data class TimerExpiryWatch(
        val id: String,
        val endElapsedRealtimeMs: Long,
        val endTimeMs: Long,
    ) {
        fun stamp(): String = "$id#$endElapsedRealtimeMs#$endTimeMs"

        fun remainingMs(
            nowElapsedMs: Long = SystemClock.elapsedRealtime(),
            nowWallMs: Long = System.currentTimeMillis(),
        ): Long =
            when {
                endElapsedRealtimeMs > 0L -> endElapsedRealtimeMs - nowElapsedMs
                endTimeMs > 0L -> endTimeMs - nowWallMs
                else -> Long.MAX_VALUE
            }
    }

    // Re-compute charging string whenever battery info changes
    val batteryString: StateFlow<String> =
        keyguardBatteryInfo
            .map {
                if (it.isCharging) {
                    formatChargingString(keyguardIndicationController.powerChargingString)
                } else {
                    ""
                }
            }
            .distinctUntilChanged()
            .stateIn(applicationScope, SharingStarted.Lazily, "")

    val isOnKeyguard: StateFlow<Boolean> = interactor.isOnKeyguard

    val isKeyguardFadingAway: StateFlow<Boolean> = interactor.isKeyguardFadingAway

    val isBouncerShowing: StateFlow<Boolean> = interactor.isBouncerShowing

    private val _keyguardCarrierText = MutableStateFlow("")
    val keyguardCarrierText: StateFlow<String> = _keyguardCarrierText.asStateFlow()

    fun updateKeyguardCarrierText(text: String) {
        _keyguardCarrierText.value = text
    }

    /** Hides the keyguard indication text while the chip is drawn in its place. */
    fun setKeyguardIndicationSuppressed(suppressed: Boolean) {
        keyguardIndicationController.setSuppressIndication(suppressed)
    }

    private val _chipCenterXFraction = MutableStateFlow(0.5f)
    val chipCenterXFraction: StateFlow<Float> = _chipCenterXFraction.asStateFlow()

    fun updateChipCenterX(fraction: Float) {
        if (fraction.isFinite()) _chipCenterXFraction.value = fraction.coerceIn(0f, 1f)
    }

    val isAlertExpanded: StateFlow<Boolean> = statusBarExpansion.isAlertExpanded

    val isExpanded: StateFlow<Boolean> = statusBarExpansion.isExpanded

    val isKeyguardExpanded: StateFlow<Boolean> = keyguardExpansion.isExpanded

    @Volatile private var outsideCollapseDownTime = NO_OUTSIDE_COLLAPSE

    fun collapseFromOutsideTouch(downTime: Long) {
        if (!statusBarExpansion.isExpanded.value || downTime <= 0L) return
        outsideCollapseDownTime = downTime
        statusBarExpansion.collapse()
    }

    fun chipTapClosesPanel(downTime: Long): Boolean {
        val outside = outsideCollapseDownTime
        outsideCollapseDownTime = NO_OUTSIDE_COLLAPSE
        val sameGesture =
            outside != NO_OUTSIDE_COLLAPSE && abs(downTime - outside) <= SAME_GESTURE_TOLERANCE_MS
        return sameGesture || statusBarExpansion.isExpanded.value
    }

    fun cycleNext() = interactor.cycleNext()

    fun cyclePrev() = interactor.cyclePrev()

    /** Pin event theo id (stack reorder commit Samsung Now Bar). */
    fun pinEventById(eventId: String) = interactor.pinEventById(eventId)

    fun dismissEvent(event: IslandEvent) = interactor.dismissEvent(event)

    fun togglePlayPause(mediaKey: String) = interactor.togglePlayPause(mediaKey)

    fun skipNext(mediaKey: String) = interactor.skipNext(mediaKey)

    fun skipPrev(mediaKey: String) = interactor.skipPrev(mediaKey)

    fun toggleTorch() = interactor.toggleTorch()

    fun launchNotificationFromKeyguard(event: IslandEvent.Notification) {
        interactor.launchNotificationDismissingKeyguard(event)
    }

    fun handleAospChipTap(event: IslandEvent.AospChip, expandable: Expandable): Boolean {
        val active = event.active
        return when (val behavior = active.clickBehavior) {
            is OngoingActivityChipModel.ClickBehavior.ShowHeadsUpNotification -> {
                behavior.onClick()
                true
            }
            is OngoingActivityChipModel.ClickBehavior.HideHeadsUpNotification -> {
                behavior.onClick()
                true
            }
            is OngoingActivityChipModel.ClickBehavior.ExpandAction -> {
                behavior.onClick(expandable)
                true
            }
            is OngoingActivityChipModel.ClickBehavior.None -> false
        }
    }

    companion object {
        private const val LOW_UDFPS_THRESHOLD = 0.93f
        private const val NO_OUTSIDE_COLLAPSE = -1L
        private const val SAME_GESTURE_TOLERANCE_MS = 100L
    }

    private fun formatChargingString(text: String?): String {
        val cleaned = text?.trim()
        return if (cleaned.isNullOrEmpty()) "" else cleaned
    }
}
