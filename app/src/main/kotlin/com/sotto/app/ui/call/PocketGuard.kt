package com.sotto.app.ui.call

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest

/** How long the front must read uncovered: some sensors first give an old or default "far". */
internal const val UNCOVERED_MS = 300L

/** No reading at all for this long: the sensor doesn't work, and blocks nothing. */
internal const val NO_READING_MS = 1_000L

/** Whether something covers the phone's front: its proximity sensor reads less than its far value. */
internal fun isCovered(distance: Float, farthest: Float): Boolean = distance < minOf(farthest, 5f)

/** Tells once the phone is out of the pocket; [covered] is null until the sensor's first reading. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun untilUncovered(covered: Flow<Boolean?>): Flow<Unit> =
    covered.transformLatest { now ->
        if (now == true) return@transformLatest
        delay(if (now == null) NO_READING_MS else UNCOVERED_MS)
        emit(Unit)
    }

/** [blocks]: the buttons take no touch. [covered]: the sensor says why, so the screen can. */
internal class PocketState(blocks: Boolean) {
    var blocks by mutableStateOf(blocks)
    var covered by mutableStateOf(false)

    fun release() {
        blocks = false
    }
}

/**
 * A call that filled the screen by itself ([active]) may have done so in a pocket, where the cloth
 * moving over its buttons must not answer or decline it: they wait until the phone's front reads
 * uncovered. From then on someone has it in hand, and a hand over the sensor changes nothing.
 * That holds for the whole call [callId], also once the phone is turned on its side. Without a sensor nothing
 * waits, and holding the hint gets past one that always reads covered ([PocketState.release]).
 */
@Composable
internal fun rememberPocketState(active: Boolean, callId: String?): PocketState {
    val context = LocalContext.current
    val sensors = remember(context) { context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }
    val sensor = remember(sensors) { sensors?.getDefaultSensor(Sensor.TYPE_PROXIMITY) }
    // Blocking from the first frame, before the sensor has said anything.
    var out by rememberSaveable(callId) { mutableStateOf(false) }
    val state = remember(active, callId) { PocketState(blocks = active && sensor != null && !out) }
    LaunchedEffect(state) {
        if (!state.blocks) return@LaunchedEffect
        val covered = MutableStateFlow<Boolean?>(null)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val now = isCovered(event.values[0], event.sensor.maximumRange)
                covered.value = now
                state.covered = now
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        try {
            sensors?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            merge(untilUncovered(covered), snapshotFlow { state.blocks }.filter { !it }.map { }).first()
            out = true
        } finally {
            sensors?.unregisterListener(listener)
            state.blocks = false
        }
    }
    return state
}
