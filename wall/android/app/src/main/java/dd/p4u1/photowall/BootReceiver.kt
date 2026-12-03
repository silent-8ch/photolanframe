package dd.p4u1.photowall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Brings the wall back after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                try {
                    context.startActivity(PhotoWallApp.launchIntent(context))
                } catch (e: Exception) {
                    // Newer Android versions block background activity starts; the HOME role covers those.
                    Log.w("PhotoWall", "could not start on boot: $e")
                }
            }
        }
    }
}
