package com.anr.trace.demo

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.anr.trace.AnrEvent
import com.anr.trace.AnrMonitor
import com.anr.trace.ConfirmSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private enum class BlockScenario(val label: Int, val seconds: Int, val count: Int = 1) {
    SingleShort(R.string.block_2s, seconds = 2),
    SingleLong(R.string.block_10s, seconds = 10),
    Consecutive(R.string.block_series, seconds = 2, count = 3),
    LockContention(R.string.block_lock_contention, seconds = 6),
    BinderCycle(R.string.block_binder_cycle, seconds = BINDER_WAIT_SECONDS),
}

class MainActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var binderScenario: BinderWaitScenario? = null
    private var running by mutableStateOf(false)
    private var status by mutableStateOf<String?>(null)
    private var latestEvent by mutableStateOf<String?>(null)

    private val eventListener: (AnrEvent) -> Unit = { event ->
        val kind = if (event.confirmSource == ConfirmSource.QUEUE_DELAY) {
            "${event.state} · ${event.confirmSource}"
        } else event.state.name
        val summary = getString(R.string.event_summary, kind, event.eventId)
        mainHandler.post { latestEvent = summary }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AnrMonitor.addListener(eventListener)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                BlockSimulationScreen(running, status, latestEvent, ::startScenario, ::startFlood)
            }
        }
    }

    private fun startScenario(scenario: BlockScenario) {
        val description = when (scenario) {
            BlockScenario.LockContention -> getString(R.string.lock_wait_running, scenario.seconds)
            BlockScenario.BinderCycle -> getString(R.string.binder_wait_running, scenario.seconds)
            else -> getString(R.string.status_running, scenario.count, scenario.seconds)
        }
        startAfterFrame(description) {
            repeat(scenario.count) { index ->
                mainHandler.post { runBlockingMessage(scenario, isLast = index == scenario.count - 1) }
            }
        }
    }

    private fun startFlood(flood: MessageFlood) {
        startAfterFrame(getString(R.string.flood_progress, 0, MessageFlood.COUNT)) {
            val start = SystemClock.uptimeMillis()
            flood.start(mainHandler, lifecycleScope) { completed ->
                if (completed == MessageFlood.COUNT) {
                    finishScenario(getString(R.string.flood_done, completed, SystemClock.uptimeMillis() - start))
                } else {
                    status = getString(R.string.flood_progress, completed, MessageFlood.COUNT)
                }
            }
        }
    }

    private fun startAfterFrame(description: String, start: () -> Unit) {
        if (running) return
        running = true
        status = description
        window.decorView.postOnAnimation { if (!isDestroyed) start() }
    }

    private fun runBlockingMessage(scenario: BlockScenario, isLast: Boolean) {
        when (scenario) {
            BlockScenario.LockContention -> {
                val result = waitForWorkerLock(scenario.seconds)
                finishScenario(getString(result))
            }
            BlockScenario.BinderCycle -> {
                val demo = BinderWaitScenario(this) { result ->
                    binderScenario = null
                    finishScenario(getString(result))
                }
                binderScenario = demo
                demo.start()
            }
            else -> {
                SystemClock.sleep(scenario.seconds * 1_000L)
                if (isLast) finishScenario(getString(R.string.status_done, scenario.count, scenario.seconds))
            }
        }
    }

    private fun waitForWorkerLock(seconds: Int): Int {
        val lock = Any()
        val lockHeld = CountDownLatch(1)
        thread(name = "demo-lock-owner-B") {
            synchronized(lock) {
                Log.i(DEMO_LOG_TAG, "线程 B 已持锁")
                lockHeld.countDown()
                SystemClock.sleep(seconds * 1_000L)
            }
        }
        if (!lockHeld.await(2, TimeUnit.SECONDS)) return R.string.lock_owner_unavailable
        synchronized(lock) {
            Log.i(DEMO_LOG_TAG, "主线程 A 已取得 B 释放的锁")
        }
        return R.string.lock_wait_done
    }

    private fun finishScenario(message: String) {
        status = message
        running = false
    }

    override fun onDestroy() {
        binderScenario?.close()
        AnrMonitor.removeListener(eventListener)
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}

@Composable
private fun BlockSimulationScreen(
    running: Boolean,
    status: String?,
    latestEvent: String?,
    onRun: (BlockScenario) -> Unit,
    onFlood: (MessageFlood) -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.simulation_title), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.simulation_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                BlockScenario.entries.forEach { scenario ->
                    ScenarioButton(stringResource(scenario.label, scenario.seconds), enabled = !running) {
                        onRun(scenario)
                    }
                }
                MessageFlood.entries.forEach { flood ->
                    val label = stringResource(flood.label, MessageFlood.COUNT, MessageFlood.WORK_MS)
                    ScenarioButton(label, enabled = !running) {
                        onFlood(flood)
                    }
                }
                Text(status ?: stringResource(R.string.status_idle), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.event_heading), style = MaterialTheme.typography.titleMedium)
                        SelectionContainer {
                            Text(latestEvent ?: stringResource(R.string.event_empty))
                        }
                    }
                }
            }
            UiResponseButton()
        }
    }
}

@Composable
private fun ScenarioButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(label)
    }
}

@Composable
private fun UiResponseButton() {
    val context = LocalContext.current
    var handledClicks by rememberSaveable { mutableIntStateOf(0) }
    var inputDelayMs by rememberSaveable { mutableLongStateOf(-1L) }
    Button(
        onClick = {
            handledClicks++
            val message = context.getString(R.string.ui_response_toast, handledClicks)
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .motionEventSpy { event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    inputDelayMs = SystemClock.uptimeMillis() - event.eventTime
                }
            },
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.test_ui_response, handledClicks))
            if (inputDelayMs >= 0) {
                Text(stringResource(R.string.touch_dispatch_delay, inputDelayMs))
            }
        }
    }
}
