package dd.p4u1.photowall

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import dd.p4u1.photowall.core.Gravity
import dd.p4u1.photowall.core.GravityAverager
import dd.p4u1.photowall.core.Orientation
import dd.p4u1.photowall.core.Vec3

/**
 * The device's gravity for PROTOCOL.md, "Tilt": `TYPE_GRAVITY` if present, else the low-passed
 * accelerometer, averaged over the last ~0.5 s while [start]ed. Main thread only.
 */
class GravitySensor(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val displays = app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val sensors = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = try {
        sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    } catch (e: Exception) {
        null
    }
    private val average = GravityAverager(lowPass = sensor?.type != Sensor.TYPE_GRAVITY)
    private var running = false
    /** Degrees the content is turned inside the display (see [Orientation.plan]); the interface axes turn with it. */
    var contentTurn = 0
    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values
            if (v.size >= 3) average.add(event.timestamp, v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun start() {
        if (running) return
        running = true
        average.clear()
        val s = sensor ?: return
        try {
            sensors?.registerListener(listener, s, SensorManager.SENSOR_DELAY_UI, main)
        } catch (e: Exception) {
        }
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            sensors?.unregisterListener(listener)
        } catch (e: Exception) {
        }
        average.clear()
    }

    /**
     * The latest average in m/s², in interface axes as the content is actually turned now; null
     * while stopped, without a sensor or before the first reading.
     */
    fun gravity(): Vec3? {
        if (!running) return null
        val g = average.average() ?: return null
        return Gravity.toInterface(g.x, g.y, g.z, Orientation.effectiveRotation(displayRotation(), contentTurn))
    }

    private fun displayRotation(): Int = try {
        displays?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    } catch (e: Exception) {
        Surface.ROTATION_0
    }
}
