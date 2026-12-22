package com.moshclusive.droplane;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public class DropLaneBootReceiver extends BroadcastReceiver {
    public static final String ACTION_RESTART = "com.moshclusive.droplane.RESTART_SERVICE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !ACTION_RESTART.equals(action)) {
            return;
        }
        try {
            SharedPreferences sp = context.getSharedPreferences("droplane", Context.MODE_PRIVATE);
            String pcUrl = sp.getString("pc_url", "");
            boolean keepBg = sp.getBoolean("keep_bg_active", false);
            if (!keepBg || pcUrl == null || pcUrl.trim().isEmpty()) {
                return;
            }
            Intent svc = new Intent(context, DropLaneService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception ignored) {}
    }
}
