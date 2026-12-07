package com.example.autoloopkaroo.controller

import android.content.Context
import android.util.Log
import com.example.autoloopkaroo.R
import com.example.autoloopkaroo.data.MAX_PAGES
import com.example.autoloopkaroo.data.ScrollConfig
import com.example.autoloopkaroo.data.saveScrollEnabled
import com.example.autoloopkaroo.data.scrollConfigFlow
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.ActiveRidePage
import io.hammerhead.karooext.models.ActiveRideProfile
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.InRideAlert
import io.hammerhead.karooext.models.Lap
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.PerformHardwareAction
import io.hammerhead.karooext.models.PlayBeepPattern
import io.hammerhead.karooext.models.RideProfile
import io.hammerhead.karooext.models.RideState
import io.hammerhead.karooext.models.ShowMapPage
import io.hammerhead.karooext.models.StreamState
import io.hammerhead.karooext.models.UserProfile
import com.example.autoloopkaroo.data.DistanceUnits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "AutoScrollController"

private const val RESUME_ALERT_DELAY_MS = 3_000L
/** No page event this long after a burst: a press was lost (screen off, Control Center): the loop goes on. */
private const val BURST_WATCHDOG_MS = 5_000L
/** A failed press is tried again after this, not at once. */
private const val PRESS_RETRY_MS = 2_000L

/** The scroll decisions with no Android in them, for the tests. */
object ScrollLogic {
    /**
     * The presses to reach the next page that has a dwell, and that page; null when there is none but [current]
     * (one page, or every other page at 0 s): then nothing is pressed (Gemini 6.A.3, 6/12/2026: all pages at 0 s
     * pressed a whole round at once, forever).
     */
    fun burst(current: Int, size: Int, dwell: (Int) -> Long): Pair<Int, Int>? {
        if (size < 2) return null
        var presses = 1
        var next = (current + 1) % size
        while (dwell(next) == 0L && presses < size) {
            presses++
            next = (next + 1) % size
        }
        return if (next == current || dwell(next) == 0L) null else presses to next
    }

    /** A real distance to the next turn: 0, negative or not a number is "no turn" (end of route, rerouting). */
    fun validTurnDistance(d: Double): Boolean = d.isFinite() && d > 0.0

    /** Presses (each one page forward, wrapping) from page [from] back to page [to]; 0 when already there. */
    fun pressesTo(from: Int, to: Int, size: Int): Int = if (size <= 0) 0 else ((to - from) % size + size) % size
}

enum class ScrollState { INACTIVE, SCROLLING, NEAR_CUE, POST_TURN, PAUSED }

class AutoScrollController(
    private val context: Context,
    private val karooSystem: KarooSystemService
) {
    // One thread for every state change (Gemini 6.A.5): the consumers run on Binder threads and hand their
    // events here, the loop and the timers run here too
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(Dispatchers.Default.limitedParallelism(1) + SupervisorJob())

    @Volatile private var scrollState = ScrollState.INACTIVE
    @Volatile private var stateBeforeCue = ScrollState.INACTIVE
    @Volatile private var rideActive = false

    @Volatile private var currentPageIndex = 0
    /**
     * With the rotation off, the page the map was shown over for a turn: after the turn it comes back (Panarotta,
     * 7/12/2026, it stayed on the map). -1: none, the rider was on the map already or moved to another page by hand.
     */
    @Volatile private var pageBeforeCue = -1
    // Pages set to 0 s are skipped with presses sent back to back; the page events of
    // the skipped ones arrive too and are ignored until burstTarget shows up (2 s at most).
    @Volatile private var burstTarget = -1
    @Volatile private var burstAt = 0L
    @Volatile private var pages: List<RideProfile.Page> = emptyList()
    @Volatile private var config = ScrollConfig()
    /** The saved settings came: before them [config] is the default, and their first value is no toggle. */
    private var configLoaded = false

    private var scrollJob: Job? = null
    private var nearCueJob: Job? = null
    private var resumeAlertJob: Job? = null
    @Volatile private var started = false

    @Volatile private var lastDistanceToTurn = Double.MAX_VALUE
    @Volatile private var odometerAtTurn = 0.0
    @Volatile private var currentOdometer = 0.0

    private val consumerIds = mutableListOf<String>()
    private val navConsumerIds = mutableListOf<String>()   // changed on the scope, cleared by stop(): under its lock

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true

        scope.launch {
            context.scrollConfigFlow().debounce(300L).collect { cfg ->
                val old = config
                config = cfg
                // The saved settings at start: no "Auto Loop ON" and beep each time the Karoo starts (Gemini 6.A.1)
                if (!configLoaded) {
                    configLoaded = true
                    if (rideActive && cfg.isEnabled) when (scrollState) {
                        ScrollState.INACTIVE -> enterScrolling(notify = cfg.autoAlerts)
                        // a turn caught before the settings came: the loop starts after it (Gemini 9.E.1)
                        ScrollState.NEAR_CUE, ScrollState.POST_TURN -> stateBeforeCue = ScrollState.SCROLLING
                        else -> {}
                    }
                    return@collect
                }
                if (cfg.isEnabled != old.isEnabled) {
                    if (rideActive) {
                        if (cfg.isEnabled) when (scrollState) {
                            ScrollState.INACTIVE -> enterScrolling()
                            // Turned on next to a turn: the map stays, the loop starts after it (Gemini 6.A.4)
                            ScrollState.NEAR_CUE, ScrollState.POST_TURN -> {
                                stateBeforeCue = ScrollState.SCROLLING
                                notifyToggle(true)
                            }
                            else -> {}
                        } else {
                            enterInactive()
                        }
                    } else {
                        notifyToggle(cfg.isEnabled)
                    }
                } else if (cfg.pageDwellMs != old.pageDwellMs && scrollState == ScrollState.SCROLLING) {
                    scheduleNextScroll()   // new dwells: also a loop that had nothing to press may move again
                }
            }
        }

        consumerIds += karooSystem.addConsumer { state: RideState -> scope.launch { onRideState(state) } }

        consumerIds += karooSystem.addConsumer { event: ActiveRideProfile ->
            scope.launch { pages = event.profile.pages.take(MAX_PAGES) }
        }

        consumerIds += karooSystem.addConsumer { event: ActiveRidePage -> scope.launch { onPage(event) } }
        // feet in the settings for the riders who chose them on the Karoo
        consumerIds += karooSystem.addConsumer { p: UserProfile ->
            DistanceUnits.imperial = p.preferredUnit.distance == UserProfile.PreferredUnit.UnitType.IMPERIAL
        }

        consumerIds += karooSystem.addConsumer { lap: Lap ->
            scope.launch {
                Log.d(TAG, "Lap #${lap.number} trigger=${lap.trigger}")
                if (config.lapButtonPauses) togglePause() else Log.d(TAG, "Lap ignored: bottom-left button option is off")
            }
        }
    }

    private fun onRideState(state: RideState) {
            when (state) {
                RideState.Recording -> {
                    rideActive = true
                    subscribeToNavigationStreams()
                    if (configLoaded && config.isEnabled && scrollState == ScrollState.INACTIVE) {
                        // The ride started or resumed by itself: an alert only with "Automatic alerts" on
                        enterScrolling(notify = config.autoAlerts)
                    }
                }
                else -> {
                    rideActive = false
                    pauseNavigationStreams()
                    // Manual pause must survive ride auto-pause: only a ride end (Idle) clears it
                    val keepPaused = state is RideState.Paused && scrollState == ScrollState.PAUSED
                    if (scrollState != ScrollState.INACTIVE && !keepPaused) {
                        scrollJob?.cancel()
                        nearCueJob?.cancel()
                        resumeAlertJob?.cancel()
                        scrollState = ScrollState.INACTIVE
                        stateBeforeCue = ScrollState.INACTIVE
                        pageBeforeCue = -1
                        if (config.autoAlerts) notifyToggle(false)
                    }
                }
            }
    }

    private fun onPage(event: ActiveRidePage) {
        val idx = pages.indexOf(event.page)
        if (idx < 0) return
        if (burstTarget >= 0 && idx != burstTarget && System.currentTimeMillis() - burstAt < 2_000L) return
        burstTarget = -1
        currentPageIndex = idx
        // the rider chose another page by hand during the turn: no going back to the old one (Gemini 17.D)
        if (pageBeforeCue >= 0 && (scrollState == ScrollState.NEAR_CUE || scrollState == ScrollState.POST_TURN) &&
            !pages[idx].mapPage && idx != pageBeforeCue) pageBeforeCue = -1
        if (scrollState == ScrollState.SCROLLING) scheduleNextScroll()
    }

    private fun togglePause() {
        when (scrollState) {
            ScrollState.SCROLLING -> pauseRotation()
            ScrollState.NEAR_CUE, ScrollState.POST_TURN -> {
                if (stateBeforeCue == ScrollState.SCROLLING) pauseRotation()
            }
            ScrollState.PAUSED -> enterScrolling()
            ScrollState.INACTIVE -> {}
        }
    }

    private fun pauseRotation() {
        Log.d(TAG, "Pause toggle → PAUSED")
        scrollJob?.cancel()
        nearCueJob?.cancel()
        resumeAlertJob?.cancel()
        scrollState = ScrollState.PAUSED
        stateBeforeCue = ScrollState.INACTIVE
        try {
            karooSystem.dispatch(ShowMapPage(zoom = false))
        } catch (e: Exception) {
            Log.e(TAG, "dispatch ShowMapPage failed", e)
        }
        notifyToggle(false, R.string.alert_scroll_paused)
    }

    private fun subscribeToNavigationStreams() = synchronized(navConsumerIds) {
        if (navConsumerIds.isNotEmpty()) return

        navConsumerIds += karooSystem.addConsumer(
            OnStreamState.StartStreaming(DataType.Type.DISTANCE_TO_NEXT_TURN)
        ) { event: OnStreamState ->
            val state = event.state
            if (state is StreamState.Streaming) {
                val dist = state.dataPoint.values[DataType.Field.DISTANCE_TO_NEXT_TURN]
                    ?: return@addConsumer
                scope.launch { onDistanceToTurn(dist) }
            }
        }

        navConsumerIds += karooSystem.addConsumer(
            OnStreamState.StartStreaming(DataType.Type.DISTANCE)
        ) { event: OnStreamState ->
            val state = event.state
            if (state is StreamState.Streaming) {
                val dist = state.dataPoint.values[DataType.Field.DISTANCE]
                    ?: return@addConsumer
                scope.launch {
                    currentOdometer = dist
                    if (scrollState == ScrollState.POST_TURN) {
                        val traveled = currentOdometer - odometerAtTurn
                        if (traveled >= config.postTurnDistanceM) onPostTurnComplete()
                    }
                }
            }
        }
    }

    private fun pauseNavigationStreams() {
        synchronized(navConsumerIds) {
            navConsumerIds.forEach { karooSystem.removeConsumer(it) }
            navConsumerIds.clear()
        }
        lastDistanceToTurn = Double.MAX_VALUE
    }

    private fun onDistanceToTurn(dist: Double) {
        // 0 or less: no turn ahead, not a turn at 0 m (it sent the map back every 60 s, Gemini 6.A.2)
        if (!ScrollLogic.validTurnDistance(dist)) return
        if (!config.nearCueEnabled) {
            lastDistanceToTurn = dist
            return
        }
        val threshold = config.nearCueDistanceM.toDouble()
        when (scrollState) {
            ScrollState.SCROLLING -> {
                if (dist < threshold) {
                    Log.d(TAG, "Near cue at ${dist}m → map")
                    stateBeforeCue = ScrollState.SCROLLING
                    scrollState = ScrollState.NEAR_CUE
                    scrollJob?.cancel()
                    startNearCueTimeout()
                    try {
                        karooSystem.dispatch(ShowMapPage(zoom = false))
                    } catch (e: Exception) {
                        Log.e(TAG, "dispatch ShowMapPage failed", e)
                    }
                }
            }
            ScrollState.INACTIVE -> {
                if (dist < threshold) {
                    stateBeforeCue = ScrollState.INACTIVE
                    // only from a page of a profile that has a map page: then the page events follow the map
                    pageBeforeCue = currentPageIndex.takeIf { i -> pages.getOrNull(i)?.mapPage == false && pages.any { it.mapPage } } ?: -1
                    scrollState = ScrollState.NEAR_CUE
                    startNearCueTimeout()
                    try {
                        karooSystem.dispatch(ShowMapPage(zoom = false))
                    } catch (e: Exception) {
                        Log.e(TAG, "dispatch ShowMapPage failed", e)
                    }
                }
            }
            ScrollState.NEAR_CUE -> {
                if (dist > threshold && lastDistanceToTurn < threshold) {
                    Log.d(TAG, "Turn completed → POST_TURN")
                    nearCueJob?.cancel()
                    odometerAtTurn = currentOdometer
                    scrollState = ScrollState.POST_TURN
                }
            }
            ScrollState.POST_TURN -> {
                if (dist < threshold) {
                    Log.d(TAG, "Near cue during POST_TURN at ${dist}m → map priority")
                    scrollState = ScrollState.NEAR_CUE
                    startNearCueTimeout()
                    try {
                        karooSystem.dispatch(ShowMapPage(zoom = false))
                    } catch (e: Exception) {
                        Log.e(TAG, "dispatch ShowMapPage failed", e)
                    }
                }
            }
            ScrollState.PAUSED -> {}
        }
        lastDistanceToTurn = dist
    }

    private fun startNearCueTimeout() {
        nearCueJob?.cancel()
        nearCueJob = scope.launch {
            delay(60_000L)
            if (isActive && scrollState == ScrollState.NEAR_CUE) {
                Log.w(TAG, "NEAR_CUE timeout → forcing POST_TURN")
                odometerAtTurn = currentOdometer
                scrollState = ScrollState.POST_TURN
            }
        }
    }

    private fun onPostTurnComplete() {
        Log.d(TAG, "Post-turn distance reached → back to $stateBeforeCue")
        when (stateBeforeCue) {
            ScrollState.SCROLLING -> {
                enterScrolling(notify = false)
                if (config.autoAlerts) scheduleResumeAlert()
            }
            else -> {
                scrollState = ScrollState.INACTIVE
                backToPageBeforeCue()
            }
        }
        pageBeforeCue = -1
    }

    private fun backToPageBeforeCue() {
        val to = pageBeforeCue
        if (to < 0 || to >= pages.size) return
        val presses = ScrollLogic.pressesTo(currentPageIndex, to, pages.size)
        if (presses == 0) return
        Log.d(TAG, "Turn done → back to page $to ($presses presses)")
        burstTarget = to
        burstAt = System.currentTimeMillis()
        try {
            repeat(presses) { karooSystem.dispatch(PerformHardwareAction.TopRightPress) }
        } catch (e: Exception) {
            Log.e(TAG, "dispatch TopRightPress failed", e)
            burstTarget = -1
        }
    }

    private fun scheduleResumeAlert() {
        resumeAlertJob?.cancel()
        resumeAlertJob = scope.launch {
            delay(RESUME_ALERT_DELAY_MS)
            if (isActive && scrollState == ScrollState.SCROLLING) {
                notifyToggle(true)
            }
        }
    }

    fun toggle() {
        scope.launch {
            val newEnabled = !config.isEnabled
            context.saveScrollEnabled(newEnabled)
        }
    }

    private fun enterScrolling(notify: Boolean = true) {
        scrollState = ScrollState.SCROLLING
        if (notify) {
            resumeAlertJob?.cancel()
            notifyToggle(true)
        }
        scheduleNextScroll()
    }

    private fun enterInactive() {
        scrollState = ScrollState.INACTIVE
        stateBeforeCue = ScrollState.INACTIVE
        pageBeforeCue = -1
        scrollJob?.cancel()
        nearCueJob?.cancel()
        resumeAlertJob?.cancel()
        notifyToggle(false)
    }

    private fun scheduleNextScroll() {
        scrollJob?.cancel()
        scrollJob = scope.launch {
            val dwell = config.dwellForPage(currentPageIndex)
            if (dwell > 0L) delay(dwell.coerceAtLeast(1000L))   // a 0 s page reached by hand is left at once
            if (!isActive || scrollState != ScrollState.SCROLLING) return@launch
            // One press per page to skip, plus one, all back to back: the ride app never
            // gets to draw the skipped pages (verified 16/10 with screen recordings; with
            // a 50 ms gap they showed for 80 ms, with the old wait-for-page-event much longer).
            val (presses, next) = ScrollLogic.burst(currentPageIndex, pages.size, config::dwellForPage) ?: return@launch
            burstTarget = next
            burstAt = System.currentTimeMillis()
            try {
                repeat(presses) { karooSystem.dispatch(PerformHardwareAction.TopRightPress) }
            } catch (e: Exception) {
                Log.e(TAG, "dispatch TopRightPress failed", e)
                burstTarget = -1
                delay(PRESS_RETRY_MS)
                scheduleNextScroll()
                return@launch
            }
            // The page event reschedules, cancelling this job; none means a press was lost (Gemini 6.A.3)
            delay(BURST_WATCHDOG_MS)
            Log.w(TAG, "No page event after the presses → scrolling on")
            burstTarget = -1
            scheduleNextScroll()
        }
    }

    private fun notifyToggle(
        enabled: Boolean,
        titleRes: Int = if (enabled) R.string.alert_scroll_on else R.string.alert_scroll_off
    ) {
        try {
            karooSystem.dispatch(
                InRideAlert(
                    id = "autoloop_toggle_${System.currentTimeMillis()}",
                    icon = R.drawable.ic_autoloop,
                    title = context.getString(titleRes),
                    detail = null,
                    autoDismissMs = 2_000L,
                    backgroundColor = if (enabled) R.color.alert_on_background else R.color.alert_off_background,
                    textColor = R.color.alert_text
                )
            )
            if (config.soundEnabled) {
                val tones: List<PlayBeepPattern.Tone> = if (enabled) {
                    listOf(
                        PlayBeepPattern.Tone(frequency = 1000, durationMs = 80),
                        PlayBeepPattern.Tone(frequency = null, durationMs = 40),
                        PlayBeepPattern.Tone(frequency = 1500, durationMs = 120)
                    )
                } else {
                    listOf(PlayBeepPattern.Tone(frequency = 800, durationMs = 200))
                }
                karooSystem.dispatch(PlayBeepPattern(tones = tones))
            }
        } catch (e: Exception) {
            Log.e(TAG, "dispatch notify failed", e)
        }
    }

    fun stop() {
        scope.cancel()   // the jobs with it
        synchronized(navConsumerIds) {
            navConsumerIds.forEach { karooSystem.removeConsumer(it) }
            navConsumerIds.clear()
        }
        consumerIds.forEach { karooSystem.removeConsumer(it) }
        consumerIds.clear()
    }
}
