package com.example.floatingss

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.abs

class FloatingScreenshotService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "com.example.floatingss.ACTION_STOP"
        private const val CHANNEL_ID = "floating_ss_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private var floatingBall: View? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var cachedBitmap: Bitmap? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    private var isCapturing = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification()

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izin tampil di atas aplikasi belum aktif", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val resultData = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }

        if (resultCode == -1 || resultData == null) {
            Toast.makeText(this, "Data izin layar tidak ditemukan", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            setupScreenMetrics()
            setupFloatingBall()
            setupMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Floating Screenshot",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val stopIntent = Intent(this, FloatingScreenshotService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Floating Screenshot Aktif")
            .setContentText("Ketuk bola biru mengambang untuk screenshot")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Matikan", stopPendingIntent)
            .setOngoing(true)
            .build()

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun setupScreenMetrics() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi
    }

    private fun setupFloatingBall() {
        if (floatingBall != null) return

        val density = resources.displayMetrics.density
        val ballSizePx = (40 * density).toInt()
        val innerDotSizePx = (14 * density).toInt()

        val outerDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E60284C7"))
            setStroke((3 * density).toInt(), Color.WHITE)
        }

        val innerDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }

        val container = FrameLayout(this).apply {
            background = outerDrawable
            elevation = 8 * density
        }

        val innerDot = View(this).apply {
            background = innerDrawable
        }

        val dotParams = FrameLayout.LayoutParams(innerDotSizePx, innerDotSizePx).apply {
            gravity = Gravity.CENTER
        }
        container.addView(innerDot, dotParams)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            ballSizePx,
            ballSizePx,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 30
            y = 350
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        container.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val diffX = abs(event.rawX - initialTouchX)
                    val diffY = abs(event.rawY - initialTouchY)
                    if (diffX < 25 && diffY < 25) {
                        triggerScreenshot()
                    }
                    true
                }
                else -> false
            }
        }

        floatingBall = container
        windowManager.addView(container, params)
    }

    private fun setupMediaProjection(resultCode: Int, resultData: Intent) {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Toast.makeText(
                    this@FloatingScreenshotService,
                    "Sesi layar berhenti. Pastikan pilih 'Seluruh layar' saat mengaktifkan.",
                    Toast.LENGTH_LONG
                ).show()
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            if (isCapturing) return@setOnImageAvailableListener
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val bmp = imageToBitmap(image)
                cachedBitmap?.recycle()
                cachedBitmap = bmp
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, mainHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "FloatingScreenCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            mainHandler
        )
    }

    private fun triggerScreenshot() {
        if (isCapturing) return
        isCapturing = true

        floatingBall?.apply {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            visibility = View.INVISIBLE
        }

        mainHandler.postDelayed({
            captureAndSave()
        }, 160)
    }

    private fun captureAndSave() {
        try {
            var finalBitmap: Bitmap? = null
            val freshImage = imageReader?.acquireLatestImage()

            if (freshImage != null) {
                finalBitmap = imageToBitmap(freshImage)
                freshImage.close()
                cachedBitmap?.recycle()
                cachedBitmap = finalBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else if (cachedBitmap != null && !cachedBitmap!!.isRecycled) {
                finalBitmap = cachedBitmap!!.copy(Bitmap.Config.ARGB_8888, false)
            }

            if (finalBitmap != null) {
                saveBitmapToGallery(finalBitmap)
                finalBitmap.recycle()
                restoreBall()
                Toast.makeText(this, "Screenshot tersimpan!", Toast.LENGTH_SHORT).show()
            } else {
                restoreBall()
                Toast.makeText(this, "Layar belum siap, ketuk lagi", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            restoreBall()
            Toast.makeText(this, "Gagal: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * screenWidth

        val paddedBitmap = Bitmap.createBitmap(
            screenWidth + rowPadding / pixelStride,
            screenHeight,
            Bitmap.Config.ARGB_8888
        )
        paddedBitmap.copyPixelsFromBuffer(buffer)

        val cleanBitmap = Bitmap.createBitmap(paddedBitmap, 0, 0, screenWidth, screenHeight)
        if (paddedBitmap != cleanBitmap) {
            paddedBitmap.recycle()
        }
        return cleanBitmap
    }

    private fun restoreBall() {
        floatingBall?.visibility = View.VISIBLE
        isCapturing = false
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val filename = "Screenshot_${System.currentTimeMillis()}.png"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/Screenshots"
                )
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            uri?.let {
                val outputStream: OutputStream? = contentResolver.openOutputStream(it)
                outputStream?.use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                }
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "Screenshots"
            )
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, filename)
            FileOutputStream(file).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
        }
    }

    override fun onDestroy() {
        floatingBall?.let {
            if (it.isAttachedToWindow) windowManager.removeView(it)
        }
        floatingBall = null
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        cachedBitmap?.recycle()
        cachedBitmap = null
        super.onDestroy()
    }
}
