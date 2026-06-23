package com.hearwechat.vision

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

/**
 * Shared screen capture manager.
 *
 * MediaProjection permission is granted from Activity, but actual capture may
 * happen from Activity or AccessibilityService, so projection state must be shared.
 */
class ScreenCaptureManager(private val context: Context) {

    companion object {
        private const val TAG = "ScreenCaptureMgr"
        private var sharedMediaProjection: MediaProjection? = null

        fun isProjectionReady(): Boolean = sharedMediaProjection != null

        fun setSharedProjection(projection: MediaProjection?) {
            sharedMediaProjection = projection
        }

        fun clearSharedProjection() {
            sharedMediaProjection = null
        }

        fun stopSharedProjection() {
            sharedMediaProjection?.stop()
            sharedMediaProjection = null
        }
    }

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var activeProjection: MediaProjection? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private val handler = Handler(Looper.getMainLooper())

    private var isCapturing = false
    private var lastCaptureTime = 0L
    private val minCaptureIntervalMs = 2000L
    private val captureRetryDelayMs = 120L
    private val maxCaptureRetries = 8

    fun capture(onComplete: (Bitmap?) -> Unit) {
        Log.i(TAG, "capture requested")
        val now = System.currentTimeMillis()
        val intervalMs = now - lastCaptureTime
        if (isCapturing) {
            Log.w(TAG, "capture skipped because another capture is still marked running")
            onComplete(null)
            return
        }
        if (intervalMs < minCaptureIntervalMs) {
            Log.w(TAG, "capture skipped because interval is too short: ${intervalMs}ms")
            onComplete(null)
            return
        }

        val projection = sharedMediaProjection ?: run {
            Log.w(TAG, "capture skipped because sharedMediaProjection is null")
            onComplete(null)
            return
        }

        isCapturing = true

        try {
            val metrics = getScreenMetrics()
            ensureVirtualDisplay(projection, metrics)
            lastCaptureTime = now
            attemptAcquireImage(0, onComplete)
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed before acquireLatestImage", t)
            releaseImageReader()
            isCapturing = false
            onComplete(null)
        }
    }

    fun clipChatArea(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height

        val roiX = (width * 0.05).toInt()
        val roiY = (height * 0.12).toInt()
        val roiW = (width * 0.90).toInt()
        val roiH = (height * 0.75).toInt()

        return Bitmap.createBitmap(bitmap, roiX, roiY, roiW, roiH)
    }

    fun clipLatestMessageArea(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height

        val roiX = (width * 0.03).toInt()
        val roiY = (height * 0.34).toInt()
        val roiW = (width * 0.94).toInt()
        val roiH = (height * 0.34).toInt()

        return Bitmap.createBitmap(bitmap, roiX, roiY, roiW, roiH)
    }

    fun initMediaProjection(resultCode: Int, data: Intent) {
        Log.i(TAG, "initMediaProjection resultCode=$resultCode")
        try {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            stopSharedProjection()
            sharedMediaProjection = manager.getMediaProjection(resultCode, data)
            Log.i(TAG, "initMediaProjection projectionNull=${sharedMediaProjection == null}")

            sharedMediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "MediaProjection onStop")
                    clearSharedProjection()
                }
            }, handler)
        } catch (t: Throwable) {
            Log.e(TAG, "initMediaProjection failed", t)
            clearSharedProjection()
        }
    }

    private fun imageToBitmap(image: android.media.Image): Bitmap {
        val planes = image.planes
        val buffer = planes[0].buffer
        val pixelStride = planes[0].pixelStride
        val width = image.width
        val height = image.height

        val bitmap = Bitmap.createBitmap(
            width + (pixelStride - 1) / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        bitmap.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(bitmap, 0, 0, width, height)
    }

    private fun getScreenMetrics(): DisplayMetrics {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getMetrics(metrics)
        return metrics
    }

    private fun releaseImageReader() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        activeProjection = null
        captureWidth = 0
        captureHeight = 0
    }

    fun release() {
        isCapturing = false
        releaseImageReader()
    }

    private fun ensureVirtualDisplay(projection: MediaProjection, metrics: DisplayMetrics) {
        val sameProjection = activeProjection === projection
        val sameSize = captureWidth == metrics.widthPixels && captureHeight == metrics.heightPixels
        if (sameProjection && sameSize && virtualDisplay != null && imageReader != null) {
            Log.i(TAG, "Reusing existing VirtualDisplay width=$captureWidth height=$captureHeight")
            return
        }

        if (!sameProjection || !sameSize) {
            Log.i(
                TAG,
                "Resetting capture resources projectionChanged=${!sameProjection} sizeChanged=${!sameSize}"
            )
            releaseImageReader()
        }

        imageReader = ImageReader.newInstance(
            metrics.widthPixels,
            metrics.heightPixels,
            android.graphics.PixelFormat.RGBA_8888,
            2
        )
        captureWidth = metrics.widthPixels
        captureHeight = metrics.heightPixels
        activeProjection = projection
        Log.i(TAG, "ImageReader created width=${metrics.widthPixels} height=${metrics.heightPixels}")

        virtualDisplay = projection.createVirtualDisplay(
            "HearWeChat_Capture",
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )
        Log.i(TAG, "VirtualDisplay created null=${virtualDisplay == null}")
    }

    private fun attemptAcquireImage(retryCount: Int, onComplete: (Bitmap?) -> Unit) {
        handler.postDelayed({
            Log.i(TAG, "capture acquireLatestImage begin retry=$retryCount")
            try {
                val image = imageReader?.acquireLatestImage()
                if (image != null) {
                    Log.i(TAG, "capture acquired image successfully")
                    val bitmap = imageToBitmap(image)
                    image.close()
                    isCapturing = false
                    onComplete(bitmap)
                    return@postDelayed
                }

                if (retryCount < maxCaptureRetries) {
                    Log.w(TAG, "capture returned null image, retrying")
                    attemptAcquireImage(retryCount + 1, onComplete)
                } else {
                    Log.w(TAG, "capture returned null image after retries")
                    isCapturing = false
                    onComplete(null)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "capture failed while acquiring image", t)
                isCapturing = false
                onComplete(null)
            }
        }, if (retryCount == 0) 220L else captureRetryDelayMs)
    }
}
