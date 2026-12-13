package com.remotelink.host

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

class WebRtcHostManager(
    private val context: Context,
    private val onOfferCreated: (connectionToken: String, sdp: String, resolution: String) -> Unit,
    private val onLocalIceCandidate: (connectionToken: String, IceCandidate) -> Unit,
    private val onIceStateChanged: (connectionToken: String, PeerConnection.IceConnectionState) -> Unit,
    private val onProjectionRevoked: () -> Unit
) {

    // Persistent MediaProjection capture objects (kept alive while Host stays Active/Standby)
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var captureWidth: Int = 720
    private var captureHeight: Int = 1280

    // Per-session WebRTC connection objects (safely recreated on trusted reconnects)
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var activeConnectionToken: String? = null
    private var remoteDescriptionSet = false
    private val pendingRemoteIce = mutableListOf<IceCandidate>()

    fun hasActiveCapture(): Boolean = factory != null && videoTrack != null

    private suspend fun fetchIceServers(): List<PeerConnection.IceServer> = withContext(Dispatchers.IO) {
        val servers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
        )

        runCatching {
            val conn = (URL(BuildConfig.ICE_CONFIG_ENDPOINT).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val arr = json.optJSONArray("iceServers")
                if (arr != null) {
                    val parsed = mutableListOf<PeerConnection.IceServer>()
                    for (i in 0 until arr.length()) {
                        val entry = arr.getJSONObject(i)
                        val urlsField = entry.opt("urls")
                        val urlList = mutableListOf<String>()
                        if (urlsField is org.json.JSONArray) {
                            for (j in 0 until urlsField.length()) {
                                urlList.add(urlsField.getString(j))
                            }
                        } else if (urlsField is String) {
                            urlList.add(urlsField)
                        }
                        if (urlList.isEmpty()) continue
                        val builder = PeerConnection.IceServer.builder(urlList)
                        val user = entry.optString("username", "")
                        val cred = entry.optString("credential", "")
                        if (user.isNotEmpty() && cred.isNotEmpty()) {
                            builder.setUsername(user)
                            builder.setPassword(cred)
                        }
                        parsed.add(builder.createIceServer())
                    }
                    if (parsed.isNotEmpty()) return@withContext parsed
                }
            }
        }

        return@withContext servers
    }

    private fun computeCaptureResolution(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            rawW = b.width()
            rawH = b.height()
        } else {
            @Suppress("DEPRECATION")
            val m = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            rawW = m.widthPixels
            rawH = m.heightPixels
        }

        val maxLongSide = 960f
        val longSide = maxOf(rawW, rawH).toFloat().coerceAtLeast(1f)
        val scale = if (longSide > maxLongSide) maxLongSide / longSide else 1f
        val targetW = (((rawW * scale).roundToInt() / 2) * 2).coerceAtLeast(360)
        val targetH = (((rawH * scale).roundToInt() / 2) * 2).coerceAtLeast(360)
        return Pair(targetW, targetH)
    }

    private fun ensureCapturePipeline(mediaProjectionResultData: Intent) {
        if (hasActiveCapture()) return

        val initOptions = PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val egl = EglBase.create()
        eglBase = egl

        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)

        val pcf = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcf

        val capturer = ScreenCapturerAndroid(
            mediaProjectionResultData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onProjectionRevoked()
                }
            }
        )
        videoCapturer = capturer

        val sth = SurfaceTextureHelper.create("RemoteLinkCaptureThread", egl.eglBaseContext)
        surfaceTextureHelper = sth

        val source = pcf.createVideoSource(capturer.isScreencast)
        videoSource = source
        capturer.initialize(sth, context, source.capturerObserver)

        val (capW, capH) = computeCaptureResolution()
        captureWidth = capW
        captureHeight = capH
        capturer.startCapture(capW, capH, 24)

        val track = pcf.createVideoTrack("remotelink_screen_video", source)
        track.setEnabled(true)
        videoTrack = track
    }

    suspend fun startSession(connectionToken: String, mediaProjectionResultData: Intent?) {
        closePeerConnectionOnly()

        if (!hasActiveCapture()) {
            val intentData = mediaProjectionResultData
                ?: throw IllegalStateException("Screen capture permission is required.")
            ensureCapturePipeline(intentData)
        }

        val pcf = factory ?: throw IllegalStateException("Capture factory unavailable")
        val track = videoTrack ?: throw IllegalStateException("Video track unavailable")
        track.setEnabled(true)

        val iceServers = fetchIceServers()
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceCandidatePoolSize = 4
        }

        activeConnectionToken = connectionToken

        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                if (activeConnectionToken == connectionToken) {
                    onLocalIceCandidate(connectionToken, candidate)
                }
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                if (activeConnectionToken != connectionToken) return
                onIceStateChanged(connectionToken, newState)
                if (newState == PeerConnection.IceConnectionState.DISCONNECTED) {
                    restartIceOffer(connectionToken)
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        }) ?: throw IllegalStateException("Failed to create PeerConnection")

        peerConnection = pc

        val sender: RtpSender? = pc.addTrack(track, listOf("remotelink_stream"))
        sender?.let { rtpSender ->
            val params = rtpSender.parameters
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            for (enc in params.encodings) {
                enc.maxBitrateBps = 1_800_000
                enc.minBitrateBps = 30_000
                enc.maxFramerate = 24
            }
            rtpSender.parameters = params
        }

        val dcInit = DataChannel.Init().apply { ordered = true }
        val dc = pc.createDataChannel("remotelink-control", dcInit)
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val msg = String(bytes, Charsets.UTF_8)
                RemoteControlAccessibilityService.instance?.handleCommandJson(msg)
            }
        })

        createAndSendOffer(pc, connectionToken, "${captureWidth}x${captureHeight}", iceRestart = false)
    }

    private fun restartIceOffer(connectionToken: String) {
        val pc = peerConnection ?: return
        if (activeConnectionToken != connectionToken) return
        createAndSendOffer(pc, connectionToken, "${captureWidth}x${captureHeight}", iceRestart = true)
    }

    private fun createAndSendOffer(
        pc: PeerConnection,
        connectionToken: String,
        resolution: String,
        iceRestart: Boolean
    ) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        if (activeConnectionToken == connectionToken) {
                            onOfferCreated(connectionToken, sdp.description, resolution)
                        }
                    }
                    override fun onCreateFailure(err: String?) {}
                    override fun onSetFailure(err: String?) {}
                }, sdp)
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {}
        }, constraints)
    }

    fun applyRemoteAnswer(answerSdp: String) {
        val pc = peerConnection ?: return
        val sdp = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                remoteDescriptionSet = true
                synchronized(pendingRemoteIce) {
                    pendingRemoteIce.forEach { pc.addIceCandidate(it) }
                    pendingRemoteIce.clear()
                }
            }
            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {}
        }, sdp)
    }

    fun addRemoteIceCandidate(cand: RemoteIceCandidate) {
        val ice = IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.candidate)
        val pc = peerConnection
        if (pc != null && remoteDescriptionSet) {
            pc.addIceCandidate(ice)
        } else {
            synchronized(pendingRemoteIce) {
                pendingRemoteIce.add(ice)
            }
        }
    }

    fun closePeerConnectionOnly() {
        activeConnectionToken = null
        remoteDescriptionSet = false
        synchronized(pendingRemoteIce) {
            pendingRemoteIce.clear()
        }
        runCatching { videoTrack?.setEnabled(false) }
        runCatching { dataChannel?.unregisterObserver() }
        runCatching { dataChannel?.close() }
        dataChannel = null
        runCatching { peerConnection?.close() }
        peerConnection = null
    }

    fun stop() {
        closePeerConnectionOnly()
        runCatching { videoCapturer?.stopCapture() }
        runCatching { videoCapturer?.dispose() }
        videoCapturer = null
        runCatching { videoTrack?.dispose() }
        videoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { eglBase?.release() }
        eglBase = null
    }
}
