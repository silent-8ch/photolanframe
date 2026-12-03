package dd.p4u1.photowall

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.system.exitProcess

class PhotoWallApp : Application() {
    lateinit var controller: WallController
        private set

    override fun onCreate() {
        super.onCreate()
        installCrashRestart()
        controller = WallController(this)
    }

    /** An always-on installation must come back by itself: relaunch shortly after any uncaught crash. */
    private fun installCrashRestart() {
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Log.e(TAG, "uncaught exception on ${thread.name}, restarting", error)
                val pending = PendingIntent.getActivity(
                    this, 1, launchIntent(this),
                    PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val alarms = getSystemService(Context.ALARM_SERVICE) as AlarmManager
                alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + RESTART_DELAY_MS, pending)
            } catch (t: Throwable) {
                // nothing more we can do
            } finally {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    companion object {
        const val TAG = "PhotoWall"
        private const val RESTART_DELAY_MS = 3_000L

        fun launchIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
