package com.afinadorapocaliptico

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : Activity() {
	private val mainHandler = Handler(Looper.getMainLooper())
	private val recording = AtomicBoolean(false)
	private val lastUiUpdate = AtomicLong(0)

	private lateinit var noteView: TextView
	private lateinit var statusView: TextView
	private lateinit var graphView: PitchGraphView
	private var audioRecord: AudioRecord? = null
	private var noiseFloorRms = 0.001
	private var stablePitch: PitchEstimate? = null
	private var stablePitchAt = 0L
	private var candidatePitchCount = 0
	private var candidatePitchAt = 0L
	private var candidateMidiSum = 0.0
	private var candidateFrequencySum = 0.0
	private var candidateRmsSum = 0.0

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		requestWindowFeature(Window.FEATURE_NO_TITLE)
		window.setTitle("")
		actionBar?.hide()
		window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		buildInterface()
		hideNavigationBar()
		requestOrStartListening()
	}

	private fun hideNavigationBar() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			window.insetsController?.let { controller ->
				controller.systemBarsBehavior =
					WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
				controller.hide(WindowInsets.Type.navigationBars())
			}
		} else {
			@Suppress("DEPRECATION")
			window.decorView.systemUiVisibility = (
				View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
					View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
					View.SYSTEM_UI_FLAG_LAYOUT_STABLE
			)
		}
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		if (hasFocus) hideNavigationBar()
	}

	private fun buildInterface() {
		val root = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			setBackgroundColor(Color.rgb(5, 7, 8))
		}
		val sidePadding = dp(18)
		root.setPadding(sidePadding, dp(12), sidePadding, dp(16))
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
			root.setOnApplyWindowInsetsListener { view, insets ->
				val systemBars: Insets = insets.getInsets(WindowInsets.Type.systemBars())
				view.setPadding(
					sidePadding,
					dp(12) + systemBars.top,
					sidePadding,
					dp(16) + systemBars.bottom
				)
				insets
			}
		}

		noteView = TextView(this).apply {
			text = getString(R.string.note_none)
			setTextColor(Color.rgb(101, 240, 179))
			textSize = 30f
			typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
			gravity = Gravity.CENTER_HORIZONTAL
		}
		root.addView(noteView, matchWrap().apply { topMargin = dp(8) })

		statusView = TextView(this).apply {
			text = getString(R.string.status_waiting)
			setTextColor(Color.rgb(158, 177, 170))
			textSize = 12f
			gravity = Gravity.CENTER_HORIZONTAL
		}
		root.addView(statusView, matchWrap().apply { bottomMargin = dp(8) })

		graphView = PitchGraphView(this)
		root.addView(graphView, LinearLayout.LayoutParams(
			LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
		))

		setContentView(root)
	}

	private fun requestOrStartListening() {
		if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
			requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
			return
		}
		startListening()
	}

	private fun startListening() {
		if (recording.get()) return

		val minBuffer = AudioRecord.getMinBufferSize(
			SAMPLE_RATE,
			AudioFormat.CHANNEL_IN_MONO,
			AudioFormat.ENCODING_PCM_16BIT
		)
		if (minBuffer <= 0) {
			statusView.text = getString(R.string.status_audio_unsupported)
			return
		}

		val recorder = try {
			val audioSource = if (
				Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
				getSystemService(AudioManager::class.java)
					.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
			) {
				MediaRecorder.AudioSource.UNPROCESSED
			} else {
				MediaRecorder.AudioSource.MIC
			}
			AudioRecord(
				audioSource,
				SAMPLE_RATE,
				AudioFormat.CHANNEL_IN_MONO,
				AudioFormat.ENCODING_PCM_16BIT,
				maxOf(minBuffer, SAMPLE_RATE)
			)
		} catch (ex: IllegalArgumentException) {
			statusView.text = getString(
				R.string.status_mic_prepare_failed, ex.message ?: getString(R.string.error_unknown)
			)
			return
		} catch (ex: SecurityException) {
			statusView.text = getString(
				R.string.status_mic_prepare_failed, ex.message ?: getString(R.string.error_unknown)
			)
			return
		}

		if (recorder.state != AudioRecord.STATE_INITIALIZED) {
			recorder.release()
			statusView.text = getString(R.string.status_mic_initialize_failed)
			return
		}

		audioRecord = recorder
		recording.set(true)
		noiseFloorRms = 0.001
		stablePitch = null
		stablePitchAt = 0L
		resetCandidatePitch()
		noteView.text = getString(R.string.note_none)
		statusView.text = getString(R.string.status_waiting)
		lastUiUpdate.set(0)
		Thread({ captureAudio(recorder) }, "AfinadorAudio").start()
	}

	private fun captureAudio(recorder: AudioRecord) {
		val frame = ShortArray(FRAME_SIZE)
		val input = ShortArray(HOP_SIZE)
		var filled = 0
		try {
			recorder.startRecording()
			while (recording.get()) {
				val count = recorder.read(input, 0, input.size)
				if (count < 0) {
					throw IllegalStateException("Error al leer el micrófono ($count).")
				}
				if (count == 0) continue

				if (filled + count > FRAME_SIZE) {
					val shift = min(count, FRAME_SIZE)
					System.arraycopy(frame, shift, frame, 0, FRAME_SIZE - shift)
					filled = FRAME_SIZE - shift
				}
				System.arraycopy(input, 0, frame, filled, count)
				filled += count
				if (filled == FRAME_SIZE) {
					val estimate = estimatePitch(frame)
					val stableEstimate = stabilizePitch(estimate, SystemClock.elapsedRealtime())
					if (stableEstimate != null) {
						onPitch(stableEstimate)
					} else {
						if (estimate == null) postNoPitch()
					}
				}
			}
		} catch (ex: IllegalStateException) {
			if (recording.get()) {
				mainHandler.post {
					stopListening(getString(
						R.string.status_capture_failed, ex.message ?: getString(R.string.error_unknown)
					))
				}
			}
		} catch (ex: SecurityException) {
			if (recording.get()) {
				mainHandler.post {
					stopListening(getString(
						R.string.status_capture_failed, ex.message ?: getString(R.string.error_unknown)
					))
				}
			}
		} finally {
			recorder.release()
			if (audioRecord === recorder) audioRecord = null
		}
	}

	private fun estimatePitch(samples: ShortArray): PitchEstimate? {
		val mean = samples.sumOf { it.toDouble() } / samples.size
		val centered = DoubleArray(samples.size)
		var energy = 0.0
		for (i in samples.indices) {
			val value = (samples[i] - mean) / 32768.0
			centered[i] = value
			energy += value * value
		}
		val rms = sqrt(energy / samples.size)
		if (rms < max(MIN_RMS, noiseFloorRms * NOISE_FLOOR_MULTIPLIER)) {
			updateNoiseFloor(rms)
			return null
		}

		val minLag = SAMPLE_RATE / 1200
		val maxLag = SAMPLE_RATE / 60
		val correlation = DoubleArray(maxLag + 1)
		var bestLag = -1
		var bestCorrelation = 0.0
		for (lag in minLag..maxLag) {
			var cross = 0.0
			var leftEnergy = 0.0
			var rightEnergy = 0.0
			for (i in 0 until centered.size - lag) {
				val left = centered[i]
				val right = centered[i + lag]
				cross += left * right
				leftEnergy += left * left
				rightEnergy += right * right
			}
			val normalized = cross / sqrt(leftEnergy * rightEnergy + 1.0e-12)
			correlation[lag] = normalized
			if (normalized > bestCorrelation) {
				bestCorrelation = normalized
				bestLag = lag
			}
		}
		if (bestLag < 0 || bestCorrelation < MIN_CORRELATION) {
			updateNoiseFloor(rms)
			return null
		}

		var refinedLag = bestLag.toDouble()
		if (bestLag > minLag && bestLag < maxLag) {
			val before = correlation[bestLag - 1]
			val center = correlation[bestLag]
			val after = correlation[bestLag + 1]
			val denominator = before - 2 * center + after
			if (abs(denominator) > 1.0e-9) {
				refinedLag += 0.5 * (before - after) / denominator
			}
		}

		val frequency = SAMPLE_RATE / refinedLag
		val midi = 69 + 12 * (ln(frequency / 440.0) / ln(2.0))
		return PitchEstimate(midi, frequency, rms)
	}

	private fun updateNoiseFloor(rms: Double) {
		val target = rms.coerceIn(MIN_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
		val smoothing = if (target > noiseFloorRms) NOISE_FLOOR_RISE_RATE else NOISE_FLOOR_FALL_RATE
		noiseFloorRms += (target - noiseFloorRms) * smoothing
	}

	private fun stabilizePitch(estimate: PitchEstimate?, now: Long): PitchEstimate? {
		if (estimate == null) {
			if (now - candidatePitchAt > CANDIDATE_TIMEOUT_MILLIS) resetCandidatePitch()
			return heldPitch(now)
		}

		val previous = stablePitch
		if (previous == null || now - stablePitchAt > PITCH_HOLD_MILLIS) {
			stablePitch = null
			return collectCandidatePitch(estimate, now)
		}

		if (abs(estimate.midi - previous.midi) > MAX_CONTINUOUS_PITCH_JUMP) {
			return collectCandidatePitch(estimate, now) ?: heldPitch(now)
		}

		resetCandidatePitch()
		val smoothed = PitchEstimate(
			midi = previous.midi * PITCH_SMOOTHING + estimate.midi * (1.0 - PITCH_SMOOTHING),
			frequency = previous.frequency * PITCH_SMOOTHING + estimate.frequency * (1.0 - PITCH_SMOOTHING),
			rms = estimate.rms
		)
		stablePitch = smoothed
		stablePitchAt = now
		return smoothed
	}

	private fun heldPitch(now: Long): PitchEstimate? {
		val previous = stablePitch ?: return null
		if (now - stablePitchAt > PITCH_HOLD_MILLIS) {
			stablePitch = null
			return null
		}
		val remaining = ((PITCH_HOLD_MILLIS - (now - stablePitchAt)).toDouble() /
			PITCH_HOLD_MILLIS).coerceIn(0.0, 1.0)
		return previous.copy(rms = previous.rms * remaining)
	}

	private fun collectCandidatePitch(estimate: PitchEstimate, now: Long): PitchEstimate? {
		val candidateMidi = if (candidatePitchCount == 0) 0.0 else candidateMidiSum / candidatePitchCount
		if (candidatePitchCount == 0 ||
			now - candidatePitchAt > CANDIDATE_TIMEOUT_MILLIS ||
			abs(estimate.midi - candidateMidi) > CANDIDATE_TOLERANCE_SEMITONES
		) {
			resetCandidatePitch()
		}

		candidatePitchCount++
		candidatePitchAt = now
		candidateMidiSum += estimate.midi
		candidateFrequencySum += estimate.frequency
		candidateRmsSum += estimate.rms
		if (candidatePitchCount < REQUIRED_CANDIDATE_FRAMES) return null

		val count = candidatePitchCount.toDouble()
		val accepted = PitchEstimate(
			midi = candidateMidiSum / count,
			frequency = candidateFrequencySum / count,
			rms = candidateRmsSum / count
		)
		resetCandidatePitch()
		stablePitch = accepted
		stablePitchAt = now
		return accepted
	}

	private fun resetCandidatePitch() {
		candidatePitchCount = 0
		candidatePitchAt = 0L
		candidateMidiSum = 0.0
		candidateFrequencySum = 0.0
		candidateRmsSum = 0.0
	}

	private fun onPitch(estimate: PitchEstimate) {
		val now = SystemClock.elapsedRealtime()
		val strength = min(1f, (estimate.rms * 28).toFloat())
		graphView.addPitch(estimate.midi, strength, now)
		val previousUiUpdate = lastUiUpdate.get()
		if (now - previousUiUpdate >= UI_UPDATE_INTERVAL_MILLIS &&
			lastUiUpdate.compareAndSet(previousUiUpdate, now)
		) {
			val nearest = estimate.midi.roundToInt()
			val note = NOTE_NAMES[Math.floorMod(nearest, 12)]
			val octave = Math.floorDiv(nearest, 12) - 1
			val cents = (estimate.midi - nearest) * 100
			val tuningColor = when {
				abs(cents) <= IN_TUNE_CENTS -> COLOR_TUNED
				cents < 0 -> COLOR_FLAT
				else -> COLOR_SHARP
			}
			val statusText = when {
				abs(cents) <= IN_TUNE_CENTS -> getString(
					R.string.status_pitch_in_tune, estimate.frequency, cents
				)
				cents < 0 -> getString(
					R.string.status_pitch_low, estimate.frequency, abs(cents)
				)
				else -> getString(
					R.string.status_pitch_high, estimate.frequency, cents
				)
			}
			mainHandler.post {
				if (recording.get()) {
					noteView.text = getString(R.string.note_current, note, octave)
					noteView.setTextColor(tuningColor)
					statusView.text = statusText
					statusView.setTextColor(tuningColor)
				}
			}
		}
	}

	private fun postNoPitch() {
		val now = SystemClock.elapsedRealtime()
		if (now - lastUiUpdate.get() >= 500) {
			lastUiUpdate.set(now)
			mainHandler.post {
				if (recording.get()) {
					noteView.text = getString(R.string.note_none)
					noteView.setTextColor(COLOR_TUNED)
					statusView.text = getString(R.string.status_waiting)
					statusView.setTextColor(COLOR_STATUS)
				}
			}
		}
	}

	private fun stopListening(message: String) {
		if (!recording.getAndSet(false)) {
			statusView.text = message
			return
		}
		statusView.text = message
		noteView.text = getString(R.string.note_none)
		val recorder = audioRecord
		if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
			try {
				recorder.stop()
			} catch (ex: IllegalStateException) {
				statusView.text = getString(
					R.string.status_capture_error, ex.message ?: getString(R.string.error_unknown)
				)
			}
		}
	}

	override fun onRequestPermissionsResult(
		requestCode: Int,
		permissions: Array<out String>,
		grantResults: IntArray
	) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == REQUEST_MICROPHONE) {
			if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
				startListening()
			} else {
				statusView.text = getString(R.string.status_permission)
			}
		}
	}

	override fun onDestroy() {
		if (recording.get()) stopListening(getString(R.string.status_app_close))
		super.onDestroy()
	}

	private fun matchWrap() = LinearLayout.LayoutParams(
		LinearLayout.LayoutParams.MATCH_PARENT,
		LinearLayout.LayoutParams.WRAP_CONTENT
	)

	private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

	private data class PitchEstimate(val midi: Double, val frequency: Double, val rms: Double)

	private companion object {
		const val REQUEST_MICROPHONE = 1
		const val SAMPLE_RATE = 22050
		const val FRAME_SIZE = 2048
		const val HOP_SIZE = 512
		const val MIN_RMS = 0.0007
		const val MIN_NOISE_FLOOR_RMS = 0.0005
		const val MAX_NOISE_FLOOR_RMS = 0.004
		const val NOISE_FLOOR_MULTIPLIER = 2.0
		const val NOISE_FLOOR_RISE_RATE = 0.02
		const val NOISE_FLOOR_FALL_RATE = 0.005
		const val MIN_CORRELATION = 0.48
		const val PITCH_HOLD_MILLIS = 2000L
		const val UI_UPDATE_INTERVAL_MILLIS = 100L
		const val IN_TUNE_CENTS = 5.0
		const val CANDIDATE_TIMEOUT_MILLIS = 150L
		const val CANDIDATE_TOLERANCE_SEMITONES = 0.75
		const val MAX_CONTINUOUS_PITCH_JUMP = 2.5
		const val REQUIRED_CANDIDATE_FRAMES = 4
		const val PITCH_SMOOTHING = 0.65
		const val COLOR_TUNED = 0xFF65F0B3.toInt()
		const val COLOR_FLAT = 0xFF65BFFF.toInt()
		const val COLOR_SHARP = 0xFFFF806B.toInt()
		const val COLOR_STATUS = 0xFF9EB1AA.toInt()
		val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
	}
}
