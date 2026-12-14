package com.android.larksdroid.ime;

import android.inputmethodservice.InputMethodService;
import com.android.larksdroid.runtime.HostChannel;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import org.json.JSONObject;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** No Android keyboard window: the host owns the input panel. */
public final class HostInputMethod extends InputMethodService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private volatile HostChannel socket;
    private volatile boolean stopped;
    private Thread reader;
    private long session;
    private long showRequest;
    private int currentTask;
    private boolean composing;
    private JSONObject state;
    private final EditorVisibility visibility = new EditorVisibility();
    private int hostInsetPx;
    private View insetView;

    @Override public void onCreate() {
        super.onCreate();
        reader = new Thread(this::connect, "larksdroid-ime");
        reader.start();
    }

    @Override public boolean onEvaluateFullscreenMode() { return false; }
    @Override public boolean onEvaluateInputViewShown() { return hostInsetPx > 0; }
    @Override public View onCreateInputView() {
        View view = new View(this);
        view.setBackgroundColor(0);
        view.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, hostInsetPx)));
        insetView = view;
        return view;
    }

    @Override public void onComputeInsets(Insets outInsets) {
        super.onComputeInsets(outInsets);
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION;
        outInsets.touchableRegion.setEmpty();
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!visibility.isVisible() && hostInsetPx == 0) {
                return false;
            }
            event.startTracking();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (!visibility.isVisible() && hostInsetPx == 0) {
                return false;
            }
            if (event.isTracking() && !event.isCanceled()) {
                hideWindow();
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void applyHostInset(int px) {
        int clamped = Math.max(0, px);
        if (clamped == hostInsetPx) return;
        hostInsetPx = clamped;
        if (insetView != null) {
            ViewGroup.LayoutParams lp = insetView.getLayoutParams();
            if (lp == null) {
                lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, clamped));
            } else {
                lp.height = Math.max(1, clamped);
            }
            insetView.setLayoutParams(lp);
            insetView.requestLayout();
        }
        updateInputViewShown();
        if (clamped > 0) {
            showWindow(true);
        } else {
            super.hideWindow();
        }
    }

    @Override public boolean onShowInputRequested(int flags, boolean configChange) {
        android.util.Log.i("LarksDroidIME", "show request configChange=" + configChange);
        showRequest++;
        visibility.show(getCurrentInputEditorInfo() != null
                && getCurrentInputEditorInfo().inputType != InputType.TYPE_NULL);
        publish(visibility.isVisible());
        return hostInsetPx > 0;
    }

    @Override public void hideWindow() {
        // onWindowHidden is conditional on an Android window having been
        // visible. Our headless method has none, but receives hideWindow for
        // the framework's hideSoftInput request just like a graphical IME.
        visibility.hide();
        publish(false);
        android.util.Log.i("LarksDroidIME", "hide input panel");
        super.hideWindow();
    }

    @Override public void onStartInput(EditorInfo editor, boolean restarting) {
        int task = editor == null || editor.extras == null ? 0
                : editor.extras.getInt("com.android.larksdroid.ime.task", 0);
        int inputType = editor == null ? 0 : editor.inputType;
        boolean editable = inputType != InputType.TYPE_NULL;
        if (task > 0) {
            currentTask = task;
        } else if (!restarting) {
            currentTask = 0;
        }
        android.util.Log.i("LarksDroidIME", "start input restarting=" + restarting
                + " editable=" + editable + " task=" + currentTask + " rawTask=" + task);
        super.onStartInput(editor, restarting);
        session++;
        composing = false;
        visibility.start(editable, restarting);
        publish(visibility.isVisible());
        publishSurrounding();
    }

    @Override public void onUpdateSelection(int oldSelStart, int oldSelEnd,
            int newSelStart, int newSelEnd, int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        publishSurrounding();
    }

    /** Characters of text around the cursor the host keyboard is told. */
    private static final int SURROUNDING_BEFORE = 400;
    private static final int SURROUNDING_AFTER = 48;
    private static final int SURROUNDING_SELECTED = 400;

    private static boolean isPassword(int inputType) {
        int klass = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (klass == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        return klass == InputType.TYPE_CLASS_NUMBER
                && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    /**
     * The text around the cursor, for the host keyboard's suggestions: it
     * follows the cursor to the word there, as Gboard does. Never for
     * passwords.
     */
    private void publishSurrounding() {
        try {
            if (state == null || !state.optBoolean("active")) return;
            EditorInfo editor = getCurrentInputEditorInfo();
            InputConnection connection = getCurrentInputConnection();
            if (editor == null || connection == null || isPassword(editor.inputType)) return;
            CharSequence before = connection.getTextBeforeCursor(SURROUNDING_BEFORE, 0);
            CharSequence after = connection.getTextAfterCursor(SURROUNDING_AFTER, 0);
            CharSequence selected = connection.getSelectedText(0);
            if (before == null || after == null) return;
            if (selected != null && selected.length() > SURROUNDING_SELECTED) {
                selected = selected.subSequence(0, SURROUNDING_SELECTED);
            }
            JSONObject surrounding = new JSONObject()
                    .put("session", session)
                    .put("before", before.toString())
                    .put("selected", selected == null ? "" : selected.toString())
                    .put("after", after.toString());
            sendLine(new JSONObject().put("surrounding", surrounding));
        } catch (Exception error) {
            android.util.Log.w("LarksDroidIME", "Unable to publish surrounding text", error);
        }
    }

    @Override public void onFinishInput() {
        android.util.Log.i("LarksDroidIME", "finish input");
        visibility.finish();
        publish(false);
        composing = false;
        super.onFinishInput();
    }

    private void publish(boolean active) {
        try {
            EditorInfo editor = getCurrentInputEditorInfo();
            int rawTask = editor == null || editor.extras == null ? 0
                    : editor.extras.getInt("com.android.larksdroid.ime.task", 0);
            int task = rawTask > 0 ? rawTask : currentTask;
            state = new JSONObject().put("session", session).put("active", active && task > 0)
                    .put("show_request", showRequest)
                    .put("task", active ? task : 0)
                    .put("input_type", editor == null ? 0 : editor.inputType);
            sendState();
        } catch (Exception error) {
            android.util.Log.w("LarksDroidIME", "Unable to publish editor lifecycle", error);
        }
    }

    private void sendState() {
        if (state == null) return;
        sendLine(state);
    }

    private void sendLine(JSONObject line) {
        if (stopped) return;
        final byte[] bytes = (line.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        final HostChannel target = socket;
        if (target == null) return;
        writes.execute(() -> {
            try { target.getOutputStream().write(bytes); }
            catch (Exception error) { close(target); }
        });
    }

    private void connect() {
        while (!stopped) {
            try (HostChannel client = HostChannel.open(HostChannel.TEXT_INPUT)) {
                socket = client;
                main.post(this::sendState);
                InputStream input = client.getInputStream();
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                int value;
                while (!stopped && (value = input.read()) >= 0) {
                    if (value == '\n') {
                        JSONObject edit = new JSONObject(line.toString("UTF-8"));
                        line.reset();
                        main.post(() -> apply(edit));
                    } else {
                        if (line.size() >= 16384) throw new java.io.IOException("oversized edit");
                        line.write(value);
                    }
                }
            } catch (Exception error) {
                // Reconnect only after transport loss, never poll editor state.
            } finally { socket = null; }
            if (!stopped) {
                try { Thread.sleep(1000); }
                catch (InterruptedException error) { return; }
            }
        }
    }

    private void apply(JSONObject edit) {
        if (edit.has("inset")) {
            applyHostInset(edit.optInt("inset", 0));
            return;
        }
        if (state == null || !state.optBoolean("active")
                || edit.optLong("session", -1) != session) return;
        if (edit.optBoolean("dismiss")) {
            // Host dismissal is not Back, Done, or forced focus loss. Tell
            // Android's IMMS so the app's requested IME visibility is reset;
            // tapping the same focused editor can then request it again.
            if (!visibility.dismissFromHost(edit.optLong("show_request", -1), showRequest)) return;
            composing = false;
            InputConnection current = getCurrentInputConnection();
            if (current != null) current.finishComposingText();
            publish(false);
            requestHideSelf(0);
            android.util.Log.i("LarksDroidIME", "host dismissed input panel session=" + session);
            return;
        }
        InputConnection connection = getCurrentInputConnection();
        if (connection == null) return;
        connection.beginBatchEdit();
        try {
            int beforeBytes = edit.optInt("before");
            int afterBytes = edit.optInt("after");
            if (beforeBytes != 0 || afterBytes != 0) {
                if (composing) connection.setComposingText("", 1);
                connection.finishComposingText();
                composing = false;
            }
            int before = beforeBytes == 0 ? 0 : ByteOffsets.utf16Length(
                    connection.getTextBeforeCursor(4096, 0), beforeBytes, true);
            int after = afterBytes == 0 ? 0 : ByteOffsets.utf16Length(
                    connection.getTextAfterCursor(4096, 0), afterBytes, false);
            if (before < 0 || after < 0) return;
            if (before != 0 || after != 0) connection.deleteSurroundingText(before, after);
            if (edit.has("commit")) {
                connection.commitText(edit.optString("commit"), 1);
                composing = false;
            }
            if (edit.has("preedit")) {
                String preedit = edit.optString("preedit");
                if (!preedit.isEmpty() || composing) connection.setComposingText(preedit, 1);
                composing = !preedit.isEmpty();
                if (!composing) connection.finishComposingText();
            }
        } finally { connection.endBatchEdit(); }
    }

    private static void close(HostChannel client) {
        if (client != null) try { client.close(); } catch (Exception ignored) { }
    }

    @Override public void onDestroy() {
        stopped = true;
        close(socket);
        reader.interrupt();
        writes.shutdownNow();
        super.onDestroy();
    }
}
