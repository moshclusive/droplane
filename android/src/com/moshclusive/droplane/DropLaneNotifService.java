package com.moshclusive.droplane;

import android.app.Notification;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import java.util.List;

public class DropLaneNotifService extends NotificationListenerService {

    public static boolean isEnabled(Context ctx) {
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(ctx.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName()) || "android".equals(pkg)) return;
        if (sbn.isOngoing()) return;

        Notification notif = sbn.getNotification();
        if (notif == null) return;
        if ((notif.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        Bundle extras = notif.extras;
        if (extras == null) return;

        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        if (TextUtils.isEmpty(titleCs)) titleCs = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (TextUtils.isEmpty(textCs)) {
            textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        }
        // MessagingStyle notifications (SMS, WhatsApp, Messenger, etc.) keep the real text in EXTRA_MESSAGES
        if (TextUtils.isEmpty(textCs)) {
            try {
                Parcelable[] rawMsgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
                if (rawMsgs != null && rawMsgs.length > 0) {
                    List<Notification.MessagingStyle.Message> msgs =
                        Notification.MessagingStyle.Message.getMessagesFromBundleArray(rawMsgs);
                    if (msgs != null && !msgs.isEmpty()) {
                        Notification.MessagingStyle.Message last = msgs.get(msgs.size() - 1);
                        if (last != null && !TextUtils.isEmpty(last.getText())) textCs = last.getText();
                    }
                }
            } catch (Exception ignored) {}
        }
        if (TextUtils.isEmpty(textCs)) {
            try {
                CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
                if (lines != null && lines.length > 0 && lines[lines.length - 1] != null) {
                    textCs = lines[lines.length - 1];
                }
            } catch (Exception ignored) {}
        }
        if (TextUtils.isEmpty(textCs)) textCs = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT);
        if (TextUtils.isEmpty(textCs)) textCs = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        if (TextUtils.isEmpty(textCs)) textCs = notif.tickerText;

        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = textCs != null ? textCs.toString().trim() : "";
        if (title.isEmpty() && text.isEmpty()) return;
        // Skip Android 15+ redacted sensitive placeholder (real OTP SMS is synced directly via READ_SMS)
        String redactedCheck = text.toLowerCase(java.util.Locale.ROOT);
        if (redactedCheck.contains("sensitive notification content hidden")) {
            return;
        }

        String appLabel = pkg;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence lbl = pm.getApplicationLabel(ai);
            if (lbl != null && lbl.length() > 0) appLabel = lbl.toString();
        } catch (Exception ignored) {}

        long ts = sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis();
        String lower = (title + " " + text).toLowerCase();
        String pkgLower = pkg.toLowerCase();
        if (lower.contains("missed call") || lower.contains("missed voice call")
                || (pkgLower.contains("dialer") && lower.contains("missed"))) {
            appLabel = "Missed Call";
        }
        DropLaneService.postPhoneNotification(this, appLabel, title, text, ts);
    }
}
