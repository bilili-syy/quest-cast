package com.questcast.app.streaming

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.questcast.app.protocol.CastProtocol
import com.questcast.app.protocol.ControlInputPayload
import com.questcast.app.protocol.CoordinateMapper
import com.questcast.app.protocol.H264NalParser
import com.questcast.app.protocol.MediaFrame
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot

class VideoDecoderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    private data class PendingFrame(
        val payload: ByteArray,
        val timestampUs: Long,
        val isKeyframe: Boolean
    )

    private val surfaceView: SurfaceView = SurfaceView(context)
    private val jpegImageView: ImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decoderLock = Any()
    private val droppedVideoFrames = AtomicInteger(0)

    private var decoderThread: HandlerThread? = null
    private var decoderHandler: Handler? = null

    @Volatile
    private var surfaceReady: Surface? = null
    private var decoder: MediaCodec? = null
    private var decoderConfigured = false
    private var configuredWidth = 0
    private var configuredHeight = 0

    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null

    private val availableInputIndices = ArrayDeque<Int>(8)
    private val pendingInputFrames = ArrayDeque<PendingFrame>(MAX_PENDING_INPUT_FRAMES)
    @Volatile
    private var waitingForIDR = true

    @Volatile
    var videoWidth: Int = 1280
        private set

    @Volatile
    var videoHeight: Int = 720
        private set

    @Volatile
    var touchControlEnabled: Boolean = true

    @Volatile
    var onControlInput: ((ControlInputPayload) -> Unit)? = null

    @Volatile
    var onVideoStats: ((width: Int, height: Int, codec: Byte) -> Unit)? = null

    @Volatile
    var onKeyframeNeeded: (() -> Unit)? = null

    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    init {
        setBackgroundColor(Color.BLACK)
        addView(
            surfaceView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        addView(
            jpegImageView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        surfaceView.holder.addCallback(this)
    }

    private fun ensureDecoderHandlerLocked(): Handler {
        val existing = decoderHandler
        if (existing != null && decoderThread?.isAlive == true) return existing
        val thread = HandlerThread("QuestCast-H264-Decoder").apply { start() }
        decoderThread = thread
        val handler = Handler(thread.looper)
        decoderHandler = handler
        return handler
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(decoderLock) {
            surfaceReady = holder.surface
            if (cachedSps != null || cachedPps != null) {
                configureH264DecoderLocked(videoWidth, videoHeight, cachedSps, cachedPps)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(decoderLock) {
            surfaceReady = holder.surface
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(decoderLock) {
            surfaceReady = null
            releaseDecoderLocked()
        }
    }

    fun submitFrame(frame: MediaFrame) {
        if (frame.header.frameType != CastProtocol.FRAME_TYPE_VIDEO) return
        val w = frame.header.width.coerceAtLeast(16)
        val h = frame.header.height.coerceAtLeast(16)
        val sizeChanged = (w != videoWidth || h != videoHeight)
        videoWidth = w
        videoHeight = h

        onVideoStats?.invoke(w, h, frame.header.codec)

        when (frame.header.codec) {
            CastProtocol.CODEC_H264 -> handleH264Frame(frame, sizeChanged)
            CastProtocol.CODEC_JPEG -> handleJpegFrame(frame)
        }
    }

    fun consumeDroppedFrames(): Int = droppedVideoFrames.getAndSet(0)

    /**
     * Immediately clears the displayed frame and tears down the active MediaCodec off the UI
     * thread so ending a remote cast never freezes on the last frame or blocks UI interactions.
     */
    fun clearStream() {
        val codecToRelease: MediaCodec?
        synchronized(decoderLock) {
            decoderConfigured = false
            configuredWidth = 0
            configuredHeight = 0
            availableInputIndices.clear()
            pendingInputFrames.clear()
            waitingForIDR = true
            cachedSps = null
            cachedPps = null
            codecToRelease = decoder
            decoder = null
        }
        if (codecToRelease != null) {
            val h = decoderHandler
            if (h != null && decoderThread?.isAlive == true) {
                h.post { releaseCodecSafely(codecToRelease) }
            } else {
                Thread({ releaseCodecSafely(codecToRelease) }, "QuestCast-Codec-Release").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        mainHandler.post {
            jpegImageView.setImageDrawable(null)
            jpegImageView.visibility = View.GONE
            surfaceView.visibility = View.INVISIBLE
        }
    }

    private fun releaseCodecSafely(codec: MediaCodec) {
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
    }

    fun release() {
        val threadToQuit: HandlerThread?
        val codecToRelease: MediaCodec?
        synchronized(decoderLock) {
            decoderConfigured = false
            configuredWidth = 0
            configuredHeight = 0
            availableInputIndices.clear()
            pendingInputFrames.clear()
            waitingForIDR = true
            cachedSps = null
            cachedPps = null
            codecToRelease = decoder
            decoder = null
            threadToQuit = decoderThread
            decoderThread = null
            decoderHandler = null
        }
        if (codecToRelease != null) {
            Thread({ releaseCodecSafely(codecToRelease) }, "QuestCast-Codec-Release").apply {
                isDaemon = true
                start()
            }
        }
        try {
            threadToQuit?.quitSafely()
        } catch (_: Exception) {
        }
    }

    private fun handleH264Frame(frame: MediaFrame, sizeChanged: Boolean) {
        mainHandler.post {
            if (jpegImageView.visibility != View.GONE) {
                jpegImageView.visibility = View.GONE
            }
            if (surfaceView.visibility != View.VISIBLE) {
                surfaceView.visibility = View.VISIBLE
            }
            if (sizeChanged) {
                adjustSurfaceAspectRatio(videoWidth, videoHeight)
            }
        }

        val parsed = H264NalParser.parseFrame(frame.payload)
        val isIdr = frame.header.isKeyframe || parsed.hasIdr
        var requestKeyframe = false

        synchronized(decoderLock) {
            val incomingSps = parsed.sps
            val incomingPps = parsed.pps
            val configChanged = H264NalParser.configChanged(cachedSps, cachedPps, incomingSps, incomingPps)
            if (incomingSps != null) cachedSps = incomingSps
            if (incomingPps != null) cachedPps = incomingPps

            val dimsChanged = decoderConfigured && (configuredWidth != videoWidth || configuredHeight != videoHeight)

            // Pure codec config packet (no IDR slice)
            if (frame.header.isCodecConfig && !isIdr) {
                if (!decoderConfigured || configChanged || dimsChanged) {
                    configureH264DecoderLocked(videoWidth, videoHeight, cachedSps, cachedPps)
                }
                return
            }

            // Only recreate MediaCodec when unconfigured OR SPS/PPS/dimensions actually changed
            if (!decoderConfigured || configChanged || dimsChanged) {
                if (cachedSps != null || isIdr) {
                    configureH264DecoderLocked(videoWidth, videoHeight, cachedSps, cachedPps)
                } else {
                    waitingForIDR = true
                    return
                }
            }

            if (!decoderConfigured || decoder == null) {
                return
            }

            // Wait-for-IDR gate prevents green/corrupted artifacts after drops or decoder resets
            if (waitingForIDR) {
                if (!isIdr) {
                    droppedVideoFrames.incrementAndGet()
                    return
                }
                waitingForIDR = false
            }

            // Bounded input queue backpressure
            if (pendingInputFrames.size >= MAX_PENDING_INPUT_FRAMES) {
                val dropped = pendingInputFrames.size
                pendingInputFrames.clear()
                droppedVideoFrames.addAndGet(dropped)
                if (!isIdr) {
                    droppedVideoFrames.incrementAndGet()
                    waitingForIDR = true
                    requestKeyframe = true
                } else {
                    pendingInputFrames.addLast(PendingFrame(frame.payload, frame.header.timestampUs, true))
                }
            } else {
                pendingInputFrames.addLast(PendingFrame(frame.payload, frame.header.timestampUs, isIdr))
            }

            if (!requestKeyframe) {
                feedDecoderLocked()
            }
        }

        if (requestKeyframe) {
            onKeyframeNeeded?.invoke()
        }
    }

    private fun configureH264DecoderLocked(width: Int, height: Int, sps: ByteArray?, pps: ByteArray?) {
        val surface = surfaceReady ?: return
        releaseDecoderLocked()
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (sps != null && sps.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            }
            if (pps != null && pps.isNotEmpty()) {
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            }

            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val callbackHandler = ensureDecoderHandlerLocked()
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    synchronized(decoderLock) {
                        if (mc !== decoder || !decoderConfigured) return
                        availableInputIndices.addLast(index)
                        feedDecoderLocked()
                    }
                }

                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    synchronized(decoderLock) {
                        if (mc !== decoder || !decoderConfigured) return
                        try {
                            mc.releaseOutputBuffer(index, true)
                        } catch (_: Exception) {
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "Async H.264 decoder error: ${e.diagnosticInfo}")
                    val notifyKeyframe: Boolean
                    synchronized(decoderLock) {
                        if (mc !== decoder) return
                        waitingForIDR = true
                        releaseDecoderLocked()
                        notifyKeyframe = true
                    }
                    if (notifyKeyframe) {
                        onKeyframeNeeded?.invoke()
                    }
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    Log.d(TAG, "H.264 decoder output format changed: $format")
                }
            }, callbackHandler)

            codec.configure(format, surface, null, 0)
            codec.start()
            decoder = codec
            decoderConfigured = true
            configuredWidth = width
            configuredHeight = height
            waitingForIDR = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure async H.264 decoder", e)
            releaseDecoderLocked()
        }
    }

    private fun feedDecoderLocked() {
        val codec = decoder ?: return
        if (!decoderConfigured) return
        while (availableInputIndices.isNotEmpty() && pendingInputFrames.isNotEmpty()) {
            val inputIndex = availableInputIndices.pollFirst() ?: break
            val item = pendingInputFrames.pollFirst() ?: break
            try {
                val inputBuf = codec.getInputBuffer(inputIndex)
                if (inputBuf == null || inputBuf.capacity() < item.payload.size) {
                    codec.queueInputBuffer(inputIndex, 0, 0, item.timestampUs, 0)
                    droppedVideoFrames.incrementAndGet()
                    waitingForIDR = true
                    pendingInputFrames.clear()
                    break
                }
                inputBuf.clear()
                inputBuf.put(item.payload)
                val flags = if (item.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                codec.queueInputBuffer(inputIndex, 0, item.payload.size, item.timestampUs, flags)
            } catch (e: Exception) {
                Log.w(TAG, "Async H.264 queueInputBuffer error, resetting decoder: ${e.message}")
                waitingForIDR = true
                releaseDecoderLocked()
                break
            }
        }
    }

    private fun releaseDecoderLocked() {
        decoderConfigured = false
        configuredWidth = 0
        configuredHeight = 0
        availableInputIndices.clear()
        pendingInputFrames.clear()
        waitingForIDR = true
        val codec = decoder
        decoder = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleJpegFrame(frame: MediaFrame) {
        val bitmap = try {
            BitmapFactory.decodeByteArray(frame.payload, 0, frame.payload.size)
        } catch (_: Exception) {
            null
        } ?: return

        mainHandler.post {
            if (surfaceView.visibility != View.GONE) {
                surfaceView.visibility = View.GONE
            }
            if (jpegImageView.visibility != View.VISIBLE) {
                jpegImageView.visibility = View.VISIBLE
            }
            jpegImageView.setImageBitmap(bitmap)
        }
    }

    private fun adjustSurfaceAspectRatio(vidW: Int, vidH: Int) {
        val containerW = width.toFloat()
        val containerH = height.toFloat()
        if (containerW <= 0f || containerH <= 0f || vidW <= 0 || vidH <= 0) return

        val fit = CoordinateMapper.computeFitRect(containerW, containerH, vidW, vidH)
        val lp = surfaceView.layoutParams as? LayoutParams ?: return
        val newW = fit.width.toInt().coerceAtLeast(1)
        val newH = fit.height.toInt().coerceAtLeast(1)
        if (lp.width != newW || lp.height != newH) {
            lp.width = newW
            lp.height = newH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { adjustSurfaceAspectRatio(videoWidth, videoHeight) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!touchControlEnabled || onControlInput == null) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTimeMs = event.eventTime
                return true
            }

            MotionEvent.ACTION_UP -> {
                val upX = event.x
                val upY = event.y
                val elapsedMs = (event.eventTime - downTimeMs).coerceAtLeast(30L)
                val distPx = hypot((upX - downX).toDouble(), (upY - downY).toDouble())

                val p1 = CoordinateMapper.viewToNormalized(
                    downX, downY, width.toFloat(), height.toFloat(), videoWidth, videoHeight
                )
                val p2 = CoordinateMapper.viewToNormalized(
                    upX, upY, width.toFloat(), height.toFloat(), videoWidth, videoHeight
                )

                val payload = when {
                    distPx >= SWIPE_THRESHOLD_PX -> ControlInputPayload(
                        action = CastProtocol.ControlAction.SWIPE,
                        nx = p1.nx,
                        ny = p1.ny,
                        nx2 = p2.nx,
                        ny2 = p2.ny,
                        durationMs = elapsedMs.coerceIn(80L, 1200L)
                    )
                    elapsedMs >= LONG_PRESS_THRESHOLD_MS -> ControlInputPayload(
                        action = CastProtocol.ControlAction.LONG_PRESS,
                        nx = p1.nx,
                        ny = p1.ny,
                        durationMs = elapsedMs.coerceIn(500L, 2000L)
                    )
                    else -> ControlInputPayload(
                        action = CastProtocol.ControlAction.TAP,
                        nx = p1.nx,
                        ny = p1.ny,
                        durationMs = 50L
                    )
                }
                onControlInput?.invoke(payload)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val TAG = "VideoDecoderView"
        private const val MAX_PENDING_INPUT_FRAMES = 6
        private const val SWIPE_THRESHOLD_PX = 28.0
        private const val LONG_PRESS_THRESHOLD_MS = 450L
    }
}
