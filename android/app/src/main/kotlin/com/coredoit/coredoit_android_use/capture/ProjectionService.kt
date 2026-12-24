package com.coredoit.coredoit_android_use.capture

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.view.WindowManager
import com.coredoit.coredoit_android_use.ControlApplication
import com.coredoit.coredoit_android_use.engine.contract.Refused
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** API 29–33 only. No screen stream between RPCs, no disk or reusable consent data. */
@Suppress("DEPRECATION")
class ProjectionService : Service() {
    companion object {
        @Volatile private var current: ProjectionService? = null
        fun frame(area: Rect, valid: () -> Boolean): Bitmap =
            current?.grab(area, valid) ?: throw Refused("projection_required")
    }

    private val runtime get() = application as ControlApplication
    private var id = -1L
    @Volatile private var projection: MediaProjection? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val epoch = intent?.getLongExtra("epoch", -1) ?: -1L
        if (Build.VERSION.SDK_INT !in 29..33 || !runtime.imageActive(epoch)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        id = epoch
        try {
            val channel = "screen-share"
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "화면 공유", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).apply {
                action = "stop:$epoch"
                putExtra("epoch", epoch)
            }, PendingIntent.FLAG_IMMUTABLE)
            if (intent?.action == "stop:$epoch") {
                runtime.stopIfCurrent(epoch, com.coredoit.coredoit_android_use.session.SessionEnd.Reason.USER)
                stopSelf()
                return START_NOT_STICKY
            }
            val note = Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Coredoit · 화면 공유 대기")
                .setContentText("허용한 범위에서 요청 시에만 캡처합니다. 중지하면 묶음 전체가 종료됩니다.")
                .addAction(Notification.Action.Builder(null, "세션 중지", stop).build())
                .setOngoing(true).build()
            startForeground(2819, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val data = checkNotNull(intent?.getParcelableExtra<Intent>("consent"))
            val handle = checkNotNull(getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, data))
            handle.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === handle) {
                        projection = null
                        runtime.stopIfCurrent(epoch)
                        stopSelf()
                    }
                }
            }, Handler(mainLooper))
            projection = handle
            current = this
            if (!runtime.imageActive(epoch)) stopSelf()
        } catch (_: Exception) {
            runtime.stopIfCurrent(epoch)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (current === this) current = null
        val handle = projection
        projection = null
        handle?.stop()
        runtime.stopIfCurrent(id)
        super.onDestroy()
    }

    private fun grab(area: Rect, valid: () -> Boolean): Bitmap {
        val handle = projection ?: throw Refused("projection_required")
        fun ready() = current === this && projection === handle && runtime.imageActive(id) && valid()
        val screen = getSystemService(WindowManager::class.java).defaultDisplay
        val rotation = screen.rotation
        val metrics = DisplayMetrics().also(screen::getRealMetrics)
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        if (!ready() || !Rect(0, 0, w, h).contains(area) || w.toLong() * h !in 1..8_500_000)
            throw Refused("unsafe_capture")
        val signal = CountDownLatch(1)
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).use { reader ->
            reader.setOnImageAvailableListener({ signal.countDown() }, Handler(mainLooper))
            val display = handle.createVirtualDisplay("Coredoit", w, h, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null)
                ?: throw Refused("capture_failed")
            try {
                if (!signal.await(3, TimeUnit.SECONDS) || !ready()) throw Refused("capture_timeout")
                val image = reader.acquireLatestImage() ?: throw Refused("capture_failed")
                image.use {
                    val plane = image.planes.single()
                    if (plane.pixelStride != 4 || plane.rowStride < 4*w || screen.rotation != rotation ||
                        image.width != w || image.height != h || !ready()) throw Refused("unsafe_capture")
                    val bytes = plane.buffer
                    val pixels = java.nio.ByteBuffer.allocate(area.width() * area.height() * 4)
                    for (row in area.top until area.bottom) {
                        val offset = row * plane.rowStride + area.left * 4
                        bytes.limit(offset + area.width() * 4).position(offset)
                        pixels.put(bytes)
                    }
                    pixels.rewind()
                    if (!ready() || screen.rotation != rotation) throw Refused("cancelled")
                    return Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
                        .also { it.copyPixelsFromBuffer(pixels) }
                }
            } finally {
                display.release()
            }
        }
    }
}
