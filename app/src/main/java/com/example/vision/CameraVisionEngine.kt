package com.example.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.TextureView
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Android Camera2 + On-Device FaceDetector + Full/Half-Body Motion Tracker.
 *
 * - Zero external ML Kit / uncached CameraX dependency needed.
 * - Live front/rear camera feed to optional TextureView HUD preview.
 * - Real on-device face detection (count, reticle, eye distance/proximity).
 * - Real Y-plane zone motion detection (wave, lean-in, nod, full/half-body movement, return).
 * - Keeps latest compressed JPEG frame in Base64 so Gemini Multimodal Vision literally sees the user.
 */
class CameraVisionEngine(context: Context) {

    private val appContext = context.applicationContext
    private val cameraManager by lazy {
        appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    }
    private val analyzer = BodyMotionAnalyzer(GRID_W, GRID_H)
    private val isProcessingFrame = AtomicBoolean(false)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewTextureView: TextureView? = null
    private var previewSurface: Surface? = null

    @Volatile
    private var isFrontCamera = true
    @Volatile
    private var isRunning = false
    @Volatile
    private var sensorOrientation = 270
    @Volatile
    private var lastFrameAnalyzedMs = 0L
    @Volatile
    private var lastFaceDetectMs = 0L
    @Volatile
    private var lastJpegEncodeMs = 0L
    @Volatile
    private var cachedFaceCount = 0
    @Volatile
    private var cachedFaceRect: NormalizedFaceRect? = null
    @Volatile
    private var cachedEyeDistNorm = 0f

    private val _visionState = MutableStateFlow(VisionSnapshotState())
    val visionState: StateFlow<VisionSnapshotState> = _visionState.asStateFlow()

    private val _latestJpegBase64 = MutableStateFlow<String?>(null)
    val latestJpegBase64: StateFlow<String?> = _latestJpegBase64.asStateFlow()

    private val _reactionEvents = MutableSharedFlow<VisionReactionEvent>(extraBufferCapacity = 4)
    val reactionEvents: SharedFlow<VisionReactionEvent> = _reactionEvents.asSharedFlow()

    companion object {
        private const val TAG = "CameraVisionEngine"
        private const val ANALYSIS_WIDTH = 320
        private const val ANALYSIS_HEIGHT = 240
        private const val GRID_W = 64
        private const val GRID_H = 48
        private const val FRAME_INTERVAL_MS = 140L
        private const val FACE_DETECT_INTERVAL_MS = 380L
        private const val JPEG_CACHE_INTERVAL_MS = 650L
    }

    fun hasCameraPermission(): Boolean {
        return try {
            appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    fun attachPreviewTextureView(textureView: TextureView?) {
        if (previewTextureView === textureView) return
        previewTextureView = textureView
        if (textureView == null) {
            previewSurface?.release()
            previewSurface = null
            if (isRunning) rebuildCaptureSession()
            return
        }
        if (textureView.isAvailable) {
            if (isRunning) rebuildCaptureSession()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (isRunning) rebuildCaptureSession()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    previewSurface?.release()
                    previewSurface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    fun start(frontCamera: Boolean = isFrontCamera) {
        if (!hasCameraPermission()) {
            _visionState.value = VisionSnapshotState(
                isActive = false,
                isFrontCamera = frontCamera,
                statusMessage = "Camera permission required",
                errorMessage = "Camera permission enable karein taaki MYRAA aapka face aur motion dekh sake."
            )
            return
        }
        if (isRunning && isFrontCamera == frontCamera && cameraDevice != null) {
            return
        }
        stopInternal(resetState = false)
        isFrontCamera = frontCamera
        isRunning = true
        analyzer.reset()
        cachedFaceCount = 0
        cachedFaceRect = null
        cachedEyeDistNorm = 0f

        _visionState.value = VisionSnapshotState(
            isActive = true,
            isFrontCamera = frontCamera,
            statusMessage = "Starting ${if (frontCamera) "front" else "rear"} camera vision...",
            updatedAtMs = System.currentTimeMillis()
        )

        ensureCameraThread()
        openCamera()
    }

    fun flipCamera() {
        val nextFront = !isFrontCamera
        if (isRunning) {
            start(frontCamera = nextFront)
        } else {
            isFrontCamera = nextFront
            _visionState.value = _visionState.value.copy(isFrontCamera = nextFront)
        }
    }

    fun stop() {
        stopInternal(resetState = true)
    }

    private fun stopInternal(resetState: Boolean) {
        isRunning = false
        try {
            captureSession?.close()
        } catch (_: Exception) {}
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {}
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {}
        previewSurface = null

        try {
            cameraThread?.quitSafely()
        } catch (_: Exception) {}
        cameraThread = null
        cameraHandler = null

        _latestJpegBase64.value = null
        if (resetState) {
            analyzer.reset()
            _visionState.value = VisionSnapshotState(
                isActive = false,
                isFrontCamera = isFrontCamera,
                statusMessage = "Vision OFF"
            )
        }
    }

    private fun ensureCameraThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("MyraaVisionCameraThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
    }

    private fun selectCameraId(manager: CameraManager): String? {
        val desiredFacing = if (isFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        var fallbackId: String? = null
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (fallbackId == null) fallbackId = id
            if (facing == desiredFacing) {
                sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (isFrontCamera) 270 else 90
                return id
            }
        }
        fallbackId?.let { id ->
            val chars = manager.getCameraCharacteristics(id)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }
        return fallbackId
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val manager = cameraManager ?: run {
            _visionState.value = _visionState.value.copy(
                isActive = false,
                errorMessage = "Camera service unavailable",
                statusMessage = "Unavailable"
            )
            return
        }
        val cameraId = try {
            selectCameraId(manager)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query cameras", e)
            null
        }
        if (cameraId == null) {
            isRunning = false
            _visionState.value = _visionState.value.copy(
                isActive = false,
                errorMessage = "No camera found on this device",
                statusMessage = "No Camera"
            )
            return
        }

        val reader = ImageReader.newInstance(
            ANALYSIS_WIDTH,
            ANALYSIS_HEIGHT,
            ImageFormat.YUV_420_888,
            2
        ).apply {
            setOnImageAvailableListener({ ir ->
                val img = try {
                    ir.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener
                processIncomingImage(img)
            }, cameraHandler)
        }
        imageReader = reader

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isRunning) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    rebuildCaptureSession()
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    isRunning = false
                    _visionState.value = _visionState.value.copy(
                        isActive = false,
                        statusMessage = "Camera disconnected"
                    )
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    isRunning = false
                    _visionState.value = _visionState.value.copy(
                        isActive = false,
                        errorMessage = "Camera error ($error). Close other camera apps and retry.",
                        statusMessage = "Camera Error"
                    )
                }
            }, cameraHandler)
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed", e)
            isRunning = false
            _visionState.value = _visionState.value.copy(
                isActive = false,
                errorMessage = "Unable to open camera: ${e.localizedMessage ?: "Busy"}",
                statusMessage = "Camera Busy"
            )
        }
    }

    private fun rebuildCaptureSession() {
        val device = cameraDevice ?: return
        val readerSurface = imageReader?.surface ?: return
        val handler = cameraHandler ?: return

        val targets = mutableListOf<Surface>(readerSurface)
        val tv = previewTextureView
        if (tv != null && tv.isAvailable && tv.surfaceTexture != null) {
            previewSurface?.release()
            val st = tv.surfaceTexture!!.apply {
                setDefaultBufferSize(ANALYSIS_WIDTH, ANALYSIS_HEIGHT)
            }
            previewSurface = Surface(st)
            targets.add(previewSurface!!)
        }

        try {
            captureSession?.close()
        } catch (_: Exception) {}

        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!isRunning || cameraDevice !== device) {
                        session.close()
                        return
                    }
                    captureSession = session
                    try {
                        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            targets.forEach { addTarget(it) }
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        session.setRepeatingRequest(reqBuilder.build(), null, handler)
                        _visionState.value = _visionState.value.copy(
                            isActive = true,
                            errorMessage = null,
                            statusMessage = "Live Vision Active • Watching Face & Motion"
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to start repeating preview request", e)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    _visionState.value = _visionState.value.copy(
                        errorMessage = "Camera session configuration failed",
                        statusMessage = "Config Failed"
                    )
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "createCaptureSession failed", e)
        }
    }

    private fun computeUprightRotationDegrees(): Int {
        val displayRotation = try {
            val dm = appContext.getSystemService(DisplayManager::class.java)
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (isFrontCamera) {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    private fun processIncomingImage(image: Image) {
        try {
            val now = System.currentTimeMillis()
            if (!isRunning || (now - lastFrameAnalyzedMs) < FRAME_INTERVAL_MS || !isProcessingFrame.compareAndSet(false, true)) {
                return
            }
            lastFrameAnalyzedMs = now

            val rotationDeg = computeUprightRotationDegrees()
            val yPlane = image.planes[0]
            val lumaGrid = extractRotatedLumaGrid(
                yBuffer = yPlane.buffer,
                width = image.width,
                height = image.height,
                rowStride = yPlane.rowStride,
                pixelStride = yPlane.pixelStride,
                rotationDeg = rotationDeg,
                mirrorX = isFrontCamera
            )

            // Periodically encode upright JPEG snapshot & run on-device FaceDetector
            val needFaceDetect = (now - lastFaceDetectMs) >= FACE_DETECT_INTERVAL_MS
            val needJpeg = (now - lastJpegEncodeMs) >= JPEG_CACHE_INTERVAL_MS || _latestJpegBase64.value == null
            var freshJpegB64: String? = _latestJpegBase64.value

            if (needFaceDetect || needJpeg) {
                val nv21 = yuv420888ToNv21(image)
                if (nv21 != null) {
                    val yuvImg = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
                    val baos = ByteArrayOutputStream()
                    yuvImg.compressToJpeg(Rect(0, 0, image.width, image.height), 72, baos)
                    val rawJpeg = baos.toByteArray()
                    val decoded = android.graphics.BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size)
                    if (decoded != null) {
                        val matrix = Matrix().apply {
                            postRotate(rotationDeg.toFloat())
                            if (isFrontCamera) {
                                postScale(-1f, 1f)
                            }
                        }
                        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                        if (upright !== decoded) decoded.recycle()

                        if (needFaceDetect) {
                            lastFaceDetectMs = now
                            runOnDeviceFaceDetect(upright)
                        }
                        if (needJpeg) {
                            lastJpegEncodeMs = now
                            val outJpeg = ByteArrayOutputStream()
                            upright.compress(Bitmap.CompressFormat.JPEG, 68, outJpeg)
                            freshJpegB64 = Base64.encodeToString(outJpeg.toByteArray(), Base64.NO_WRAP)
                            _latestJpegBase64.value = freshJpegB64
                        }
                        upright.recycle()
                    }
                }
            }

            val output = analyzer.analyzeFrame(
                lumaGrid = lumaGrid,
                faceDetected = cachedFaceCount > 0,
                eyeDistanceNorm = cachedEyeDistNorm,
                nowMs = now
            )

            val gestureToShow = if (output.gesture != MotionGesture.NONE) {
                output.gesture
            } else {
                val prev = _visionState.value.lastGesture
                if (now - _visionState.value.updatedAtMs < 2400L) prev else MotionGesture.NONE
            }

            val statusLabel = when {
                gestureToShow != MotionGesture.NONE && output.shouldEmitReaction ->
                    "${gestureToShow.badgeEmoji} ${gestureToShow.displayLabel}"
                cachedFaceCount > 0 -> "Seeing You • ${output.framing.displayLabel}"
                output.framing != BodyFraming.NO_PERSON -> "${output.framing.displayLabel} Motion"
                else -> "Watching Frame..."
            }

            _visionState.value = _visionState.value.copy(
                isActive = true,
                isFrontCamera = isFrontCamera,
                faceDetected = cachedFaceCount > 0,
                faceCount = cachedFaceCount,
                faceRect = cachedFaceRect,
                framing = output.framing,
                motionEnergy = output.metrics.overall,
                lastGesture = gestureToShow,
                statusMessage = statusLabel,
                errorMessage = null,
                updatedAtMs = if (output.gesture != MotionGesture.NONE) now else _visionState.value.updatedAtMs
            )

            if (output.shouldEmitReaction) {
                _reactionEvents.tryEmit(
                    VisionReactionEvent(
                        gesture = output.gesture,
                        framing = output.framing,
                        motionEnergy = output.metrics.overall,
                        faceDetected = cachedFaceCount > 0,
                        snapshotBase64 = freshJpegB64,
                        timestampMs = now
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vision frame error", e)
        } finally {
            isProcessingFrame.set(false)
            try {
                image.close()
            } catch (_: Exception) {}
        }
    }

    private fun runOnDeviceFaceDetect(uprightBitmap: Bitmap) {
        try {
            // Android FaceDetector requires even width and RGB_565 config
            val evenW = (uprightBitmap.width and -2).coerceAtLeast(2)
            val evenH = (uprightBitmap.height and -2).coerceAtLeast(2)
            val scaled = if (uprightBitmap.width != evenW || uprightBitmap.height != evenH) {
                Bitmap.createScaledBitmap(uprightBitmap, evenW, evenH, false)
            } else {
                uprightBitmap
            }
            val rgb565 = scaled.copy(Bitmap.Config.RGB_565, false)
            if (scaled !== uprightBitmap) scaled.recycle()
            if (rgb565 == null) return

            val faces = arrayOfNulls<FaceDetector.Face>(2)
            val found = FaceDetector(rgb565.width, rgb565.height, 2).findFaces(rgb565, faces)
            cachedFaceCount = found

            if (found > 0 && faces[0] != null) {
                val f = faces[0]!!
                val mid = PointF()
                f.getMidPoint(mid)
                val eyes = f.eyesDistance()
                val w = rgb565.width.toFloat()
                val h = rgb565.height.toFloat()
                val eyeNorm = (eyes / w).coerceIn(0f, 1f)
                cachedEyeDistNorm = eyeNorm

                val boxHalfW = eyes * 1.15f
                val boxTop = (mid.y - eyes * 1.35f).coerceIn(0f, h)
                val boxBottom = (mid.y + eyes * 1.65f).coerceIn(0f, h)
                cachedFaceRect = NormalizedFaceRect(
                    left = ((mid.x - boxHalfW) / w).coerceIn(0f, 1f),
                    top = (boxTop / h).coerceIn(0f, 1f),
                    right = ((mid.x + boxHalfW) / w).coerceIn(0f, 1f),
                    bottom = (boxBottom / h).coerceIn(0f, 1f),
                    eyeDistanceNorm = eyeNorm
                )
            } else {
                cachedFaceRect = null
                cachedEyeDistNorm = 0f
            }
            rgb565.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "FaceDetector error", e)
        }
    }

    private fun extractRotatedLumaGrid(
        yBuffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDeg: Int,
        mirrorX: Boolean
    ): ByteArray {
        val grid = ByteArray(GRID_W * GRID_H)
        val bufferCopy = ByteArray(yBuffer.remaining())
        val pos = yBuffer.position()
        yBuffer.get(bufferCopy)
        yBuffer.position(pos)

        for (gy in 0 until GRID_H) {
            val vn = (gy + 0.5f) / GRID_H
            for (gx in 0 until GRID_W) {
                val unRaw = (gx + 0.5f) / GRID_W
                val un = if (mirrorX) 1f - unRaw else unRaw
                val (srcUn, srcVn) = when (rotationDeg) {
                    90 -> vn to (1f - un)
                    180 -> (1f - un) to (1f - vn)
                    270 -> (1f - vn) to un
                    else -> un to vn
                }
                val sx = (srcUn * (width - 1)).toInt().coerceIn(0, width - 1)
                val sy = (srcVn * (height - 1)).toInt().coerceIn(0, height - 1)
                val idx = sy * rowStride + sx * pixelStride
                if (idx in bufferCopy.indices) {
                    grid[gy * GRID_W + gx] = bufferCopy[idx]
                }
            }
        }
        return grid
    }

    private fun yuv420888ToNv21(image: Image): ByteArray? {
        return try {
            val width = image.width
            val height = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val nv21 = ByteArray(width * height * 3 / 2)
            val yBuf = yPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            var pos = 0
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                for (col in 0 until width) {
                    nv21[pos++] = yBuf.get(rowStart + col * yPixelStride)
                }
            }

            val uvHeight = height / 2
            val uvWidth = width / 2
            val vBuf = vPlane.buffer
            val uBuf = uPlane.buffer
            val vRowStride = vPlane.rowStride
            val uRowStride = uPlane.rowStride
            val vPixelStride = vPlane.pixelStride
            val uPixelStride = uPlane.pixelStride
            for (row in 0 until uvHeight) {
                for (col in 0 until uvWidth) {
                    nv21[pos++] = vBuf.get(row * vRowStride + col * vPixelStride)
                    nv21[pos++] = uBuf.get(row * uRowStride + col * uPixelStride)
                }
            }
            nv21
        } catch (_: Exception) {
            null
        }
    }

    fun destroy() {
        stop()
    }
}
