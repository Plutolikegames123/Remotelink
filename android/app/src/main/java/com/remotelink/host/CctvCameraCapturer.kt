package com.remotelink.host

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import kotlin.math.abs

data class CctvCameraStatus(
    val facing: String,
    val torchOn: Boolean,
    val hasTorch: Boolean
)

class CctvCameraCapturer(
    private val context: Context,
    private val onStatusChanged: (CctvCameraStatus) -> Unit
) : VideoCapturer {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var targetSurface: Surface? = null

    private var captureWidth: Int = 960
    private var captureHeight: Int = 720
    private var captureFps: Int = 20

    @Volatile
    private var isCapturing = false

    @Volatile
    private var isListening = false

    @Volatile
    private var useFrontCamera = false

    @Volatile
    private var torchEnabled = false

    @Volatile
    private var currentHasTorch = false

    @Volatile
    private var currentCameraId: String? = null

    @Volatile
    private var sensorOrientation = 90

    @Volatile
    private var supportedFpsRange: Range<Int>? = null

    @Volatile
    private var supportedAfMode: Int = CameraMetadata.CONTROL_AF_MODE_OFF

    fun getCurrentStatus(): CctvCameraStatus {
        return CctvCameraStatus(
            facing = if (useFrontCamera) "front" else "back",
            torchOn = torchEnabled,
            hasTorch = currentHasTorch
        )
    }

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        captureWidth = width.coerceAtLeast(320)
        captureHeight = height.coerceAtLeast(240)
        captureFps = framerate.coerceIn(10, 30)

        if (cameraThread == null) {
            cameraThread = HandlerThread("RemoteLinkCctvCameraThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }

        isCapturing = true
        cameraHandler?.post {
            openCameraInternal()
        }
    }

    override fun stopCapture() {
        isCapturing = false
        torchEnabled = false
        val handler = cameraHandler
        if (handler != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            handler.post {
                closeCameraInternal()
                releaseSurfaceInternal()
                latch.countDown()
            }
            runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
        } else {
            closeCameraInternal()
            releaseSurfaceInternal()
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        captureWidth = width.coerceAtLeast(320)
        captureHeight = height.coerceAtLeast(240)
        captureFps = framerate.coerceIn(10, 30)
    }

    override fun dispose() {
        stopCapture()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        surfaceTextureHelper = null
        capturerObserver = null
    }

    override fun isScreencast(): Boolean = false

    fun switchCamera() {
        if (!isCapturing) return
        useFrontCamera = !useFrontCamera
        torchEnabled = false
        cameraHandler?.post {
            closeCameraInternal()
            runCatching { targetSurface?.release() }
            targetSurface = null
            openCameraInternal()
        }
    }

    fun setTorch(enabled: Boolean) {
        if (!isCapturing) return
        cameraHandler?.post {
            if (!currentHasTorch) {
                torchEnabled = false
                notifyStatus()
                return@post
            }
            val session = captureSession
            val builder = previewBuilder
            if (session != null && builder != null) {
                torchEnabled = enabled
                applyCaptureSettings(builder)
                runCatching {
                    session.setRepeatingRequest(builder.build(), null, cameraHandler)
                }.onFailure {
                    torchEnabled = false
                }
            } else {
                torchEnabled = enabled
            }
            notifyStatus()
        }
    }

    private fun findCameraId(preferFront: Boolean): String? {
        val targetFacing = if (preferFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = runCatching { cameraManager.cameraIdList }.getOrNull().orEmpty()
        val matched = ids.firstOrNull { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        }
        return matched ?: ids.firstOrNull()
    }

    private fun chooseBestSize(cameraId: String): Size {
        val fallback = Size(captureWidth, captureHeight)
        val chars = runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return fallback
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fallback
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return fallback

        val targetArea = captureWidth * captureHeight
        return sizes
            .filter { it.width <= 1280 && it.height <= 960 && it.width >= 320 && it.height >= 240 }
            .minByOrNull { abs(it.width * it.height - targetArea) }
            ?: sizes.minByOrNull { abs(it.width * it.height - targetArea) }
            ?: fallback
    }

    private fun computeDeviceDegrees(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display?.rotation }.getOrNull() ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.rotation
        }
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun computeFrameRotation(): Int {
        val deviceDeg = computeDeviceDegrees()
        return if (useFrontCamera) {
            (sensorOrientation + deviceDeg) % 360
        } else {
            (sensorOrientation - deviceDeg + 360) % 360
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        if (!isCapturing) return
        val helper = surfaceTextureHelper ?: return

        val selectedId = findCameraId(useFrontCamera) ?: return
        currentCameraId = selectedId

        val chars = runCatching { cameraManager.getCameraCharacteristics(selectedId) }.getOrNull()
        val actualFacing = chars?.get(CameraCharacteristics.LENS_FACING)
        useFrontCamera = (actualFacing == CameraCharacteristics.LENS_FACING_FRONT)
        currentHasTorch = !useFrontCamera &&
            (chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
        if (!currentHasTorch) {
            torchEnabled = false
        }
        sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        supportedAfMode = when {
            afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true ->
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            afModes?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true ->
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            afModes?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true ->
                CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> CameraMetadata.CONTROL_AF_MODE_OFF
        }

        val fpsRanges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        supportedFpsRange = fpsRanges
            ?.filter { it.upper <= 30 && it.upper >= 15 }
            ?.minWithOrNull(
                compareBy<Range<Int>> { abs(it.upper - captureFps) }
                    .thenBy { it.upper - it.lower }
            )
            ?: fpsRanges?.firstOrNull()

        val bestSize = chooseBestSize(selectedId)
        helper.setTextureSize(bestSize.width, bestSize.height)
        helper.setFrameRotation(computeFrameRotation())

        if (!isListening) {
            isListening = true
            helper.startListening { frame ->
                helper.setFrameRotation(computeFrameRotation())
                capturerObserver?.onFrameCaptured(frame)
            }
        }

        if (targetSurface == null) {
            targetSurface = Surface(helper.surfaceTexture)
        }

        runCatching {
            cameraManager.openCamera(selectedId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isCapturing) {
                        runCatching { device.close() }
                        return
                    }
                    cameraDevice = device
                    createCaptureSession(device)
                }

                override fun onDisconnected(device: CameraDevice) {
                    runCatching { device.close() }
                    if (cameraDevice === device) {
                        cameraDevice = null
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    runCatching { device.close() }
                    if (cameraDevice === device) {
                        cameraDevice = null
                    }
                }
            }, cameraHandler)
        }
        notifyStatus()
    }

    private fun createCaptureSession(device: CameraDevice) {
        val surface = targetSurface ?: return
        val builder = runCatching {
            device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
            }
        }.getOrNull() ?: return

        previewBuilder = builder
        applyCaptureSettings(builder)

        @Suppress("DEPRECATION")
        runCatching {
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!isCapturing || cameraDevice !== device) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        }
                        capturerObserver?.onCapturerStarted(true)
                        notifyStatus()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        capturerObserver?.onCapturerStarted(false)
                    }
                },
                cameraHandler
            )
        }
    }

    private fun applyCaptureSettings(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, supportedAfMode)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        supportedFpsRange?.let { fpsRange ->
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (torchEnabled && currentHasTorch) {
                CameraMetadata.FLASH_MODE_TORCH
            } else {
                CameraMetadata.FLASH_MODE_OFF
            }
        )
    }

    private fun closeCameraInternal() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        previewBuilder = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
    }

    private fun releaseSurfaceInternal() {
        if (isListening) {
            runCatching { surfaceTextureHelper?.stopListening() }
            isListening = false
        }
        runCatching { targetSurface?.release() }
        targetSurface = null
        capturerObserver?.onCapturerStopped()
    }

    private fun notifyStatus() {
        onStatusChanged(getCurrentStatus())
    }
}
