package nocom.rian.clipboardmanager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import nocom.rian.clipboardmanager.service.ServiceStarter

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON") return
    
        Log.d("BootReceiver", "Boot completed — initiating service start via ServiceStarter")
        ServiceStarter.start(context)
    }
}    