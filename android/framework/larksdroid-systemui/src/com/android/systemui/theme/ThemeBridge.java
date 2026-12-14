/* Copyright 2026 Droidloom. SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.systemui.theme;

import android.content.ContentResolver;
import android.content.Context;
import android.content.om.FabricatedOverlay;
import android.content.om.OverlayManager;
import android.content.om.OverlayManagerTransaction;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import java.io.PrintWriter;
import java.util.Iterator;
import org.json.JSONObject;

/**
 * Applies Larks's Monet SPEC_2026 palette (written by larksdroid-supervisor to
 * Settings.Secure.larksdroid_monet_palette) as a single FabricatedOverlay on
 * android:color/system_* so Material You Android apps match the host shell.
 */
public final class ThemeBridge {
    private static final String TAG = "LarksDroidTheme";
    private static final String SETTING = "larksdroid_monet_palette";
    private static final String OVERLAY_NAME = "larks_monet";

    private final Context context;
    private final ContentObserver observer;
    private volatile String lastApplied;
    private volatile int appliedCount;

    public ThemeBridge(Context context) {
        this.context = context;
        this.observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) {
                apply();
            }
        };
    }

    public void start() {
        ContentResolver resolver = context.getContentResolver();
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(SETTING), false, observer, UserHandle.USER_SYSTEM);
        apply();
    }

    public void close() {
        context.getContentResolver().unregisterContentObserver(observer);
    }

    private void apply() {
        String raw = Settings.Secure.getStringForUser(
                context.getContentResolver(), SETTING, UserHandle.USER_SYSTEM);
        if (raw == null || raw.isEmpty() || raw.equals(lastApplied)) return;
        OverlayManager overlays = context.getSystemService(OverlayManager.class);
        if (overlays == null) return;
        try {
            JSONObject json = new JSONObject(raw);
            FabricatedOverlay.Builder builder = new FabricatedOverlay.Builder(
                    context.getPackageName(), OVERLAY_NAME, "android");
            int count = 0;
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                if (!name.startsWith("system_")) continue;
                int argb = (int) json.getLong(name);
                builder.setResourceValue(
                        "android:color/" + name, TypedValue.TYPE_INT_COLOR_ARGB8, argb);
                count++;
            }
            if (count == 0) return;
            FabricatedOverlay overlay = builder.build();
            OverlayManagerTransaction tx = new OverlayManagerTransaction.Builder()
                    .registerFabricatedOverlay(overlay)
                    .setEnabled(overlay.getIdentifier(), true, UserHandle.USER_SYSTEM)
                    .build();
            overlays.commit(tx);
            lastApplied = raw;
            appliedCount = count;
            Log.i(TAG, "applied " + count + " Monet colors");
        } catch (Exception error) {
            Log.w(TAG, "unable to apply Monet palette", error);
        }
    }

    public void dump(PrintWriter out) {
        out.println("monetColorsApplied=" + appliedCount);
    }
}
