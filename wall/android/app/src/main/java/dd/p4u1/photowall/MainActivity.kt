package dd.p4u1.photowall

import android.annotation.SuppressLint
import android.app.Activity
import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import dd.p4u1.photowall.core.CameraTurn
import dd.p4u1.photowall.core.EffectsPatch
import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.Orientation
import dd.p4u1.photowall.core.ViewState
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.Vec3

class MainActivity : Activity(), WallView.Host {
    private lateinit var ctl: WallController
    private var wallView: WallView? = null
    private var dialog: AlertDialog? = null
    private var stream: StreamPlayer? = null
    private var camera: CameraPreview? = null
    private lateinit var tilt: GravitySensor
    private val gravity: () -> Vec3? = { tilt.gravity() }
    private var foreground = false
    private val main = Handler(Looper.getMainLooper())
    /** This phone ignores a request for reverse portrait (found out once, then remembered). */
    private var upsideDownRefused = false
    /** Degrees the content is turned inside the forced orientation (0 or 180). */
    private var contentTurn = 0
    private val checkUpsideDown = Runnable { checkUpsideDown() }
    private var checkPending = false
    private val changed: () -> Unit = {
        updateCamera()
        applyRotation()
        updateStream()
        wallView?.onWallChanged()
        applyBrightness()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ctl = (application as PhotoWallApp).controller
        tilt = GravitySensor(this)
        ctl.senseGravity = gravity
        upsideDownRefused = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NO_UPSIDE_DOWN, false)
        applyRotation() // the remembered rotation, before any layout and before we are connected
        setupWindow()
        showCurrent()
    }

    /** Streams whenever the connected host advertises `stream` and we are in the foreground. */
    private fun updateStream() {
        val st = ctl.state
        val info = if (ctl.connected) st?.stream else null
        stream?.update(if (info != null) ctl.hostAddress else null, info?.port ?: 0, foreground)
    }

    /**
     * PROTOCOL.md, "Camera turn": the front camera is open exactly while the host's latest `state`
     * has `cameras` on, the wall is in photo mode and this activity is in the foreground.
     */
    private fun updateCamera() {
        val preview = camera
        val wanted = preview != null &&
            CameraTurn.shouldRun(ctl.camerasOn, ctl.state?.mode == Mode.PHOTO, ctl.role != null, foreground)
        if (preview == null || !wanted) {
            preview?.stop()
            return
        }
        if (preview.hasPermission()) preview.start() else requestCamera()
    }

    /** Asked only the first time the camera is needed; refused means the picture simply stays. */
    private fun requestCamera() {
        if (Build.VERSION.SDK_INT < 23) return
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!CameraTurn.shouldAsk(true, false, prefs.getBoolean(KEY_CAMERA_ASKED, false))) return
        prefs.edit().putBoolean(KEY_CAMERA_ASKED, true).apply()
        requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) updateCamera()
    }

    private fun dropCamera() {
        camera?.stop()
        camera = null
        ctl.cameraShowing = false
    }

    override fun onDestroy() {
        main.removeCallbacks(checkUpsideDown)
        dropCamera()
        tilt.stop()
        if (ctl.senseGravity === gravity) ctl.senseGravity = null
        stream?.shutdown()
        if (ctl.streamPlayer === stream) ctl.streamPlayer = null
        stream = null
        dialog?.dismiss()
        dialog = null
        if (ctl.onChanged === changed) ctl.onChanged = null
        ctl.releaseAudio()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        applyImmersive()
        applyBrightness()
        wallView?.setResumed(true)
        ctl.setActive(true)
        foreground = true
        tilt.start()
        updateStream()
        updateCamera()
        scheduleUpsideDownCheck()
    }

    override fun onPause() {
        ctl.setActive(false)
        foreground = false
        scheduleUpsideDownCheck()
        tilt.stop()
        updateStream()
        updateCamera()
        wallView?.setResumed(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    private fun showCurrent() {
        ctl.onChanged = changed
        dropCamera()
        if (ctl.role == null) {
            wallView = null
            stream?.shutdown()
            stream = null
            ctl.streamPlayer = null
            setContentView(RoleView(this) { role ->
                ctl.chooseRole(role)
                showCurrent()
            })
        } else {
            val v = WallView(this, ctl, this)
            wallView = v
            // the host's video (v4) plays on a surface underneath the local layer
            val video = SurfaceView(this)
            val player = StreamPlayer(ctl.deviceId, { ctl.wallTimeMs() }) {
                ctl.setStreaming(ctl.streamPlayer?.showing == true)
                wallView?.onWallChanged()
            }
            stream?.shutdown()
            stream = player
            player.setTurn(contentTurn)
            ctl.streamPlayer = player
            video.holder.addCallback(player)
            val root = FrameLayout(this)
            root.addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            root.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            // the camera turn's preview goes between the two: over the video, under arrange mode and the HUD
            lateinit var preview: CameraPreview
            preview = CameraPreview(this, root, 1) {
                if (camera === preview) {
                    ctl.cameraShowing = preview.showing
                    wallView?.onWallChanged()
                }
            }
            camera = preview
            setContentView(root)
            ctl.start()
        }
        updateCamera()
        applyContentTurn()
        applyImmersive()
        applyBrightness()
    }

    // ------------------------------------------------------------------ window

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        if (Build.VERSION.SDK_INT >= 28) {
            // Draw under any cutout so the surface really is the whole panel.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    /**
     * Never follows the sensor: the orientation is forced from this device's `rotation`
     * (clockwise from upright portrait), using the mapping table in PROTOCOL.md.
     */
    @SuppressLint("SourceLockedOrientationActivity") // locking is the feature: the phone is mounted on a wall
    private fun applyRotation() {
        val plan = Orientation.plan(ctl.rotation, upsideDownRefused)
        val wanted = when (plan.orientation) {
            90 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            270 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (requestedOrientation != wanted) requestedOrientation = wanted
        if (plan.contentTurn != contentTurn) {
            contentTurn = plan.contentTurn
            applyContentTurn()
        }
        scheduleUpsideDownCheck()
    }

    /**
     * Where the OS refuses the wanted orientation the content makes up the difference (PROTOCOL.md,
     * "Rotation"): the views are turned as one, the video surface by its decoder, and gravity with them.
     */
    private fun applyContentTurn() {
        findViewById<View>(android.R.id.content)?.rotation = contentTurn.toFloat()
        dialog?.window?.decorView?.rotation = contentTurn.toFloat()
        tilt.contentTurn = contentTurn
        stream?.setTurn(contentTurn)
    }

    /** Reverse portrait was asked for: look once the display has had time to turn. */
    private fun scheduleUpsideDownCheck() {
        val wanted = foreground && !upsideDownRefused && ctl.rotation == 180
        if (wanted == checkPending) return // state changes arrive constantly: never push a pending look back
        checkPending = wanted
        if (wanted) main.postDelayed(checkUpsideDown, UPSIDE_DOWN_SETTLE_MS) else main.removeCallbacks(checkUpsideDown)
    }

    @Suppress("DEPRECATION") // defaultDisplay: the only way to read the rotation on API 19-29
    private fun checkUpsideDown() {
        checkPending = false
        if (!foreground || isFinishing || upsideDownRefused || ctl.rotation != 180) return
        if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT) return
        val decor = window.decorView
        val turned = try {
            windowManager.defaultDisplay.rotation
        } catch (e: Exception) {
            return
        }
        if (!Orientation.refusesUpsideDown(ctl.rotation, turned, decor.width, decor.height)) return
        upsideDownRefused = true
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_NO_UPSIDE_DOWN, true).apply()
        applyRotation()
    }

    /** state.brightness. */
    private fun applyBrightness() {
        val st = ctl.state ?: return
        val b = st.brightness.toFloat()
        val lp = window.attributes
        if (lp.screenBrightness != b) {
            lp.screenBrightness = b
            window.attributes = lp
        }
    }

    /** Back never leaves the wall: it only closes arrange mode. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (ctl.connected && ctl.state?.mode == Mode.ARRANGE) ctl.send(Protocol.setMode(Mode.PHOTO))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ dialogs

    private fun show(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        val d = builder.create()
        d.setOnDismissListener {
            if (dialog === d) dialog = null
            hideKeyboard(window.decorView)
            applyImmersive()
        }
        dialog = d
        d.show()
        d.window?.decorView?.rotation = contentTurn.toFloat()
    }

    /** Older Android versions leave the soft keyboard up after a dialog with a text field closes. */
    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        view.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
    }

    private fun textDialog(title: String, initial: String, hint: String, uri: Boolean, onOk: (String) -> Unit) {
        val input = EditText(this)
        input.setSingleLine(true)
        input.inputType = InputType.TYPE_CLASS_TEXT or
            (if (uri) InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        input.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        input.hint = hint
        input.setText(initial)
        input.setSelection(input.text.length)
        input.selectAll()
        val b = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                hideKeyboard(input)
                onOk(input.text.toString().trim())
            }
            .setNegativeButton("Cancel") { _, _ -> hideKeyboard(input) }
        show(b)
        input.setOnEditorActionListener { _, actionId, event ->
            // The IME's Done key, or Enter from a hardware keyboard.
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER
            if (actionId == EditorInfo.IME_ACTION_DONE || (enter && event?.action == KeyEvent.ACTION_DOWN)) {
                hideKeyboard(input)
                onOk(input.text.toString().trim())
                dialog?.dismiss()
                true
            } else {
                enter // swallow the matching key-up
            }
        }
    }

    override fun showImageUrlDialog() {
        textDialog("Image URL", ctl.state?.image?.url ?: "", "https://…", true) { url ->
            if (url.isEmpty()) return@textDialog
            if (Protocol.isHttpUrl(url)) ctl.send(Protocol.setImage(url))
            else ctl.showError("Image URL must be http or https")
        }
    }

    /** The `FX` control: each row toggles or cycles one effect and sends it to the host. */
    override fun showFxDialog() {
        val st = ctl.state ?: return
        val fx = st.effects
        fun onOff(v: Boolean) = if (v) "on" else "off"
        fun next(list: List<String>, cur: String) = list[(list.indexOf(cur) + 1) % list.size]
        val items = arrayOf(
            "Drift: ${onOff(fx.drift)}",
            "Transition: ${fx.transition}",
            "Overlay: ${fx.overlay}",
            "Ball: ${onOff(fx.ball)}",
            "Reset view",
            "Debug HUD (this device): ${onOff(ctl.debugHud)}",
            "Close"
        )
        val b = AlertDialog.Builder(this)
            .setTitle("Effects")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> ctl.send(Protocol.setEffects(EffectsPatch(drift = !fx.drift)))
                    1 -> ctl.send(Protocol.setEffects(EffectsPatch(transition = next(Fx.TRANSITIONS, fx.transition))))
                    2 -> ctl.send(Protocol.setEffects(EffectsPatch(overlay = next(Fx.OVERLAYS, fx.overlay))))
                    3 -> ctl.send(Protocol.setEffects(EffectsPatch(ball = !fx.ball)))
                    4 -> ctl.send(Protocol.setView(ViewState()))
                    5 -> ctl.debugHud = !ctl.debugHud
                }
                // reopen with the host's new values so several settings can be changed in a row
                if (which < 4 || which == 5) window.decorView.postDelayed({
                    if (!isFinishing && dialog == null && ctl.connected && ctl.state?.mode == Mode.ARRANGE) showFxDialog()
                }, FX_REOPEN_MS)
            }
        show(b)
    }

    override fun showMenu() {
        val isFrame = ctl.role == WallController.Role.FRAME
        val status = when {
            !isFrame -> "Host" + (ctl.localIp?.let { " · $it" } ?: "")
            ctl.connected -> "Frame · host " + (ctl.hostAddress?.hostAddress ?: "?")
            else -> "Frame · searching for host"
        }
        val items = ArrayList<String>()
        if (isFrame) items.add(if (ctl.manualHost.isEmpty()) "Set host IP…" else "Host IP: ${ctl.manualHost}")
        items.add("Reset role (Host/Frame)")
        items.add("Close")
        val b = AlertDialog.Builder(this)
            .setTitle(status)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which].substringBefore(' ')) {
                    "Set", "Host" -> showHostIpDialog()
                    "Reset" -> confirmResetRole()
                }
            }
        show(b)
    }

    private fun showHostIpDialog() {
        textDialog("Host IP (empty = automatic)", ctl.manualHost, "192.168.1.50", false) { ctl.setManualHost(it) }
    }

    private fun confirmResetRole() {
        val b = AlertDialog.Builder(this)
            .setTitle("Reset role?")
            .setMessage("This phone will ask Host or Frame again.")
            .setPositiveButton("Reset") { _, _ ->
                ctl.resetRole()
                showCurrent()
            }
            .setNegativeButton("Cancel", null)
        show(b)
    }

    companion object {
        private const val FX_REOPEN_MS = 250L
        private const val REQUEST_CAMERA = 1
        private const val PREFS = "photowall"
        private const val KEY_CAMERA_ASKED = "cameraAsked"
        private const val KEY_NO_UPSIDE_DOWN = "noUpsideDown"
        private const val UPSIDE_DOWN_SETTLE_MS = 1500L
    }
}
