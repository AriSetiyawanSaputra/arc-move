package com.arcmove.app.vision

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Cropped RAM-only bitmaps returned by [ScreenCaptureManager.captureCrops].
 * Callers MUST call [recycleAll] inside a `finally` block.
 */
data class CapturedCrops(
    val boardBitmap: Bitmap?,
    val clockBitmap: Bitmap?
) {
    fun recycleAll() {
        if (boardBitmap != null && !boardBitmap.isRecycled) {
            boardBitmap.recycle()
        }
        if (clockBitmap != null && !clockBitmap.isRecycled) {
            clockBitmap.recycle()
        }
    }
}

/**
 * Manages Android MediaProjection -> VirtualDisplay -> ImageReader (RGBA_8888, maxImages=3)
 * on a dedicated background HandlerThread.
 *
 * System-Stability Guarantees (prevents SurfaceFlinger / SystemUI ANR or crash):
 * 1. **Strictly single-threaded `ImageReader` access:** ONLY `OnImageAvailableListener` on
 *    `ArcMoveCaptureThread` ever calls `acquireLatestImage()`. Coroutine threads NEVER touch
 *    `ImageReader`, eliminating native BufferQueue consumer corruption/deadlocks.
 * 2. **2x downscaled VirtualDisplay:** Renders at half linear resolution (e.g., 540x1200 on
 *    1080x2400 displays = 75% lower GPU fill-rate and 4x smaller frame buffer) while preserving
 *    ~67x67px per chess square (well above the 24x24/32x32 classifier resolution).
 * 3. **10 FPS decode throttle + single reused Bitmap buffer:** Excess VSync frames during
 *    60-120Hz animations (e.g., Chrome Game Over modals) are immediately closed without copying.
 */
class ScreenCaptureManager(context: Context) {

    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val stateLock = Any()
    private val frameLock = Any()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var reusableFrameBitmap: Bitmap? = null
    private var fullScreenWidth: Int = 0
    private var fullScreenHeight: Int = 0
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var lastDecodedAtMs: Long = 0L
    private val frameSequenceCounter = AtomicLong(0L)

    @Volatile
    private var forceDecodeNextFrame: Boolean = false

    @Volatile
    var isRunning: Boolean = false
        private set

    val frameSequence: Long
        get() = frameSequenceCounter.get()

    /**
     * Signals the dedicated `ArcMoveCaptureThread` to bypass the 100ms decode throttle for the
     * very next incoming frame (used right after hiding arrows for guaranteed arrow-free crops).
     */
    fun requestFreshFrame() {
        forceDecodeNextFrame = true
    }

    /**
     * Starts virtual display capture using an already-authorized [projection].
     * Caller MUST have already entered foreground with `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`.
     */
    fun start(
        projection: MediaProjection,
        onProjectionStopped: () -> Unit
    ): Boolean {
        synchronized(stateLock) {
            stopInternal()

            val (screenW, screenH, densityDpi) = resolveDisplayMetrics()
            if (screenW <= 0 || screenH <= 0) {
                Log.e(TAG, "Invalid screen metrics: ${screenW}x$screenH")
                return false
            }

            // Downscale VirtualDisplay by 2x when screen width >= 720px (cuts GPU load by 75%),
            // keeping dimensions strictly even for clean native gralloc stride alignment.
            val vdScale = if (screenW >= 720) VIRTUAL_DISPLAY_DOWNSCALE else 1
            val vdWidth = ((screenW / vdScale).coerceAtLeast(320)) and 1.inv()
            val vdHeight = ((screenH / vdScale).coerceAtLeast(320)) and 1.inv()
            val vdDpi = (densityDpi / vdScale).coerceAtLeast(120)

            fullScreenWidth = screenW
            fullScreenHeight = screenH
            captureWidth = vdWidth
            captureHeight = vdHeight

            val thread = HandlerThread("ArcMoveCaptureThread").apply { start() }
            val handler = Handler(thread.looper)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system or user.")
                    stop()
                    onProjectionStopped()
                }
            }

            return try {
                // Android 14+ requirement: registerCallback BEFORE createVirtualDisplay().
                projection.registerCallback(callback, handler)

                val reader = ImageReader.newInstance(
                    vdWidth,
                    vdHeight,
                    PixelFormat.RGBA_8888,
                    MAX_IMAGES
                )
                reader.setOnImageAvailableListener({ r ->
                    onImageAvailableOnCaptureThread(r)
                }, handler)

                val display = projection.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    vdWidth,
                    vdHeight,
                    vdDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler
                )

                if (display == null) {
                    reader.close()
                    projection.unregisterCallback(callback)
                    thread.quitSafely()
                    Log.e(TAG, "createVirtualDisplay returned null.")
                    return false
                }

                captureThread = thread
                captureHandler = handler
                mediaProjection = projection
                projectionCallback = callback
                imageReader = reader
                virtualDisplay = display
                lastDecodedAtMs = 0L
                isRunning = true
                Log.i(
                    TAG,
                    "ScreenCaptureManager started (screen=${screenW}x$screenH, vd=${vdWidth}x$vdHeight @ ${vdDpi}dpi)"
                )
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start MediaProjection VirtualDisplay: ${e.message}")
                try {
                    projection.unregisterCallback(callback)
                } catch (_: Exception) {
                }
                thread.quitSafely()
                stopInternal()
                false
            }
        }
    }

    /**
     * Crops [boardRect] and/or [clockRect] safely from the latest cached frame buffer.
     * NEVER touches [ImageReader] directly (100% safe to call from any coroutine thread).
     */
    fun captureCrops(
        boardRect: Rect?,
        clockRect: Rect?,
        calibrationScreenWidth: Int = 0,
        calibrationScreenHeight: Int = 0
    ): CapturedCrops? {
        if (!isRunning) return null

        synchronized(frameLock) {
            val fullBitmap = reusableFrameBitmap
            if (fullBitmap == null || fullBitmap.isRecycled) return null

            val imgWidth = captureWidth
            val imgHeight = captureHeight
            if (imgWidth <= 0 || imgHeight <= 0) return null

            val refW = if (calibrationScreenWidth > 0) calibrationScreenWidth else fullScreenWidth
            val refH = if (calibrationScreenHeight > 0) calibrationScreenHeight else fullScreenHeight
            val scaleX = if (refW > 0) imgWidth.toFloat() / refW.toFloat() else 1f
            val scaleY = if (refH > 0) imgHeight.toFloat() / refH.toFloat() else 1f

            return try {
                val croppedBoard = boardRect?.let {
                    cropScaledRect(fullBitmap, it, imgWidth, imgHeight, scaleX, scaleY)
                }
                val croppedClock = clockRect?.let {
                    cropScaledRect(fullBitmap, it, imgWidth, imgHeight, scaleX, scaleY)
                }
                CapturedCrops(
                    boardBitmap = croppedBoard,
                    clockBitmap = croppedClock
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to crop cached frame: ${e.message}")
                null
            }
        }
    }

    /**
     * Produces a downscaled grayscale + RGB frame from the cached VirtualDisplay buffer
     * without touching [ImageReader].
     *
     * Defaults to `downscaleFactor = 2` (matching the native 2x VirtualDisplay buffer directly
     * with ZERO extra downscale blur or scaling copy, giving ~2x sharper board edge detection).
     */
    fun captureDownscaledLumaFrame(downscaleFactor: Int = 2): DownscaledLumaFrame? {
        if (!isRunning) return null

        val targetFullW: Int
        val targetFullH: Int
        val dsW: Int
        val dsH: Int
        val pixels: IntArray

        synchronized(frameLock) {
            val fullBitmap = reusableFrameBitmap
            if (fullBitmap == null || fullBitmap.isRecycled) return null
            val capW = captureWidth
            val capH = captureHeight
            targetFullW = fullScreenWidth.takeIf { it > 0 } ?: capW
            targetFullH = fullScreenHeight.takeIf { it > 0 } ?: capH
            if (capW <= 0 || capH <= 0) return null

            val factor = downscaleFactor.coerceIn(2, 8)
            val desiredW = (targetFullW / factor).coerceAtLeast(32)
            val desiredH = (targetFullH / factor).coerceAtLeast(32)

            // Fast-path: when requested resolution is close to the native VirtualDisplay capture
            // resolution (e.g. factor == 2 on 2x VirtualDisplay), read directly with ZERO scaling.
            val useDirectNative = kotlin.math.abs(desiredW - capW) <= 4 &&
                kotlin.math.abs(desiredH - capH) <= 4
            dsW = if (useDirectNative) capW else desiredW
            dsH = if (useDirectNative) capH else desiredH
            pixels = IntArray(dsW * dsH)

            var croppedScreen: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                if (useDirectNative) {
                    fullBitmap.getPixels(pixels, 0, dsW, 0, 0, dsW, dsH)
                } else {
                    croppedScreen = if (fullBitmap.width != capW) {
                        Bitmap.createBitmap(fullBitmap, 0, 0, capW, capH)
                    } else {
                        fullBitmap
                    }
                    scaled = Bitmap.createScaledBitmap(croppedScreen!!, dsW, dsH, true)
                    scaled!!.getPixels(pixels, 0, dsW, 0, 0, dsW, dsH)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed creating downscaled luma frame: ${e.message}")
                return null
            } finally {
                if (scaled != null && scaled !== croppedScreen && !scaled!!.isRecycled) {
                    scaled!!.recycle()
                }
                if (croppedScreen != null && croppedScreen !== fullBitmap && !croppedScreen!!.isRecycled) {
                    croppedScreen!!.recycle()
                }
            }
        }

        val luma = FloatArray(pixels.size) { i ->
            val px = pixels[i]
            val r = ((px ushr 16) and 0xFF) / 255f
            val g = ((px ushr 8) and 0xFF) / 255f
            val b = (px and 0xFF) / 255f
            0.299f * r + 0.587f * g + 0.114f * b
        }

        return DownscaledLumaFrame(
            luma = luma,
            width = dsW,
            height = dsH,
            fullWidth = targetFullW,
            fullHeight = targetFullH,
            rgb = pixels
        )
    }

    /**
     * Executed EXCLUSIVELY on `ArcMoveCaptureThread` (`HandlerThread`).
     * Always acquires and closes the [Image] promptly in `finally` so SurfaceFlinger's
     * BufferQueue never stalls or leaks graphic buffers.
     */
    private fun onImageAvailableOnCaptureThread(reader: ImageReader) {
        if (!isRunning) {
            try {
                reader.acquireLatestImage()?.close()
            } catch (_: Exception) {
            }
            return
        }

        val image: Image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } catch (e: Exception) {
            Log.w(TAG, "acquireLatestImage error: ${e.message}")
            null
        } ?: return

        try {
            val now = SystemClock.elapsedRealtime()
            val forceNow = forceDecodeNextFrame
            // Cap decoding to ~10 FPS (100ms) for snappy Bullet chess latency while dropping excess 60-120Hz frames.
            if (!forceNow && reusableFrameBitmap != null && now - lastDecodedAtMs < MIN_LISTENER_DECODE_MS) {
                return
            }
            if (forceNow) {
                forceDecodeNextFrame = false
            }

            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val imgWidth = image.width
            val imgHeight = image.height
            if (pixelStride <= 0 || imgWidth <= 0 || imgHeight <= 0) return

            val rowPadding = max(0, rowStride - pixelStride * imgWidth)
            val paddedWidth = imgWidth + rowPadding / pixelStride

            synchronized(frameLock) {
                if (!isRunning) return
                val existing = reusableFrameBitmap
                val target = if (existing != null &&
                    !existing.isRecycled &&
                    existing.width == paddedWidth &&
                    existing.height == imgHeight
                ) {
                    existing
                } else {
                    if (existing != null && !existing.isRecycled) {
                        existing.recycle()
                    }
                    Bitmap.createBitmap(paddedWidth, imgHeight, Bitmap.Config.ARGB_8888).also {
                        reusableFrameBitmap = it
                    }
                }

                buffer.rewind()
                target.copyPixelsFromBuffer(buffer)
                captureWidth = imgWidth
                captureHeight = imgHeight
                lastDecodedAtMs = now
                frameSequenceCounter.incrementAndGet()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed decoding ImageReader frame: ${e.message}")
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        isRunning = false

        try {
            imageReader?.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }

        try {
            virtualDisplay?.surface = null
        } catch (_: Exception) {
        }

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        val proj = mediaProjection
        val cb = projectionCallback
        if (proj != null && cb != null) {
            try {
                proj.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        projectionCallback = null

        try {
            proj?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null

        synchronized(frameLock) {
            if (reusableFrameBitmap != null && !reusableFrameBitmap!!.isRecycled) {
                reusableFrameBitmap!!.recycle()
            }
            reusableFrameBitmap = null
            captureWidth = 0
            captureHeight = 0
            lastDecodedAtMs = 0L
        }
    }

    private fun cropScaledRect(
        source: Bitmap,
        rect: Rect,
        maxWidth: Int,
        maxHeight: Int,
        scaleX: Float,
        scaleY: Float
    ): Bitmap? {
        val left = (rect.left * scaleX).toInt().coerceIn(0, maxWidth - 1)
        val top = (rect.top * scaleY).toInt().coerceIn(0, maxHeight - 1)
        val right = (rect.right * scaleX).toInt().coerceIn(left + 1, maxWidth)
        val bottom = (rect.bottom * scaleY).toInt().coerceIn(top + 1, maxHeight)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return null
        return Bitmap.createBitmap(source, left, top, w, h)
    }

    private fun resolveDisplayMetrics(): Triple<Int, Int, Int> {
        val densityDpi = appContext.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), densityDpi)
        } else {
            val dm = Resources.getSystem().displayMetrics
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }
    }

    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "ArcMoveCaptureDisplay"
        private const val VIRTUAL_DISPLAY_DOWNSCALE = 2
        private const val MAX_IMAGES = 4
        private const val MIN_LISTENER_DECODE_MS = 100L
    }
}
