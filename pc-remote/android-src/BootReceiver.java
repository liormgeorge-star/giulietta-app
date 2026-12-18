package com.liorg.pcremote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Starts the home-server mode again after the phone restarts, if it was turned on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!RelayService.isEnabled(context)) return;
        Intent svc = new Intent(context, RelayService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc); else context.startService(svc);
    }
}
