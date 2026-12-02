package com.jpcottin.shakedetectortest.ui.main

import android.content.Context
import android.hardware.SensorManager
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest

/** How long a detected shake stays on screen after the last shaking sensor reading. */
const val SHAKE_HOLD_MS = 1000L

/** How long the sensor stays subscribed after the screen stops collecting, to ride out a rotation. */
const val SENSOR_STOP_TIMEOUT_MS = 5_000L

/** Everything [ShakeDetectorContent] needs to render. */
data class ShakeUiState(
  val shakeLevel: ShakeLevel = ShakeLevel.NONE,
  val acceleration: Float = 0f,
  val isSensorAvailable: Boolean = true,
  /**
   * The device has an accelerometer, but listening to it failed: the screen says so rather
   * than claim the sensor is missing. Only meaningful while [isSensorAvailable] is false.
   */
  val sensorReadFailed: Boolean = false,
  /**
   * How many shakes have been detected since the sensor was first read: one per shake, however
   * many peaks it has. The screen vibrates when this grows, never on a redraw.
   */
  val shakeCount: Int = 0,
  /** Timestamp of the last non-[ShakeLevel.NONE] reading, null until the first shake; internal bookkeeping. */
  internal val lastShakeAt: Long? = null,
)

/**
 * Folds one accelerometer reading into the current state.
 *
 * A shake stays on screen for [SHAKE_HOLD_MS] after the last shaking reading, so
 * the label doesn't flicker between the peaks of a single shake: a weaker peak
 * inside that window keeps the stronger label (and extends the window), a
 * stronger one upgrades it, and only the first peak after the window counts as
 * a new shake: whether an idle reading came in between or not, as none does
 * when the sensor was released mid-shake and is read again while shaking. Pure
 * and clock-injected, so it is unit tested on the JVM without a device.
 */
internal fun ShakeUiState.reduce(acceleration: Float, now: Long): ShakeUiState {
  val level = classifyShake(acceleration)
  val inHold = lastShakeAt != null && now - lastShakeAt < SHAKE_HOLD_MS
  val next = when {
    // Below threshold but still inside the hold window: keep the label.
    level == ShakeLevel.NONE && inHold -> copy(acceleration = acceleration)
    // Hold expired (or never shaken): back to idle.
    level == ShakeLevel.NONE -> copy(shakeLevel = ShakeLevel.NONE, acceleration = acceleration)
    // A weaker peak of the shake being shown: keep its label, restart the hold window.
    inHold && level < shakeLevel -> copy(acceleration = acceleration, lastShakeAt = now)
    // A shake: show it (upgrading a weaker label) and restart the hold window. Past
    // the window it is a new shake, even if the label never had time to let go.
    else ->
      copy(
        shakeLevel = level,
        acceleration = acceleration,
        lastShakeAt = now,
        shakeCount = if (inHold) shakeCount else shakeCount + 1,
      )
  }
  // A reading is proof the sensor delivers, whatever an earlier registration attempt
  // said: the flow restarts after a failed registration and may succeed the next time.
  return if (next.isSensorAvailable && !next.sensorReadFailed) next
  else next.copy(isSensorAvailable = true, sensorReadFailed = false)
}

/**
 * Turns the raw accelerometer stream into [ShakeUiState].
 *
 * The sensor is only subscribed while the UI is collecting, and released
 * [SENSOR_STOP_TIMEOUT_MS] after it stops (as [SharingStarted.WhileSubscribed] would), so
 * backgrounding the app releases it. A sensor that could not be read is released as soon as the
 * screen goes away instead, so coming back, however quickly, tries it again.
 */
class ShakeDetectorViewModel(
  accelerometer: Accelerometer,
  private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) : ViewModel() {

  // Kept outside the flow so the state (and the shake count) survives the sensor being released
  // and re-subscribed: a fold inside the flow would restart from the idle seed on every return.
  private var latest = ShakeUiState(isSensorAvailable = accelerometer.isAvailable)

  /** The last subscription failed: its flow has ended and only a restart can read the sensor. */
  private val readFailed = MutableStateFlow(false)

  /**
   * [SharingStarted.WhileSubscribed] with [SENSOR_STOP_TIMEOUT_MS], except that a failed read
   * stops at once when the last collector leaves: an ended flow is only restarted after a stop,
   * so waiting out the timeout would leave a quick return stuck on the failure.
   */
  @OptIn(ExperimentalCoroutinesApi::class)
  private val whileOnScreen = SharingStarted { subscriptionCount ->
    subscriptionCount
      .combine(readFailed) { collectors, failed -> collectors to failed }
      .transformLatest { (collectors, failed) ->
        if (collectors > 0) {
          emit(SharingCommand.START)
        } else {
          if (!failed) delay(SENSOR_STOP_TIMEOUT_MS)
          emit(SharingCommand.STOP)
        }
      }
      .dropWhile { it == SharingCommand.STOP }
      .distinctUntilChanged()
  }

  val uiState: StateFlow<ShakeUiState> =
    accelerometer.magnitude
      .onStart { readFailed.value = false }
      .map { reading -> latest.reduce(acceleration = reading, now = elapsedRealtimeMs()).also { latest = it } }
      // A sensor that could not be subscribed shows as unreadable rather than as a frozen
      // reading, and not as missing either: the device does have one.
      .catch {
        emit(latest.copy(isSensorAvailable = false, sensorReadFailed = true).also { latest = it })
        readFailed.value = true
      }
      .stateIn(
        scope = viewModelScope,
        started = whileOnScreen,
        initialValue = latest,
      )

  companion object {
    fun factory(context: Context) = viewModelFactory {
      initializer {
        val sensorManager =
          context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        ShakeDetectorViewModel(AccelerometerDataSource(sensorManager))
      }
    }
  }
}
