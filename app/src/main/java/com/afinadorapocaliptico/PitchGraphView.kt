package com.afinadorapocaliptico

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal class PitchGraphView(context: Context) : View(context) {
	private val history = ArrayDeque<TracePoint>()
	private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val historyLock = Any()

	fun addPitch(midi: Double, strength: Float, timestamp: Long) {
		synchronized(historyLock) {
			history.addLast(TracePoint(midi, strength, timestamp))
			trimHistory(timestamp)
		}
		postInvalidateOnAnimation()
	}

	private fun trimHistory(now: Long) {
		while (true) {
			val oldest = history.peekFirst() ?: break
			if (now - oldest.timestamp <= HISTORY_MILLIS) break
			history.removeFirst()
		}
		while (history.size > 500) history.removeFirst()
	}

	override fun onDraw(canvas: Canvas) {
		super.onDraw(canvas)
		canvas.drawColor(0xFF050708.toInt())

		val density = resources.displayMetrics.density
		val left = 57 * density
		val right = width - 5 * density
		val top = 14 * density
		val bottom = height - 14 * density
		val spacing = (bottom - top) / 11f

		paint.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
		paint.textSize = 25 * density
		paint.textAlign = Paint.Align.LEFT
		paint.strokeWidth = 1 * density

		for (note in 11 downTo 0) {
			val y = bottom - note * spacing
			paint.color = NOTE_COLORS[note]
			paint.alpha = 220
			canvas.drawText(NOTE_NAMES[note], 4 * density, y + 6 * density, paint)

			paint.color = 0xFFB7C8C4.toInt()
			paint.alpha = 95
			paint.strokeWidth = 2 * density
			canvas.drawLine(left, y, right, y, paint)
		}

		val now = android.os.SystemClock.elapsedRealtime()
		val points = snapshotHistory(now)
		val plotWidth = right - left
		paint.strokeCap = Paint.Cap.ROUND
		for (i in 1 until points.size) {
			val previous = points[i - 1]
			val current = points[i]
			if (current.timestamp - previous.timestamp > MAX_TRACE_GAP_MILLIS) continue
			if (abs(current.midi - previous.midi) > MAX_TRACE_PITCH_JUMP) continue

			val previousX = right - max(0L, now - previous.timestamp) * plotWidth / HISTORY_MILLIS
			val currentX = right - max(0L, now - current.timestamp) * plotWidth / HISTORY_MILLIS
			if (currentX < left) continue
			val previousY = pitchY(previous.midi, bottom, spacing)
			val currentY = pitchY(current.midi, bottom, spacing)
			val ageAlpha = (1.0 - (now - current.timestamp) / HISTORY_MILLIS.toDouble())
				.coerceIn(0.0, 1.0).toFloat()
			val strength = minOf(previous.strength, current.strength)
			val color = NOTE_COLORS[noteIndex(current.midi)]

			paint.color = color
			paint.alpha = (48 * ageAlpha * strength).toInt()
			paint.strokeWidth = 12 * density
			canvas.drawLine(previousX, previousY, currentX, currentY, paint)

			paint.alpha = (150 * ageAlpha * strength).toInt()
			paint.strokeWidth = 5 * density
			canvas.drawLine(previousX, previousY, currentX, currentY, paint)

			paint.alpha = (240 * ageAlpha * strength).toInt()
			paint.strokeWidth = 1.8f * density
			canvas.drawLine(previousX, previousY, currentX, currentY, paint)
		}

		for (i in 1 until points.size) {
			val previous = points[i - 1]
			val current = points[i]
			val age = now - current.timestamp
			if (age > ACTIVE_CORE_MILLIS) continue
			if (current.timestamp - previous.timestamp > MAX_TRACE_GAP_MILLIS) continue
			if (abs(current.midi - previous.midi) > MAX_TRACE_PITCH_JUMP) continue

			val previousX = right - max(0L, now - previous.timestamp) * plotWidth / HISTORY_MILLIS
			val currentX = right - max(0L, age) * plotWidth / HISTORY_MILLIS
			if (currentX < left) continue
			val previousY = pitchY(previous.midi, bottom, spacing)
			val currentY = pitchY(current.midi, bottom, spacing)
			val ageAlpha = (1.0 - age / ACTIVE_CORE_MILLIS.toDouble()).toFloat()
			val strength = minOf(previous.strength, current.strength).coerceAtLeast(0.35f)

			paint.color = 0xFFF1FFF8.toInt()
			paint.alpha = (245 * ageAlpha * strength).toInt()
			paint.strokeWidth = 2.5f * density
			canvas.drawLine(previousX, previousY, currentX, currentY, paint)
		}

		if (points.isNotEmpty()) {
			val latest = points.last()
			if (now - latest.timestamp < 150) {
				val y = pitchY(latest.midi, bottom, spacing)
				paint.color = NOTE_COLORS[noteIndex(latest.midi)]
				paint.alpha = 75
				paint.style = Paint.Style.FILL
				canvas.drawCircle(right - 2 * density, y, 10 * density, paint)
				paint.alpha = 245
				canvas.drawCircle(right - 2 * density, y, 2.2f * density, paint)
			}
			postInvalidateOnAnimation()
		}

		paint.style = Paint.Style.STROKE
		paint.strokeWidth = 1 * density
		paint.color = 0xFF65F0B3.toInt()
		paint.alpha = 22
		canvas.drawRect(left, top, right, bottom, paint)
		paint.style = Paint.Style.FILL
	}

	private fun snapshotHistory(now: Long): List<TracePoint> = synchronized(historyLock) {
		while (true) {
			val oldest = history.peekFirst() ?: break
			if (now - oldest.timestamp <= HISTORY_MILLIS) break
			history.removeFirst()
		}
		history.toList()
	}

	private fun noteIndex(midi: Double): Int = Math.floorMod(midi.roundToInt(), 12)

	private fun pitchY(midi: Double, bottom: Float, spacing: Float): Float {
		val nearestMidi = midi.roundToInt()
		val pitchClass = Math.floorMod(nearestMidi, 12).toDouble()
		val deviation = ((midi - nearestMidi) * PITCH_VISUAL_ZOOM).coerceIn(-0.45, 0.45)
		return (bottom - (pitchClass + deviation) * spacing).toFloat()
	}

	private data class TracePoint(val midi: Double, val strength: Float, val timestamp: Long)

	private companion object {
		const val HISTORY_MILLIS = 12000L
		const val ACTIVE_CORE_MILLIS = 350L
		const val PITCH_VISUAL_ZOOM = 4.0
		const val MAX_TRACE_GAP_MILLIS = 300L
		const val MAX_TRACE_PITCH_JUMP = 3.5
		val NOTE_COLORS = intArrayOf(
			0xFF9BE85A.toInt(), 0xFF70E89A.toInt(), 0xFF52E7B2.toInt(), 0xFF52D8D5.toInt(),
			0xFF68CFFF.toInt(), 0xFF658DFF.toInt(), 0xFF9B70FF.toInt(), 0xFFE05DFF.toInt(),
			0xFFFF5FAD.toInt(), 0xFFFF6666.toInt(), 0xFFFFA35D.toInt(), 0xFFFFDF70.toInt()
		)
		val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
	}
}
