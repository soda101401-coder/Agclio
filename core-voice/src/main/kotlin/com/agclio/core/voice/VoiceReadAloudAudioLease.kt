package com.agclio.core.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.io.Closeable

internal interface VoiceAudioFocusPlatform {
    fun registerBecomingNoisy(onBecomingNoisy: () -> Unit): Closeable
    fun requestTransientSpeechFocus(onFocusLoss: () -> Unit): Closeable?
}

internal class AndroidVoiceAudioFocusPlatform(
    private val context: Context,
) : VoiceAudioFocusPlatform {
    private val appContext = context.applicationContext

    override fun registerBecomingNoisy(onBecomingNoisy: () -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    onBecomingNoisy()
                }
            }
        }
        appContext.registerReceiver(
            receiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            Context.RECEIVER_NOT_EXPORTED,
        )
        return Closeable {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    override fun requestTransientSpeechFocus(onFocusLoss: () -> Unit): Closeable? {
        val manager = appContext.getSystemService(AudioManager::class.java) ?: return null
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(
                { change -> if (change < 0) onFocusLoss() },
                Handler(Looper.getMainLooper()),
            )
            .build()
        val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) return null
        return Closeable {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
    }
}

/**
 * Playback-scoped audio lease for read-aloud: holds transient speech audio focus
 * and listens for [AudioManager.ACTION_AUDIO_BECOMING_NOISY] (Bluetooth / USB-C
 * headset disconnect) so playback stops instead of blasting through the speaker.
 */
internal class VoiceReadAloudAudioLease(
    private val platform: VoiceAudioFocusPlatform,
    private val onInterrupt: () -> Unit,
) : Closeable {
    private val lock = Any()
    private var noisyRegistration: Closeable? = null
    private var focusRegistration: Closeable? = null
    private var closed = false
    private var interrupted = false

    constructor(context: Context, onInterrupt: () -> Unit) : this(
        platform = AndroidVoiceAudioFocusPlatform(context),
        onInterrupt = onInterrupt,
    )

    /**
     * Registers the becoming-noisy guard and requests transient speech focus.
     * Returns false (and cleans up) if audio focus is denied.
     */
    fun acquire(): Boolean {
        val shouldFail = synchronized(lock) {
            if (closed) return false
            val noisy = runCatching {
                platform.registerBecomingNoisy { triggerInterrupt() }
            }.getOrNull()
            noisyRegistration = noisy
            val focus = runCatching {
                platform.requestTransientSpeechFocus { triggerInterrupt() }
            }.getOrNull()
            if (focus == null) {
                true
            } else {
                focusRegistration = focus
                false
            }
        }
        if (shouldFail) {
            close()
            return false
        }
        return true
    }

    private fun triggerInterrupt() {
        val shouldInvoke = synchronized(lock) {
            if (closed || interrupted) {
                false
            } else {
                interrupted = true
                true
            }
        }
        if (shouldInvoke) {
            onInterrupt()
        }
    }

    override fun close() {
        val toClose = synchronized(lock) {
            if (closed) return
            closed = true
            val pair = noisyRegistration to focusRegistration
            noisyRegistration = null
            focusRegistration = null
            pair
        }
        runCatching { toClose.first?.close() }
        runCatching { toClose.second?.close() }
    }
}
