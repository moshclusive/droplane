package com.moshclusive.droplane;

import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

@TargetApi(24)
public class SendLinkTileService extends TileService {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public void onStartListening() {
        super.onStartListening();
        try {
            Tile tile = getQsTile();
            if (tile != null) {
                tile.setLabel("DropLane Send");
                tile.setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher));
                tile.setState(Tile.STATE_INACTIVE);
                tile.updateTile();
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onClick() {
        super.onClick();
        if (isLocked()) {
            try {
                unlockAndRun(this::sendClipboardToPc);
                return;
            } catch (Exception ignored) {}
        }
        sendClipboardToPc();
    }

    private void sendClipboardToPc() {
        String text = null;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence cs = cd.getItemAt(0).coerceToText(this);
                    if (cs != null) text = cs.toString().trim();
                }
            }
        } catch (Exception ignored) {}

        if (text == null || text.isEmpty()) {
            showToast("Clipboard is empty");
            return;
        }

        DropLaneService svc = DropLaneService.getInstance();
        if (svc != null) {
            svc.sendChatMessage(text);
            if (DropLaneService.pcUrl == null || DropLaneService.pcUrl.trim().isEmpty()) {
                showToast("PC offline — saved to send later");
            }
        } else {
            DropLaneService.savePendingText(this, text);
            showToast("PC offline — saved to send later");
        }
    }

    private void showToast(final String msg) {
        mainHandler.post(() -> {
            try {
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        });
    }
}
