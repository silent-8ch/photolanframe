package dd.p4u1.photowall

import android.Manifest
import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import dd.p4u1.photowall.core.CameraTurn

/**
 * PROTOCOL.md, "Camera turn": this phone's own front camera, live, full screen, upright and
 * mirrored, in a [TextureView] put into [container] at [index] (above the stream's surface, below
 * the local layer). Nothing is captured, stored or sent. Android 4.4 uses the old `Camera` API,
 * 5.0+ camera2.
 *
 * Main thread only. Between [start] and [stop] the camera is open (or being opened); [stop]
 * releases it entirely. [showing] turns true with the first preview frame, so without a front
 * camera, without permission or after an error the wall simply keeps showing what it showed. A
 * failure is not retried until the next [stop].
 */
class CameraPreview(
    private val activity: Activity,
    private val container: FrameLayout,
    private val index: Int,
    /** Called on the main thread whenever [showing] changed. */
    private val onChanged: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val displays = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var run: Run? = null
    private var failed = false

    /** True while the live preview is what the user sees: the local layer hides itself. */
    var showing = false
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // a 180° flip changes neither the configuration nor the view's size
            if (displayId == Display.DEFAULT_DISPLAY) run?.layout()
        }
    }

    fun hasPermission(): Boolean =
        activity.checkPermission(Manifest.permission.CAMERA, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

    /** Opens the camera unless it is open already, cannot be, or failed since the last [stop]. */
    fun start() {
        if (run != null || failed) return
        if (!hasPermission()) return
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) {
            failed = true
            return
        }
        try {
            val r = Run()
            run = r
            container.addView(r.view, index, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            displays?.registerDisplayListener(displayListener, main)
        } catch (e: Exception) {
            Log.w(TAG, "camera preview", e)
            fail()
        }
    }

    /** Releases the camera and removes the preview. */
    fun stop() {
        failed = false
        close()
    }

    private fun fail() {
        failed = true
        close()
    }

    private fun close() {
        val r = run
        run = null
        if (r != null) {
            try {
                displays?.unregisterDisplayListener(displayListener)
            } catch (e: Exception) {
            }
            r.close()
        }
        if (showing) {
            showing = false
            onChanged()
        }
    }

    private fun displayRotation(): Int = try {
        displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    } catch (e: Exception) {
        Surface.ROTATION_0
    }

    /** One opening of the camera, with its own view and its own thread. */
    private inner class Run : TextureView.SurfaceTextureListener {
        val view = TextureView(activity)
        private val thread = HandlerThread("pw-camera").apply { start() }
        private val worker = Handler(thread.looper)
        /** Set on the main thread by [close]; the camera thread opens nothing after it. */
        @Volatile private var closed = false
        private var texture: SurfaceTexture? = null
        private var opening = false
        /** The view's texture once it is ours to release (set by [close]). */
        @Volatile private var doomed: SurfaceTexture? = null

        // ---- written on the camera thread
        private var backend: Backend? = null

        // ---- main thread: what the camera delivers, known once it is open
        private var legacy = false
        private var sensorOrientation = 0
        private var previewW = 0
        private var previewH = 0
        private var legacyOrientation = -1
        private val matrix = Matrix()

        init {
            view.surfaceTextureListener = this
        }

        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (closed || opening) return
            opening = true
            texture = surface
            val rotation = displayRotation()
            worker.post { open(surface, width, height, rotation) }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            layout()
        }

        /** Never released here: [finish] does it on the camera thread, after the camera that draws into it. */
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            if (!closed) main.post { if (run === this) fail() }
            return false
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            if (closed || run !== this || showing || previewW == 0) return
            showing = true
            onChanged()
        }

        /** Camera thread. */
        private fun open(surface: SurfaceTexture, width: Int, height: Int, rotation: Int) {
            if (closed) return
            try {
                val b: Backend = if (Build.VERSION.SDK_INT >= 21) Camera2Backend() else LegacyBackend()
                backend = b
                b.open(surface, width, height, rotation)
            } catch (e: Exception) {
                // no front camera after all, in use, disabled by policy, …
                Log.w(TAG, "camera open", e)
                failed()
            }
        }

        /** Camera thread: the camera is delivering [w] × [h] frames. */
        private fun opened(isLegacy: Boolean, orientation: Int, w: Int, h: Int, appliedOrientation: Int) {
            main.post {
                if (closed) return@post
                legacy = isLegacy
                sensorOrientation = orientation
                previewW = w
                previewH = h
                legacyOrientation = appliedOrientation
                layout()
            }
        }

        /** Any thread. */
        fun failed() {
            main.post { if (run === this) fail() }
        }

        /** Main thread: upright, mirrored and aspect-filling for the display as it is turned now. */
        fun layout() {
            if (closed || previewW == 0 || view.width == 0 || view.height == 0) return
            val rotation = displayRotation()
            if (legacy) {
                val o = CameraTurn.legacyOrientation(sensorOrientation, rotation, true)
                if (o != legacyOrientation) {
                    legacyOrientation = o
                    worker.post { if (!closed) backend?.turn(o) }
                }
            }
            matrix.setValues(CameraTurn.previewMatrix(legacy, sensorOrientation, rotation, previewW, previewH, view.width, view.height))
            view.setTransform(matrix)
        }

        /** Main thread. Removes the view; the camera, then the texture, are released on the camera thread. */
        fun close() {
            if (closed) return
            closed = true
            try {
                container.removeView(view) // the listener is still set, so the view leaves its texture alone
            } catch (e: Exception) {
            }
            view.surfaceTextureListener = null
            doomed = texture
            worker.post {
                val done = try {
                    backend?.close() ?: true
                } catch (e: Exception) {
                    Log.w(TAG, "camera close", e)
                    true
                }
                if (done) finish()
            }
        }

        /** Camera thread: the camera is released; now the texture and the thread go. */
        private fun finish() {
            backend = null
            try {
                doomed?.release()
            } catch (e: Exception) {
            }
            doomed = null
            thread.quit()
        }

        // ------------------------------------------------------------ Android 4.4: android.hardware.Camera

        @Suppress("DEPRECATION")
        private inner class LegacyBackend : Backend {
            private var camera: android.hardware.Camera? = null

            override fun open(surface: SurfaceTexture, width: Int, height: Int, rotation: Int) {
                val info = android.hardware.Camera.CameraInfo()
                var id = -1
                for (i in 0 until android.hardware.Camera.getNumberOfCameras()) {
                    android.hardware.Camera.getCameraInfo(i, info)
                    if (info.facing == android.hardware.Camera.CameraInfo.CAMERA_FACING_FRONT) {
                        id = i
                        break
                    }
                }
                if (id < 0) throw IllegalStateException("no front camera")
                val c = android.hardware.Camera.open(id) ?: throw IllegalStateException("camera unavailable")
                camera = c
                c.setErrorCallback { _, _ -> failed() }
                val p = c.parameters
                val size = CameraTurn.pickSize(p.supportedPreviewSizes.orEmpty().map { it.width to it.height }, width, height)
                if (size != null) {
                    try {
                        p.setPreviewSize(size.first, size.second)
                        c.parameters = p
                    } catch (e: Exception) {
                        // the driver refused: its default size is used
                    }
                }
                val shown = c.parameters.previewSize
                val o = CameraTurn.legacyOrientation(info.orientation, rotation, true)
                c.setDisplayOrientation(o)
                c.setPreviewTexture(surface)
                c.startPreview()
                opened(true, info.orientation, shown.width, shown.height, o)
            }

            override fun turn(orientation: Int) {
                try {
                    camera?.setDisplayOrientation(orientation)
                } catch (e: Exception) {
                }
            }

            override fun close(): Boolean {
                val c = camera ?: return true
                camera = null
                try {
                    c.setErrorCallback(null)
                    c.stopPreview()
                    c.setPreviewTexture(null)
                } catch (e: Exception) {
                }
                c.release()
                return true
            }
        }

        // ------------------------------------------------------------ Android 5.0+: camera2

        @TargetApi(21)
        private inner class Camera2Backend : Backend {
            private var device: CameraDevice? = null
            private var session: CameraCaptureSession? = null
            private var target: Surface? = null
            /** `openCamera` has not answered yet: the camera can only be closed once it has. */
            private var pending = false

            override fun open(surface: SurfaceTexture, width: Int, height: Int, rotation: Int) {
                val manager = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                var id: String? = null
                var chars: CameraCharacteristics? = null
                for (candidate in manager.cameraIdList) {
                    val c = manager.getCameraCharacteristics(candidate)
                    if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                        id = candidate
                        chars = c
                        break
                    }
                }
                if (id == null || chars == null) throw IllegalStateException("no front camera")
                val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(SurfaceTexture::class.java).orEmpty().map { it.width to it.height }
                val size = CameraTurn.pickSize(sizes, width, height) ?: throw IllegalStateException("no preview size")
                val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                surface.setDefaultBufferSize(size.first, size.second)
                val out = Surface(surface)
                target = out
                // checked here in full so that lint sees it; start() never gets this far without it
                if (activity.checkPermission(Manifest.permission.CAMERA, Process.myPid(), Process.myUid()) != PackageManager.PERMISSION_GRANTED) {
                    throw SecurityException("no camera permission")
                }
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        pending = false
                        if (closed) return closeLate(camera)
                        device = camera
                        try {
                            preview(camera, out) { opened(false, orientation, size.first, size.second, -1) }
                        } catch (e: Exception) {
                            Log.w(TAG, "camera session", e)
                            failed()
                        }
                    }

                    /** Taken by another app, or disabled. */
                    override fun onDisconnected(camera: CameraDevice) = lost(camera)

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.w(TAG, "camera error $error")
                        lost(camera)
                    }
                }, worker)
                pending = true
            }

            /** The camera answered after [close]: it is closed now, and the rest follows. */
            private fun closeLate(camera: CameraDevice) {
                try {
                    camera.close()
                } catch (e: Exception) {
                }
                target?.release()
                target = null
                finish()
            }

            private fun lost(camera: CameraDevice) {
                val late = pending && closed
                pending = false
                if (late) return closeLate(camera)
                if (device === camera) {
                    device = null
                    session = null
                }
                try {
                    camera.close()
                } catch (e: Exception) {
                }
                failed()
            }

            @Suppress("DEPRECATION") // the session-configuration overload needs API 28
            private fun preview(camera: CameraDevice, out: Surface, onStarted: () -> Unit) {
                camera.createCaptureSession(listOf(out), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed || device !== camera) return
                        session = s
                        try {
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            request.addTarget(out)
                            s.setRepeatingRequest(request.build(), null, worker)
                            onStarted()
                        } catch (e: Exception) {
                            Log.w(TAG, "camera preview", e)
                            failed()
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        failed()
                    }
                }, worker)
            }

            override fun turn(orientation: Int) {}

            override fun close(): Boolean {
                if (pending) return false // closeLate finishes
                val s = session
                val d = device
                session = null
                device = null
                try {
                    s?.close()
                } catch (e: Exception) {
                }
                try {
                    d?.close()
                } catch (e: Exception) {
                }
                target?.release()
                target = null
                return true
            }
        }
    }

    /** One camera API; every method runs on the camera thread. */
    private interface Backend {
        /** Opens the front camera into [surface] for a view of [width] × [height]; throws when it cannot. */
        fun open(surface: SurfaceTexture, width: Int, height: Int, rotation: Int)
        /** The old API only: a new `setDisplayOrientation` after the display was turned. */
        fun turn(orientation: Int)
        /** Releases the camera; false when that can only happen later, after which the backend calls `finish` itself. */
        fun close(): Boolean
    }

    companion object {
        private const val TAG = "PhotoWall"
    }
}
