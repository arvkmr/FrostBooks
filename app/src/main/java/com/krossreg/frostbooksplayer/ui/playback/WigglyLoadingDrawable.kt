package com.krossreg.frostbooksplayer.ui.playback

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * A play glyph that melts into a rotating, travelling-wave loop.
 *
 * Both shapes use the same number of sampled points, allowing the triangle perimeter to
 * interpolate into the snake without swapping unrelated artwork midway through the motion.
 */
internal class WigglyLoadingDrawable(
    private val backgroundColor: Int,
    private val foregroundColor: Int,
    density: Float,
    intrinsicSizeDp: Int,
) : Drawable(), Animatable {

    private val intrinsicSize = (intrinsicSizeDp * density).toInt()
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = backgroundColor
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = foregroundColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = foregroundColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shapePath = Path()
    private val segmentPath = Path()
    private val points = FloatArray(POINT_COUNT * 2)
    private var running = false
    private var showCompletedLoop = false
    private var startedAtMillis = 0L
    private var drawableAlpha = 255

    // ValueAnimator supplies vsync-paced invalidations; elapsed time drives the morph so a
    // dropped frame never slows the perceived transition or leaves it halfway transformed.
    private val frameAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = LOOP_DURATION_MILLIS
        repeatCount = ValueAnimator.INFINITE
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { invalidateSelf() }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val size = min(bounds.width(), bounds.height()).toFloat()
        val centerX = bounds.exactCenterX()
        val centerY = bounds.exactCenterY()
        val elapsed = when {
            running -> SystemClock.uptimeMillis() - startedAtMillis
            showCompletedLoop -> MORPH_DURATION_MILLIS
            else -> 0L
        }
        val rawMorph = (elapsed.toFloat() / MORPH_DURATION_MILLIS).coerceIn(0f, 1f)
        val morph = smoothStep(rawMorph)
        val loopElapsed = (elapsed - MORPH_DURATION_MILLIS).coerceAtLeast(0L)
        val rotation = 360f * (loopElapsed % LOOP_DURATION_MILLIS) / LOOP_DURATION_MILLIS
        val wavePhase = 2f * PI.toFloat() *
            (loopElapsed % WAVE_DURATION_MILLIS) / WAVE_DURATION_MILLIS

        backgroundPaint.alpha = drawableAlpha
        canvas.drawCircle(centerX, centerY, size * 0.5f, backgroundPaint)

        buildMorphedPoints(centerX, centerY, size, morph, wavePhase)
        val rotationAmount = smoothStep(((morph - 0.68f) / 0.32f).coerceIn(0f, 1f))

        canvas.save()
        canvas.rotate(rotation * rotationAmount, centerX, centerY)

        // The filled play triangle fades while its perimeter bends into the open loop.
        if (morph < 1f) {
            shapePath.reset()
            shapePath.moveTo(points[0], points[1])
            for (index in 1 until POINT_COUNT) {
                shapePath.lineTo(points[index * 2], points[index * 2 + 1])
            }
            shapePath.close()
            fillPaint.alpha = ((1f - morph) * drawableAlpha).toInt()
            canvas.drawPath(shapePath, fillPaint)
        }

        // A tapered, fading tail and rounded head make the loop read as a small moving snake.
        strokePaint.strokeWidth = size * 0.055f
        val strokeReveal = smoothStep((morph / 0.78f).coerceIn(0f, 1f))
        val pointsPerSegment = POINT_COUNT / SEGMENT_COUNT
        for (segment in 0 until SEGMENT_COUNT) {
            val start = segment * pointsPerSegment
            val end = if (segment == SEGMENT_COUNT - 1) POINT_COUNT - 1
            else (segment + 1) * pointsPerSegment
            segmentPath.reset()
            segmentPath.moveTo(points[start * 2], points[start * 2 + 1])
            for (index in start + 1..end) {
                segmentPath.lineTo(points[index * 2], points[index * 2 + 1])
            }
            val tailProgress = (segment + 1f) / SEGMENT_COUNT
            strokePaint.alpha = (drawableAlpha * strokeReveal * (0.16f + 0.84f * tailProgress)).toInt()
            strokePaint.strokeWidth = size * (0.038f + 0.019f * tailProgress)
            canvas.drawPath(segmentPath, strokePaint)
        }

        val headX = points[(POINT_COUNT - 1) * 2]
        val headY = points[(POINT_COUNT - 1) * 2 + 1]
        fillPaint.alpha = (drawableAlpha * strokeReveal).toInt()
        canvas.drawCircle(headX, headY, size * 0.038f, fillPaint)
        canvas.restore()
    }

    private fun buildMorphedPoints(
        centerX: Float,
        centerY: Float,
        size: Float,
        morph: Float,
        wavePhase: Float,
    ) {
        val pointsPerSide = POINT_COUNT / TRIANGLE_POINT_COUNT
        val baseRadius = size * 0.275f
        val waveAmplitude = size * 0.037f * morph

        for (index in 0 until POINT_COUNT) {
            val side = (index / pointsPerSide).coerceAtMost(TRIANGLE_POINT_COUNT - 1)
            val sideProgress = (index % pointsPerSide).toFloat() / pointsPerSide
            val nextSide = (side + 1) % TRIANGLE_POINT_COUNT
            val triangleX = centerX + size * lerp(
                TRIANGLE_POINTS[side * 2],
                TRIANGLE_POINTS[nextSide * 2],
                sideProgress,
            )
            val triangleY = centerY + size * lerp(
                TRIANGLE_POINTS[side * 2 + 1],
                TRIANGLE_POINTS[nextSide * 2 + 1],
                sideProgress,
            )

            val loopProgress = index.toFloat() / (POINT_COUNT - 1)
            val angle = START_ANGLE_RADIANS + loopProgress * LOOP_SWEEP_RADIANS
            val radius = baseRadius + waveAmplitude * sin(WAVE_COUNT * angle - wavePhase)
            val snakeX = centerX + radius * cos(angle)
            val snakeY = centerY + radius * sin(angle)

            points[index * 2] = lerp(triangleX, snakeX, morph)
            points[index * 2 + 1] = lerp(triangleY, snakeY, morph)
        }
    }

    /** Used when motion is disabled: retain the informative snake shape without animating it. */
    fun showStaticLoading() {
        showCompletedLoop = true
        invalidateSelf()
    }

    override fun start() {
        if (running) return
        running = true
        showCompletedLoop = false
        startedAtMillis = SystemClock.uptimeMillis()
        frameAnimator.start()
    }

    override fun stop() {
        if (!running) return
        running = false
        frameAnimator.cancel()
    }

    override fun isRunning(): Boolean = running

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        backgroundPaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = intrinsicSize
    override fun getIntrinsicHeight(): Int = intrinsicSize

    private fun smoothStep(value: Float): Float = value * value * (3f - 2f * value)
    private fun lerp(start: Float, end: Float, progress: Float): Float =
        start + (end - start) * progress

    private companion object {
        const val POINT_COUNT = 72
        const val SEGMENT_COUNT = 12
        const val MORPH_DURATION_MILLIS = 360L
        const val LOOP_DURATION_MILLIS = 1_050L
        const val WAVE_DURATION_MILLIS = 720L
        const val WAVE_COUNT = 5f
        const val TRIANGLE_POINT_COUNT = 3
        const val START_ANGLE_RADIANS = (-PI / 2.0).toFloat()
        const val LOOP_SWEEP_RADIANS = (PI * 1.72).toFloat()
        val TRIANGLE_POINTS = floatArrayOf(
            -0.105f, -0.18f,
            0.18f, 0f,
            -0.105f, 0.18f,
        )
    }
}
