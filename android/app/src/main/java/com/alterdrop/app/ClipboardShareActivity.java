package com.alterdrop.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

public class ClipboardShareActivity extends Activity {
    private TransferService service;
    private boolean bound = false;
    private boolean handled = false;
    private boolean hasFocus = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((TransferService.LocalBinder) binder).getService();
            bound = true;
            trySendClipboard();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent svc = new Intent(this, TransferService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
        bindService(svc, conn, Context.BIND_AUTO_CREATE);

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!handled) {
                    handled = true;
                    finish();
                }
            }
        }, 4000);
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        hasFocus = focus;
        if (focus) {
            trySendClipboard();
        }
    }

    private void trySendClipboard() {
        if (handled || !hasFocus || service == null) return;
        handled = true;

        String clipText = "";
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (cs != null) clipText = cs.toString();
            }
        } catch (Exception ignored) {}

        final String textToSend = clipText;
        if (textToSend.trim().isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                final JSONObject res = service.sendText(textToSend, "");
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (res.optBoolean("ok")) {
                            Toast.makeText(ClipboardShareActivity.this, "Clipboard sent to PC!", Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(ClipboardShareActivity.this, res.optString("error", "No PC connected"), Toast.LENGTH_SHORT).show();
                        }
                        finish();
                    }
                });
            }
        }).start();
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            unbindService(conn);
            bound = false;
        }
        super.onDestroy();
    }
}
