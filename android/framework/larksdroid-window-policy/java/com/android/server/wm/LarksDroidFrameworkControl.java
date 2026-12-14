/* Copyright 2026 Droidloom. SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.server.wm;

import android.content.BroadcastReceiver;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.provider.Settings;
import android.util.Slog;
import com.android.internal.widget.LockPatternUtils;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Android API glue. Rust owns authenticated native transport, framing and event coalescing. */
public final class LarksDroidFrameworkControl {
    public static final String BUILD_ABI = "LARKSDROID_FRAMEWORK_CONTROL_ABI=1;";
    private static final LarksDroidFrameworkStartup STARTUP = new LarksDroidFrameworkStartup();
    private final ActivityTaskManagerService service;
    private final LarksDroidTaskBackend backend;
    private boolean started;
    LarksDroidFrameworkControl(ActivityTaskManagerService service, LarksDroidTaskBackend backend) {
        this.service = service; this.backend = backend;
        STARTUP.attach(this::startInstance);
    }
    public static void start() {
        STARTUP.policyReady();
    }
    private synchronized void startInstance() {
        if (started) return;
        if (!LarksDroidFrameworkNative.start()) throw new IllegalStateException("Framework native listener unavailable");
        configure();
        LarksDroidCredential.register(service.mContext);
        BroadcastReceiver changes = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) { LarksDroidFrameworkNative.catalogChanged(); }
        };
        IntentFilter packages = new IntentFilter();
        for (String action : new String[] {Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED,
                Intent.ACTION_PACKAGE_CHANGED, Intent.ACTION_PACKAGE_REPLACED}) packages.addAction(action);
        packages.addDataScheme("package");
        service.mContext.registerReceiver(changes, packages, Context.RECEIVER_NOT_EXPORTED);
        IntentFilter configuration = new IntentFilter();
        for (String action : new String[] {Intent.ACTION_LOCALE_CHANGED, Intent.ACTION_USER_UNLOCKED,
                Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE, Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE,
                Intent.ACTION_PACKAGES_SUSPENDED, Intent.ACTION_PACKAGES_UNSUSPENDED}) configuration.addAction(action);
        service.mContext.registerReceiver(changes, configuration, Context.RECEIVER_NOT_EXPORTED);
        Thread worker = new Thread(this::serve, "LarksDroidRPC");
        worker.setDaemon(true); worker.start(); started = true;
        SystemProperties.set("sys.larksdroid.framework_ready", "1");
        Slog.i("LarksDroidRPC", BUILD_ABI + " launch/catalog ready");
    }
    /**
     * Before any task exists: a task created on a fullscreen display stays fullscreen until the
     * display turns freeform, which then gives it Android's default freeform bounds.
     */
    private void configure() {
        Context context = service.mContext;
        Settings.Global.putInt(context.getContentResolver(), "force_resizable_activities", 1);
        new LockPatternUtils(context).setLockScreenDisabled(true, 0);
        Settings.System.putIntForUser(context.getContentResolver(), "screen_off_timeout", Integer.MAX_VALUE, 0);
        // Up to the host's rate, down to the lowest mode: SurfaceFlinger
        // picks per content and Larks's refresh rate follows its choice.
        Settings.System.putFloatForUser(context.getContentResolver(), "peak_refresh_rate", Float.POSITIVE_INFINITY, 0);
        Settings.System.putFloatForUser(context.getContentResolver(), "min_refresh_rate", 0f, 0);
        // The host's name, given by the supervisor at each start (identity.rs).
        String name = SystemProperties.get("ro.larksdroid.device_name");
        if (!name.isEmpty()) Settings.Global.putString(context.getContentResolver(), Settings.Global.DEVICE_NAME, name);
        service.mWindowManager.setWindowingMode(0, android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM);
        // The host turns the display; fullscreen tasks must not turn it for
        // their activities' requested orientation. The host follows those.
        service.mWindowManager.setIgnoreOrientationRequest(0, true);
    }
    /**
     * Some apps read the density and font scale once per process and ignore later changes.
     * Visible app activities restart their process with saved state, as Android does for size
     * compat, and cached processes die so the next open starts fresh. Foreground services stay.
     */
    private void restartForSize() {
        synchronized (service.mGlobalLock) {
            service.mRootWindowContainer.forAllActivities(activity -> {
                if (activity.app == null || activity.app.isPersistent() || !activity.isVisibleRequested()
                        || activity.isActivityTypeHome()
                        || (activity.info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return;
                activity.restartProcessIfVisible();
            });
        }
        service.mAmInternal.killAllBackgroundProcessesExcept(-1, ActivityManager.PROCESS_STATE_HOME);
    }
    private void serve() {
        while (true) {
            byte[] bytes = LarksDroidFrameworkNative.next();
            if (bytes == null) {
                Slog.w("LarksDroidRPC", "Framework receiver unavailable; retrying");
                SystemClock.sleep(1000); continue;
            }
            boolean success = false;
            String result;
            try {
                int op = ((bytes[0] & 255) << 8) | (bytes[1] & 255);
                JSONObject request = new JSONObject(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_8));
                if (request.optInt("user", -1) != 0) throw new IllegalArgumentException("Only Android user 0 is supported");
                result = dispatch(op, request); success = true;
            } catch (Exception error) {
                result = error.getClass().getSimpleName() + ": " + error.getMessage();
            }
            LarksDroidFrameworkNative.reply(result.getBytes(StandardCharsets.UTF_8), success);
        }
    }
    private static String packageOf(JSONObject request) throws Exception {
        String name = request.getString("package");
        if (!name.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) throw new IllegalArgumentException("Invalid package");
        return name;
    }
    private String dispatch(int op, JSONObject request) throws Exception {
        switch (op) {
            case 1: {
                String owner = request.getString("package");
                ComponentName component = null;
                if (request.has("component")) {
                    component = ComponentName.unflattenFromString(request.getString("component"));
                    if (component == null) throw new IllegalArgumentException("Invalid component");
                }
                if (!owner.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
                        || (component != null && !owner.equals(component.getPackageName())))
                    throw new IllegalArgumentException("Invalid launcher identity");
                Rect bounds = null;
                if (request.has("width") || request.has("height")) {
                    int width = request.getInt("width"), height = request.getInt("height");
                    if (width <= 0 || height <= 0 || width > 16384 || height > 16384)
                        throw new IllegalArgumentException("Invalid launch bounds");
                    bounds = new Rect(0, 0, width, height);
                }
                service.mContext.getSystemService(PowerManager.class).wakeUp(
                        SystemClock.uptimeMillis(), 1, "larksdroid:launch");
                service.mWindowManager.dismissKeyguard(null, null);
                // Explicit resolution launches retain the old launcher's -S behavior.
                // Ordinary reopens keep Android's task and activity reuse semantics.
                if (bounds != null) ActivityManager.getService().forceStopPackage(owner, 0);
                return backend.launch(owner, component, 0, bounds);
            }
            case 2: {
                int dpi = request.getInt("dpi");
                if (dpi < 72) throw new IllegalArgumentException("Invalid display density");
                // The size is the density alone: a font scale left from Android's settings goes.
                boolean changed = Settings.System.getFloatForUser(
                        service.mContext.getContentResolver(), Settings.System.FONT_SCALE, 1f, 0) != 1f;
                if (changed) {
                    Settings.System.putFloatForUser(
                            service.mContext.getContentResolver(), Settings.System.FONT_SCALE, 1f, 0);
                    service.updateFontScaleIfNeeded(0);
                }
                if (service.mWindowManager.getBaseDisplayDensity(0) != dpi) {
                    service.mWindowManager.setForcedDisplayDensityForUser(0, dpi, 0);
                    changed = true;
                }
                if (changed) restartForSize();
                return "dpi=" + dpi;
            }
            case 3: return LarksDroidApplicationCatalog.listApplications(service.mContext, 0).toString();
            case 4: {
                JSONArray components = request.getJSONArray("components");
                if (components.length() == 0 || components.length() > 32)
                    throw new IllegalArgumentException("Invalid icon batch size");
                int size = request.getInt("size");
                if (size < 16 || size > 512) throw new IllegalArgumentException("Invalid icon size");
                if ((long) size * size * components.length() > 1048576)
                    throw new IllegalArgumentException("Icon batch exceeds pixel budget");
                JSONObject icons = new JSONObject();
                for (int i = 0; i < components.length(); i++) {
                    String name = components.getString(i);
                    try { icons.put(name, LarksDroidApplicationCatalog.renderIcon(
                            service.mContext, 0, ComponentName.unflattenFromString(name), size)); }
                    catch (Exception error) { /* Package removal can race a batch; retry after its event. */ }
                }
                return icons.toString();
            }
            case 5: return LarksDroidPackageControl.details(service.mContext, packageOf(request)).toString();
            case 6: return LarksDroidPackageControl.act(
                    service.mContext, backend, packageOf(request), request.getString("action"));
            case 7: {
                JSONObject display = new JSONObject();
                display.put("dpi", service.mWindowManager.getBaseDisplayDensity(0));
                display.put("initial_dpi", service.mWindowManager.getInitialDisplayDensity(0));
                return display.toString();
            }
            case 8: return LarksDroidMediaScan.queue(service.mContext, request.getJSONArray("paths"));
            case 9: return LarksDroidCredential.hostLocked(service.mContext, request.getBoolean("locked"));
            case 10: return LarksDroidCredential.received(service.mContext, request.getString("password"));
            case 11: return LarksDroidCredential.answer(service.mContext, request.getLong("id"),
                    request.getBoolean("confirmed"));
            case 12: return LarksDroidCredential.chosen(request.getLong("id"));
            case 13: {
                // The host's copy chip and screenshot shelf: text, or a picture in a shared
                // folder, in Android's own share sheet.
                Intent send;
                if (request.has("image")) {
                    send = shareImage(service.mContext, request.getString("image"),
                            request.getString("mime"));
                } else {
                    String text = request.getString("text");
                    if (text.isEmpty() || text.length() > 16384) throw new IllegalArgumentException("Invalid share text");
                    send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text);
                }
                service.mContext.getSystemService(PowerManager.class).wakeUp(
                        SystemClock.uptimeMillis(), 1, "larksdroid:share");
                service.mWindowManager.dismissKeyguard(null, null);
                Intent chooser = Intent.createChooser(send, null);
                if (request.has("image")) {
                    // Started on behalf of MediaProvider, which owns the picture: the system's
                    // own grants are refused ("use startActivityAsCaller() instead"), so the
                    // share sheet could not show it nor hand it on.
                    android.content.pm.ProviderInfo media = service.mContext.getPackageManager()
                            .resolveContentProvider(android.provider.MediaStore.AUTHORITY, 0);
                    if (media == null) throw new IllegalStateException("No MediaProvider");
                    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    chooser.collectExtraIntentKeys(true);
                    service.mAmInternal.addCreatorToken(chooser, media.packageName);
                    return backend.launch(chooser, "android", 0, null, media.packageName,
                            media.applicationInfo.uid);
                }
                // As startActivity does for an app: without a creator token on the nested
                // ACTION_SEND, intent-redirect hardening refuses the chooser's start of the
                // picked app (INTENT_REDIRECT_EXCEPTION_MISSING_OR_INVALID_TOKEN).
                chooser.collectExtraIntentKeys(true);
                service.mAmInternal.addCreatorToken(chooser, "android");
                // IntentResolver requires a launching package.
                return backend.launch(chooser, "android", 0, null, "android");
            }
            default: throw new IllegalArgumentException("Unknown framework operation");
        }
    }

    /**
     * ACTION_SEND for a picture in a shared folder: MediaProvider scans it (the host wrote it
     * below its FUSE layer) and names its content URI, which the picked app may read.
     */
    private static Intent shareImage(Context context, String path, String mime) {
        if (!path.startsWith("/storage/emulated/0/") || path.length() > 4096 || path.indexOf('\0') >= 0
                || path.contains("/../") || path.endsWith("/..") || path.contains("/./"))
            throw new IllegalArgumentException("Invalid shared-storage path");
        if (!mime.equals("image/png") && !mime.equals("image/jpeg") && !mime.equals("image/webp"))
            throw new IllegalArgumentException("Invalid share type");
        android.os.Bundle scanned = context.getContentResolver().call(
                android.provider.MediaStore.AUTHORITY, "scan_file", path, null);
        android.net.Uri uri = scanned == null ? null
                : scanned.getParcelable(Intent.EXTRA_STREAM, android.net.Uri.class);
        if (uri == null) throw new IllegalStateException("MediaProvider did not index the picture");
        // As SystemUI's ActionIntentCreator.createShare, read-only: the URI as data and in
        // ClipData too, so the grant reaches the share sheet, which then shows the picture.
        Intent send = new Intent(Intent.ACTION_SEND).setDataAndType(uri, mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(new android.content.ClipData(new android.content.ClipDescription(
                "content", new String[] {android.content.ClipDescription.MIMETYPE_TEXT_PLAIN}),
                new android.content.ClipData.Item(uri)));
        return send;
    }
}
