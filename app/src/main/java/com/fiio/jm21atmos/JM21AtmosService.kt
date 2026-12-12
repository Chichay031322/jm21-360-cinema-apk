package com.fiio.jm21atmos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat

class JM21AtmosService : Service() {

    companion object {
        const val CHANNEL_ID = "jm21_360_cinema_channel"
        const val NOTIF_ID = 2101
        const val ACTION_UPDATE = "com.fiio.jm21atmos.UPDATE"
        const val ACTION_SLIDER = "com.fiio.jm21atmos.SLIDER"
        const val ACTION_STOP = "com.fiio.jm21atmos.STOP"

        var isRunning = false
        var statusMessage = "Inactive"
        var currentMode = "Sony360"
        var tubeWarmthOn = true
        var customWidth = 650
        var customBass = 500
    }

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var equalizer: Equalizer? = null
    private var virtualizer: Virtualizer? = null
    private var bassBoost: BassBoost? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val keepAliveHandler = Handler(Looper.getMainLooper())
    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                applyJm21Dsp()
                keepAliveHandler.postDelayed(this, 2000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JM21CinemaDSP::DspWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())

        if (intent?.action == ACTION_STOP) {
            isRunning = false
            keepAliveHandler.removeCallbacks(keepAliveRunnable)
            releaseAll()
            if (wakeLock?.isHeld == true) {
                try { wakeLock?.release() } catch (_: Throwable) {}
            }
            statusMessage = "JM21 360 Cinema DSP Bypassed"
            stopForeground(true)
            return START_NOT_STICKY
        }

        if (wakeLock?.isHeld == false) {
            try { wakeLock?.acquire() } catch (_: Throwable) {}
        }
        isRunning = true
        applyJm21Dsp()
        keepAliveHandler.removeCallbacks(keepAliveRunnable)
        keepAliveHandler.postDelayed(keepAliveRunnable, 2000L)
        return START_STICKY
    }

    private fun applyJm21Dsp() {
        val bandCutoffs = floatArrayOf(32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        val bassTrim = (customBass - 500) / 500f * 3.5f

        val gains10 = when (currentMode) {
            "Sony360" -> floatArrayOf(2.8f + bassTrim, 2.2f + bassTrim, 0.5f, -2.2f, -1.0f, 0.5f, 1.8f, 3.0f, 3.8f, 4.2f)
            "DTSX"    -> floatArrayOf(4.2f + bassTrim, 3.5f + bassTrim, 1.0f, -1.8f, -0.8f, 0.4f, 1.5f, 2.8f, 3.4f, 3.6f)
            "Tube"    -> floatArrayOf(2.2f + bassTrim, 2.6f + bassTrim, 2.4f, 1.8f, 1.0f, 0.3f, -0.4f, -1.2f, -2.0f, -2.8f)
            "IMAX"    -> floatArrayOf(5.8f + bassTrim, 4.8f + bassTrim, 1.5f, -1.5f, -0.8f, 0.2f, 1.2f, 2.2f, 2.8f, 3.0f)
            else      -> floatArrayOf(2.8f + bassTrim, 2.2f + bassTrim, 0.5f, -2.2f, -1.0f, 0.5f, 1.8f, 3.0f, 3.8f, 4.2f)
        }

        if (tubeWarmthOn && currentMode != "Tube") {
            gains10[1] += 0.9f
            gains10[2] += 1.2f
            gains10[3] += 0.8f
            gains10[8] -= 0.7f
            gains10[9] -= 1.1f
        }

        var dpOk = false
        var eqOk = false
        var virtOk = false
        var bassOk = false

        // 1. Android 13 Studio 10-Band DynamicsProcessing + Limiter on Session 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                if (dynamicsProcessing == null) {
                    val config = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,
                        true, 10,
                        false, 0,
                        true, 10,
                        true
                    ).build()
                    dynamicsProcessing = DynamicsProcessing(0, 0, config)
                }
                val dp = dynamicsProcessing!!
                if (!dp.enabled) dp.enabled = true

                val postEq = DynamicsProcessing.Eq(true, true, 10)
                for (i in 0 until 10) {
                    val band = DynamicsProcessing.EqBand(true, bandCutoffs[i], gains10[i].coerceIn(-12f, 12f))
                    postEq.setBand(i, band)
                }
                dp.setPostEqAllChannelsTo(postEq)

                val limiter = DynamicsProcessing.Limiter(
                    true, true, 0,
                    1.0f, 60.0f, 4.0f, -1.0f, 0.0f
                )
                dp.setLimiterAllChannelsTo(limiter)
                dpOk = true
            } catch (_: Throwable) {
                try { dynamicsProcessing?.release() } catch (_: Throwable) {}
                dynamicsProcessing = null
            }
        }

        // 2. Fallback 5-Band Equalizer if DynamicsProcessing isn't exposed by HAL
        if (!dpOk) {
            try {
                if (equalizer == null) equalizer = Equalizer(0, 0)
                val eq = equalizer!!
                if (!eq.enabled) eq.enabled = true
                val bands = eq.numberOfBands.toInt()
                val minMb = eq.bandLevelRange[0].toInt()
                val maxMb = eq.bandLevelRange[1].toInt()
                val fallback5 = floatArrayOf(gains10[1], gains10[3], gains10[5], gains10[7], gains10[8])
                for (i in 0 until bands) {
                    val db = fallback5[i.coerceAtMost(fallback5.size - 1)]
                    val mb = (db * 100f).toInt().coerceIn(minMb, maxMb).toShort()
                    eq.setBandLevel(i.toShort(), mb)
                }
                eqOk = true
            } catch (_: Throwable) {
                try { equalizer?.release() } catch (_: Throwable) {}
                equalizer = null
            }
        }

        // 3. 360 Spatial Stage Virtualizer
        try {
            if (virtualizer == null) virtualizer = Virtualizer(0, 0)
            val virt = virtualizer!!
            if (!virt.enabled) virt.enabled = true
            if (virt.strengthSupported) {
                val w = ((customWidth / 1000f) * 850f).toInt().coerceIn(0, 850).toShort()
                virt.setStrength(w)
            }
            virtOk = true
        } catch (_: Throwable) {
            try { virtualizer?.release() } catch (_: Throwable) {}
            virtualizer = null
        }

        // 4. Hardware BassBoost
        try {
            if (bassBoost == null) bassBoost = BassBoost(0, 0)
            val bass = bassBoost!!
            if (!bass.enabled) bass.enabled = true
            if (bass.strengthSupported) {
                val b = ((customBass / 1000f) * 650f).toInt().coerceIn(0, 650).toShort()
                bass.setStrength(b)
            }
            bassOk = true
        } catch (_: Throwable) {
            try { bassBoost?.release() } catch (_: Throwable) {}
            bassBoost = null
        }

        val activeList = listOfNotNull(
            if (dpOk) "DP10" else if (eqOk) "EQ" else null,
            if (virtOk) "360" else null,
            if (bassOk) "Bass" else null
        ).joinToString("+")

        statusMessage = if (activeList.isNotEmpty()) {
            "${displayName(currentMode)} [$activeList] Active"
        } else {
            "${displayName(currentMode)} Active (Turn off FiiO EQ/DVC)"
        }
    }

    private fun displayName(mode: String): String = when (mode) {
        "Sony360" -> "Sony 360 Reality Audio"
        "DTSX" -> "DTS:X Ultra Cinema"
        "Tube" -> "Analog Tube Preamp"
        "IMAX" -> "IMAX Sub-Bass Slam"
        else -> mode
    }

    private fun releaseAll() {
        try { dynamicsProcessing?.enabled = false } catch (_: Throwable) {}
        try { equalizer?.enabled = false } catch (_: Throwable) {}
        try { virtualizer?.enabled = false } catch (_: Throwable) {}
        try { bassBoost?.enabled = false } catch (_: Throwable) {}
        try { dynamicsProcessing?.release() } catch (_: Throwable) {}
        try { equalizer?.release() } catch (_: Throwable) {}
        try { virtualizer?.release() } catch (_: Throwable) {}
        try { bassBoost?.release() } catch (_: Throwable) {}
        dynamicsProcessing = null
        equalizer = null
        virtualizer = null
        bassBoost = null
    }

    override fun onDestroy() {
        keepAliveHandler.removeCallbacks(keepAliveRunnable)
        releaseAll()
        if (wakeLock?.isHeld == true) {
            try { wakeLock?.release() } catch (_: Throwable) {}
        }
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "JM21 360 Cinema DSP Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("${displayName(currentMode)} • JM21 Studio DSP")
            .setContentText("Android 13 10-Band 360 Spatial Engine active on FiiO JM21")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
