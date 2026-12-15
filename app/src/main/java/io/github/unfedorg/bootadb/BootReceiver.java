package io.github.unfedorg.bootadb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Receives boot completion broadcasts and starts {@link BootAdbService}.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            Log.i(TAG, "Received " + action + ", starting BootAdbService");
            Intent serviceIntent = new Intent(context, BootAdbService.class);
            context.startForegroundService(serviceIntent);
        }
    }
}
