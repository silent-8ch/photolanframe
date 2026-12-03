package dd.p4u1.photowall

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import dd.p4u1.photowall.core.Gravity
import dd.p4u1.photowall.core.GravityAverager
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.SenseCodec
import dd.p4u1.photowall.core.SenseDetection
import dd.p4u1.photowall.core.SenseMath
import dd.p4u1.photowall.core.SenseReport
import dd.p4u1.photowall.core.Vec3
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "Camera sensing" on the device: the front camera, analysed at low resolution with ML Kit's
 * bundled face detector about 5 times a second while [start]ed. Every result becomes a
 * [SenseReport] in the interface axes as mounted; only those numbers leave this class, never
 * pictures. The camera follows this object's own lifecycle (resumed between [start] and [stop]),
 * and analysis runs on a single background thread. While started it also averages gravity
 * (PROTOCOL.md, "Gravity (tilt)"), which every report carries.
 *
 * The camera is used only while [setCamera] is on (`state.cameras`); while off it is released
 * entirely and a started sensor reports `off` instead (PROTOCOL.md, "Turning the cameras on and off").
 */
class FaceSensor(
    context: Context,
    /** Called on the main thread with each new report (or status change). */
    private val onReport: (SenseReport) -> Unit
) : LifecycleOwner {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val registry = LifecycleRegistry(this)
    private val executor = Executors.newSingleThreadExecutor(HostServer.daemonFactory("pw-sense"))
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setMinFaceSize(MIN_FACE_SIZE)
            .build()
    )
    private val displays = app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var running = false
    private var destroyed = false
    private var binding = false
    /** `state.cameras`: the camera may be opened. Off until told otherwise. */
    private var cameraOn = false
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var camera: Camera? = null

    /** Sensor optics (active area mm, focal length mm), read once the camera is bound. */
    private class Optics(val wMm: Double, val hMm: Double, val focalMm: Double)
    @Volatile private var optics: Optics? = null
    /** Written and read only on the analysis thread. */
    private var lastAnalysisAt = 0L

    private val sensors = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    /** `TYPE_GRAVITY` if present, else the raw accelerometer (low-passed). */
    private val gravitySensor: Sensor? = try {
        sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    } catch (e: Exception) {
        null
    }
    /** Main thread only. */
    private val gravityAverage = GravityAverager(lowPass = gravitySensor?.type != Sensor.TYPE_GRAVITY)
    private val gravityListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values
            if (v.size >= 3) gravityAverage.add(event.timestamp, v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // a 180° flip changes no configuration, so the display itself is watched
            if (displayId == Display.DEFAULT_DISPLAY) analysis?.targetRotation = displayRotation()
        }
    }

    init {
        registry.currentState = Lifecycle.State.CREATED
    }

    override fun getLifecycle(): Lifecycle = registry

    /**
     * Main thread. Whether the camera may run (`state.cameras`). Turning it off releases the camera
     * entirely and, while started, reports `off`; turning it on while started opens it again.
     */
    fun setCamera(on: Boolean) {
        if (destroyed || on == cameraOn) return
        cameraOn = on
        if (!on) {
            release()
            report(SenseCodec.OFF)
        } else if (running) {
            open()
        }
    }

    /** Main thread. Opens the camera (or reports why it cannot, or `off`). */
    fun start() {
        if (running || destroyed) return
        running = true
        registry.currentState = Lifecycle.State.RESUMED
        try {
            displays?.registerDisplayListener(displayListener, main)
        } catch (e: Exception) {
        }
        gravityAverage.clear()
        gravitySensor?.let { s -> safely { sensors?.registerListener(gravityListener, s, SensorManager.SENSOR_DELAY_UI, main) } }
        if (!cameraOn) return report(SenseCodec.OFF)
        open()
    }

    private fun open() {
        if (!hasPermission()) return report(SenseCodec.NO_PERMISSION)
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) return report(SenseCodec.NO_CAMERA)
        analysis?.let {
            it.targetRotation = displayRotation()
            return // still bound: the resumed lifecycle reopens the camera
        }
        bind()
    }

    /** Main thread. Closes the camera; nothing more is reported until [start]. */
    fun stop() {
        if (!running) return
        running = false
        try {
            displays?.unregisterDisplayListener(displayListener)
        } catch (e: Exception) {
        }
        safely { sensors?.unregisterListener(gravityListener) }
        gravityAverage.clear()
        if (!destroyed) registry.currentState = Lifecycle.State.CREATED
    }

    /** Main thread. For good: unbinds the camera and frees the detector and the thread. */
    fun shutdown() {
        if (destroyed) return
        stop()
        destroyed = true
        release()
        registry.currentState = Lifecycle.State.DESTROYED
        try {
            executor.execute { safely { detector.close() } } // after any analysis still running
            executor.shutdown()
        } catch (e: Exception) {
        }
    }

    /** Main thread. Unbinds the camera so it is closed and the OS camera indicator goes out. */
    private fun release() {
        camera?.let { c -> safely { c.cameraInfo.cameraState.removeObservers(this) } }
        camera = null
        analysis?.clearAnalyzer()
        analysis?.let { a -> provider?.let { p -> safely { p.unbind(a) } } }
        analysis = null
        optics = null
    }

    /**
     * Main thread. The latest ~0.5 s average of gravity in m/s², in interface axes as the display is
     * actually turned now; null while stopped or before the first reading.
     */
    fun gravity(): Vec3? {
        if (!running) return null
        val g = gravityAverage.average() ?: return null
        return Gravity.toInterface(g.x, g.y, g.z, displayRotation())
    }

    private fun hasPermission(): Boolean =
        app.checkPermission(Manifest.permission.CAMERA, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

    private fun displayRotation(): Int = try {
        displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    } catch (e: Exception) {
        Surface.ROTATION_0
    }

    private fun bind() {
        if (binding) return
        binding = true
        val future = try {
            ProcessCameraProvider.getInstance(app)
        } catch (e: Exception) {
            binding = false
            Log.w(TAG, "camera provider", e)
            return report(SenseCodec.ERROR)
        }
        future.addListener({
            binding = false
            if (!running || destroyed || !cameraOn || analysis != null) return@addListener
            try {
                val p = future.get()
                provider = p
                if (!p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) return@addListener report(SenseCodec.NO_CAMERA)
                val a = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(ANALYSIS_SIZE, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetRotation(displayRotation())
                    .build()
                a.setAnalyzer(executor) { analyze(it) }
                val cam = p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, a)
                analysis = a
                camera = cam
                optics = readOptics(cam)
                cam.cameraInfo.cameraState.observe(this) { st ->
                    // the camera was taken away, disabled or failed: frames resume (and report ok) once it recovers
                    if (st.error != null && running && cameraOn) report(SenseCodec.ERROR)
                }
            } catch (e: Exception) {
                Log.w(TAG, "camera bind", e)
                report(SenseCodec.ERROR)
            }
        }, Executor { main.post(it) })
    }

    @OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun readOptics(camera: Camera): Optics? = try {
        val info = Camera2CameraInfo.from(camera.cameraInfo)
        val physical = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val pixels: Size? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active: Rect? = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (physical == null || focal == null) null else {
            // the physical size is the whole pixel array; images come from the active part of it
            var w = physical.width.toDouble()
            var h = physical.height.toDouble()
            if (pixels != null && active != null && pixels.width > 0 && pixels.height > 0 && !active.isEmpty) {
                w *= active.width().toDouble() / pixels.width
                h *= active.height().toDouble() / pixels.height
            }
            Optics(w, h, focal.toDouble())
        }
    } catch (e: Exception) {
        null
    }

    /** Analysis thread. */
    @OptIn(markerClass = [ExperimentalGetImage::class])
    private fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalysisAt < SenseCodec.INTERVAL_MS) return
            lastAnalysisAt = now
            val media = image.image ?: return
            val rotation = image.imageInfo.rotationDegrees
            val faces = Tasks.await(detector.process(InputImage.fromMediaImage(media, rotation)), DETECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val o = optics
            val fov = SenseMath.fov(o?.wMm, o?.hMm, o?.focalMm, image.width, image.height, rotation)
            val detections = faces.map { f ->
                val b = f.boundingBox
                SenseDetection(
                    b.left.toDouble(), b.top.toDouble(), b.right.toDouble(), b.bottom.toDouble(),
                    yaw = f.headEulerAngleY.toDouble(), roll = f.headEulerAngleZ.toDouble()
                )
            }
            // the front camera sees the room mirrored relative to the viewer
            val r = SenseMath.report(detections, image.width, image.height, rotation, mirror = true, fov = fov)
            main.post { if (running && cameraOn) onReport(r.copy(gravity = gravity())) }
        } catch (e: Exception) {
            Log.w(TAG, "face detection", e)
            report(SenseCodec.ERROR)
        } finally {
            image.close()
        }
    }

    /** A status without faces, from any thread. Camera statuses are dropped once the camera is off. */
    private fun report(status: String) {
        val send = {
            if (running && (cameraOn != (status == SenseCodec.OFF))) {
                onReport(SenseReport(status, null, null, emptyList(), gravity()))
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) send() else main.post { send() }
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
        }
    }

    companion object {
        private const val TAG = "PhotoWall"
        private val ANALYSIS_SIZE = Size(640, 480)
        /** Smallest face to look for, as a fraction of the image width: someone a few metres away. */
        private const val MIN_FACE_SIZE = 0.05f
        private const val DETECT_TIMEOUT_MS = 2_000L
    }
}
