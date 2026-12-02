package com.questcast.app.streaming

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.questcast.app.protocol.CastProtocol
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-latency PCM_S16LE AudioTrack player for real-time audio sync.
 * Uses a bounded frame queue (max 6 frames ≈ 120ms) and drops oldest frames under congestion
 * so audio-video sync latency never drifts upward.
 * All AudioTrack lifecycle operations (create, pause, flush, write, stop, release) run strictly
 * on the dedicated playback thread to eliminate cross-thread use-after-release races.
 */
class AudioStreamPlayer(
    private val maxQueuedFrames: Int = MAX_QUEUED_FRAMES
) {
    private data class AudioChunk(
        val sampleRateHz: Int,
        val channels: Int,
        val pcmBytes: ByteArray
    )

    private val queueLock = Object()
    private val queue = ArrayDeque<AudioChunk>(maxQueuedFrames + 1)

    private val running = AtomicBoolean(true)
    private val muted = AtomicBoolean(false)
    private val muteStateDirty = AtomicBoolean(false)
    private val droppedFrames = AtomicInteger(0)

    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = 0
    private var currentChannels = 0

    private val playbackThread = Thread({ playbackLoop() }, "QuestCast-AudioPlayer").apply {
        isDaemon = true
        start()
    }

    fun isMuted(): Boolean = muted.get()

    fun setMuted(value: Boolean) {
        val prev = muted.getAndSet(value)
        synchronized(queueLock) {
            if (value) {
                queue.clear()
            }
            if (prev != value) {
                muteStateDirty.set(true)
            }
            queueLock.notifyAll()
        }
    }

    fun enqueuePcmFrame(sampleRateHz: Int, channels: Int, pcmBytes: ByteArray) {
        if (!running.get() || muted.get() || pcmBytes.isEmpty()) return
        val sr = sampleRateHz.coerceIn(8_000, 96_000)
        val ch = channels.coerceIn(1, 2)
        synchronized(queueLock) {
            if (!running.get() || muted.get()) return
            while (queue.size >= maxQueuedFrames) {
                queue.pollFirst()
                droppedFrames.incrementAndGet()
            }
            queue.addLast(AudioChunk(sr, ch, pcmBytes.copyOf()))
            queueLock.notifyAll()
        }
    }

    fun getQueuedFrameCount(): Int = synchronized(queueLock) { queue.size }

    fun consumeDroppedFrames(): Int = droppedFrames.getAndSet(0)

    fun release() {
        if (!running.compareAndSet(true, false)) return
        synchronized(queueLock) {
            queue.clear()
            queueLock.notifyAll()
        }
        try {
            playbackThread.interrupt()
        } catch (_: Exception) {
        }
        // Wait for the dedicated playback thread to stop & release AudioTrack cleanly in its finally block
        if (Thread.currentThread() !== playbackThread) {
            try {
                playbackThread.join(1_500L)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun playbackLoop() {
        try {
            while (running.get()) {
                applyPendingMuteStateOnPlaybackThread()

                val chunk = synchronized(queueLock) {
                    while (running.get() && !muteStateDirty.get() && (queue.isEmpty() || muted.get())) {
                        try {
                            queueLock.wait(250L)
                        } catch (_: InterruptedException) {
                            if (!running.get()) return
                        }
                    }
                    if (!running.get()) {
                        null
                    } else if (muteStateDirty.get() || muted.get()) {
                        null
                    } else {
                        queue.pollFirst()
                    }
                } ?: continue

                if (!running.get() || muted.get()) continue

                try {
                    val track = ensureTrack(chunk.sampleRateHz, chunk.channels) ?: continue
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                    track.write(chunk.pcmBytes, 0, chunk.pcmBytes.size, AudioTrack.WRITE_BLOCKING)
                } catch (e: Exception) {
                    Log.w(TAG, "AudioTrack write error: ${e.message}")
                    releaseTrackOnPlaybackThread()
                }
            }
        } finally {
            releaseTrackOnPlaybackThread()
        }
    }

    private fun applyPendingMuteStateOnPlaybackThread() {
        if (!muteStateDirty.compareAndSet(true, false)) return
        val track = audioTrack ?: return
        try {
            if (muted.get()) {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            } else {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureTrack(sampleRateHz: Int, channels: Int): AudioTrack? {
        if (audioTrack != null && currentSampleRate == sampleRateHz && currentChannels == channels) {
            return audioTrack
        }
        releaseTrackOnPlaybackThread()
        return try {
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CastProtocol.AUDIO_FRAME_BYTES * 2)

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(sampleRateHz)
                .setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val builder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            val track = builder.build()
            track.play()
            audioTrack = track
            currentSampleRate = sampleRateHz
            currentChannels = channels
            track
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize AudioTrack", e)
            null
        }
    }

    private fun releaseTrackOnPlaybackThread() {
        val track = audioTrack
        audioTrack = null
        currentSampleRate = 0
        currentChannels = 0
        if (track != null) {
            try {
                if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    track.stop()
                }
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "AudioStreamPlayer"
        const val MAX_QUEUED_FRAMES = 6
    }
}
