package app.hermeswatch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the bridge after a reboot or an app update, if it was switched on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Prefs.get(context).getBoolean(Prefs.ENABLED, false)) {
            context.startForegroundService(new Intent(context, BridgeService.class));
        }
    }
}
