package com.fiio.jm21atmos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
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
        var customWidth = 750
        var customBass = 550
        var activeAudioSessionId = 0
    }

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var equalizer: Equalizer? = null
    private var virtualizer: Virtualizer? = null
    private var bassBoost: BassBoost? = null
    private var cinemaReverb: EnvironmentalReverb? = null
    private var boundSessionId = -1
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

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val sessionId = intent?.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) ?: 0
            when (intent?.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    if (sessionId > 0) {
                        activeAudioSessionId = sessionId
                        if (isRunning) applyJm21Dsp()
                    }
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    if (sessionId == activeAudioSessionId) {
                        activeAudioSessionId = 0
                        if (isRunning) applyJm21Dsp()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JM21CinemaDSP::DspWakeLock")

        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sessionReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(sessionReceiver, filter)
        }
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
        val targetSession = activeAudioSessionId
        if (boundSessionId != targetSession) {
            releaseAll()
            boundSessionId = targetSession
        }

        // Clean 10-band studio tuning: deep sub-bass punch, scooped boxiness (250-500Hz), crisp vocal & air clarity
        val bandCutoffs = floatArrayOf(32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        val bassTrim = ((customBass - 500) / 500f) * 5.0f

        val gains10 = when (currentMode) {
            "Sony360" -> floatArrayOf(4.2f + bassTrim, 3.0f + bassTrim, -0.4f, -2.8f, -1.4f, 0.6f, 2.4f, 3.8f, 4.8f, 5.4f)
            "DTSX"    -> floatArrayOf(5.6f + bassTrim, 4.2f + bassTrim, 0.2f, -2.6f, -1.2f, 0.5f, 2.2f, 3.6f, 4.4f, 4.8f)
            "Tube"    -> floatArrayOf(3.4f + bassTrim, 3.2f + bassTrim, 2.0f, 1.2f, 0.6f, 0.4f, -0.3f, -1.0f, -1.8f, -2.4f)
            "IMAX"    -> floatArrayOf(7.5f + bassTrim, 5.8f + bassTrim, 0.6f, -2.4f, -1.2f, 0.4f, 2.0f, 3.2f, 4.2f, 4.6f)
            else      -> floatArrayOf(4.2f + bassTrim, 3.0f + bassTrim, -0.4f, -2.8f, -1.4f, 0.6f, 2.4f, 3.8f, 4.8f, 5.4f)
        }

        if (tubeWarmthOn && currentMode != "Tube") {
            gains10[1] += 1.0f
            gains10[2] += 1.1f
            gains10[3] += 0.5f
            gains10[8] -= 0.6f
            gains10[9] -= 0.9f
        }

        var dpOk = false
        var eqOk = false
        var virtOk = false
        var bassOk = false
        var roomOk = false

        // 1. Android 13 Studio 10-Band DynamicsProcessing with -5.5 dB Clean Headroom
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
                    dynamicsProcessing = DynamicsProcessing(100, targetSession, config)
                }
                val dp = dynamicsProcessing!!
                if (!dp.enabled) dp.enabled = true

                // Headroom trim prevents limiter squashing so sub-bass and spatial peaks sound clean & punchy
                dp.setInputGainAllChannelsTo(-5.5f)

                val postEq = DynamicsProcessing.Eq(true, true, 10)
                for (i in 0 until 10) {
                    val band = DynamicsProcessing.EqBand(true, bandCutoffs[i], gains10[i].coerceIn(-12f, 12f))
                    postEq.setBand(i, band)
                }
                dp.setPostEqAllChannelsTo(postEq)

                // Transparent mastering limiter (fast attack, smooth 120ms release, -0.3 dB ceiling)
                val limiter = DynamicsProcessing.Limiter(
                    true, true, 0, 2.0f, 120.0f, 3.0f, -0.3f, 1.5f
                )
                dp.setLimiterAllChannelsTo(limiter)
                dpOk = true
            } catch (_: Throwable) {
                try { dynamicsProcessing?.release() } catch (_: Throwable) {}
                dynamicsProcessing = null
            }
        }

        // 2. Fallback 5-Band Equalizer if DynamicsProcessing isn't exposed
        if (!dpOk) {
            try {
                if (equalizer == null) equalizer = Equalizer(100, targetSession)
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

        // 3. Full-Range 360 Spatial Stage Virtualizer (0..1000)
        try {
            if (virtualizer == null) virtualizer = Virtualizer(100, targetSession)
            val virt = virtualizer!!
            if (!virt.enabled) virt.enabled = true
            if (virt.strengthSupported) {
                val w = customWidth.coerceIn(0, 1000).toShort()
                virt.setStrength(w)
            }
            virtOk = true
        } catch (_: Throwable) {
            try { virtualizer?.release() } catch (_: Throwable) {}
            virtualizer = null
        }

        // 4. Clean Cinema Early-Reflection Stage (Zero Muddy Tail)
        try {
            if (cinemaReverb == null) cinemaReverb = EnvironmentalReverb(100, targetSession)
            val rev = cinemaReverb!!
            val widthRatio = (customWidth.coerceIn(0, 1000) / 1000f)
            if (widthRatio > 0.05f) {
                rev.roomLevel = (-1600 + (widthRatio * 600f)).toInt().toShort() // -16 dB to -10 dB subtle air
                rev.roomHFLevel = -400 // Keep high-frequency air crisp
                rev.decayTime = 220 // Short 220ms studio/theater early reflection (no echo/mud)
                rev.decayHFRatio = 650
                rev.reflectionsLevel = (-1400 + (widthRatio * 500f)).toInt().toShort()
                rev.reflectionsDelay = 12 // 12ms psychoacoustic width delay
                rev.reverbLevel = -1800
                rev.reverbDelay = 18
                rev.diffusion = 850
                rev.density = 900
                if (!rev.enabled) rev.enabled = true
                roomOk = true
            } else {
                if (rev.enabled) rev.enabled = false
            }
        } catch (_: Throwable) {
            try { cinemaReverb?.release() } catch (_: Throwable) {}
            cinemaReverb = null
        }

        // 5. Tight Sub-Bass Harmonic Support
        try {
            if (bassBoost == null) bassBoost = BassBoost(100, targetSession)
            val bass = bassBoost!!
            if (!bass.enabled) bass.enabled = true
            if (bass.strengthSupported) {
                val b = ((customBass.coerceIn(0, 1000) / 1000f) * 800f).toInt().coerceIn(0, 800).toShort()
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
            if (roomOk) "Stage" else null,
            if (bassOk) "Sub" else null
        ).joinToString("+")

        val sessionTag = if (targetSession > 0) "S$targetSession" else "Global"
        statusMessage = if (activeList.isNotEmpty()) {
            "${displayName(currentMode)} [$activeList • $sessionTag]"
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
        try { cinemaReverb?.enabled = false } catch (_: Throwable) {}
        try { bassBoost?.enabled = false } catch (_: Throwable) {}

        try { dynamicsProcessing?.release() } catch (_: Throwable) {}
        try { equalizer?.release() } catch (_: Throwable) {}
        try { virtualizer?.release() } catch (_: Throwable) {}
        try { cinemaReverb?.release() } catch (_: Throwable) {}
        try { bassBoost?.release() } catch (_: Throwable) {}

        dynamicsProcessing = null
        equalizer = null
        virtualizer = null
        cinemaReverb = null
        bassBoost = null
        boundSessionId = -1
    }

    override fun onDestroy() {
        keepAliveHandler.removeCallbacks(keepAliveRunnable)
        try { unregisterReceiver(sessionReceiver) } catch (_: Throwable) {}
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
            this,
            0,
            Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("${displayName(currentMode)} • JM21 Studio DSP")
            .setContentText("Clean 10-Band 360 Cinema Engine active on FiiO JM21")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
