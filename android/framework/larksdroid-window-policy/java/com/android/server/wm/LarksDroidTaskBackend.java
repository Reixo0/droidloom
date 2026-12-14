/* Copyright 2026 Droidloom. SPDX-License-Identifier: GPL-3.0-or-later */
package com.android.server.wm;

import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.view.WindowManager.TRANSIT_CHANGE;
import static android.view.WindowManager.TRANSIT_TO_BACK;
import static android.view.WindowManager.TRANSIT_TO_FRONT;
import static android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.WaitResult;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemProperties;
import android.os.SystemClock;
import android.util.Slog;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Framework-owned task publication. No task-list Binder calls or child processes. */
final class LarksDroidTaskBackend {
    static final boolean ENABLED = SystemProperties.getBoolean(
            "ro.vendor.larksdroid.surfaceflinger_tasks", false);
    private static final String TAG = "LarksDroidTasks";
    private final ActivityTaskManagerService mService;
    private final Handler mWorker;
    // Accessed only under mService.mGlobalLock.
    private final IdentityHashMap<Task, Long> mIncarnations = new IdentityHashMap<>();
    // The task in front when each task was created, under mService.mGlobalLock.
    private final IdentityHashMap<Task, Task> mCreatedOver = new IdentityHashMap<>();
    private final IdentityHashMap<WaitResult, ActivityRecord> mLaunches = new IdentityHashMap<>();
    // A new system_server in the same boot must not reuse earlier incarnations.
    private long mNextIncarnation = SystemClock.elapsedRealtimeNanos();
    private Task mHostFocused;
    // The density the host expects to give the next window; 0 is the display's own.
    private int mNewTaskDensity;
    // Tasks with a shown FLAG_KEEP_SCREEN_ON window, as of the last surface placement.
    private final IdentityHashMap<Task, Boolean> mKeepScreenOn = new IdentityHashMap<>();
    private final IdentityHashMap<Task, Boolean> mPlacedKeepScreenOn = new IdentityHashMap<>();
    // Host resizes Android has not applied yet, under mService.mGlobalLock. A
    // resize queued behind a running transition changes the bounds later
    // without any task-stack notification; input must follow it.
    private final IdentityHashMap<Task, Rect> mResizing = new IdentityHashMap<>();
    // The windowing mode the host's window gives each task, under
    // mService.mGlobalLock. Android re-resolves a task's mode when an activity
    // starts in it (TaskLaunchParamsModifier inherits the freeform launch mode
    // and the manifest's layout bounds), while the host window keeps its size
    // and sends nothing: the mode is put back.
    private final IdentityHashMap<Task, Integer> mHostModes = new IdentityHashMap<>();
    private long mResizeDeadline;
    // Tasks the host closed, with the time they are removed at the latest,
    // under mService.mGlobalLock: removed once their activities have stopped.
    private final IdentityHashMap<Task, Long> mClosing = new IdentityHashMap<>();
    private static final long CLOSE_TIMEOUT_MS = 1000;
    // Set by snapshot() on mWorker: a resize is still pending.
    private boolean mResizePending;
    // Accessed only on mWorker. Background tasks retain their existing host window.
    private final IdentityHashMap<Task, Snapshot> mPublished = new IdentityHashMap<>();
    private final IdentityHashMap<Task, Snapshot> mInputPublished = new IdentityHashMap<>();
    private long mEpoch;
    private Task mFocused;
    private final Runnable mReconcile = this::reconcile;
    private final Runnable mHealth = this::checkConnection;

    private static final class Snapshot {
        final Task token;
        final int id, user, display, parent, orientation, bars;
        final long incarnation;
        final String owner;
        final boolean ready, focused, hostFocused, keepScreenOn;
        final Rect bounds;
        final IBinder inputToken;
        Snapshot(Task task, long incarnation, boolean hostFocused, boolean keepScreenOn,
                Task createdOver, int lastParent) {
            token = task; id = task.mTaskId; user = task.mUserId;
            display = task.getDisplayId(); this.incarnation = incarnation;
            owner = task.realActivity == null ? null : task.realActivity.getPackageName();
            ActivityRecord top = task.getTopNonFinishingActivity();
            bounds = new Rect(task.getBounds());
            inputToken = top == null || top.isNoDisplay() || bounds.isEmpty() ? null
                    : top.getInputApplicationHandle(false).token;
            ready = task.isVisibleRequested() && top != null && !top.isNoDisplay();
            orientation = top == null ? 0 : hostOrientation(top.getRequestedOrientation());
            bars = hostHiddenBars(top == null ? null : top.findMainWindow());
            focused = task.isFocused();
            this.hostFocused = hostFocused;
            this.keepScreenOn = keepScreenOn;
            // As on Android, a task that does not cover the one it opened over,
            // such as a dialog, leaves that task running: the host gets it as
            // the window's parent. Only when that task's app started it, so a
            // launch from the host is never a dialog of the app it replaces.
            // A finished dialog keeps its parent until its window goes, so
            // the host hands the front back to that task.
            ActivityRecord root = task.getRootActivity();
            parent = top == null ? lastParent
                    : top.occludesParent() || root == null || createdOver == null
                    || !createdOver.isAttached() || root.launchedFromUid != createdOver.effectiveUid
                    ? 0 : createdOver.mTaskId;
        }
        long[] publish(boolean activate) {
            return LarksDroidTaskNative.registerTask(id, incarnation, user, display, owner, activate,
                    keepScreenOn, parent, orientation, bars);
        }
        boolean sameInput(Snapshot other) {
            return other != null && incarnation == other.incarnation && display == other.display
                    && inputToken == other.inputToken && bounds.equals(other.bounds);
        }
        boolean publishInput() {
            return inputToken != null && LarksDroidInputNative.publish(
                    id, incarnation, display, bounds, inputToken);
        }
    }

    /**
     * The host bars a task's main window asks to hide (immersive mode): bit 0 the
     * status bar, bit 1 the navigation bar (larksdroid_larks_protocol SYSTEM_BAR_*).
     */
    static int hostHiddenBars(WindowState window) {
        final int hidden = LarksDroidSystemBarInsets.hiddenBars(window);
        return ((hidden & android.view.WindowInsets.Type.statusBars()) != 0 ? 1 : 0)
                | ((hidden & android.view.WindowInsets.Type.navigationBars()) != 0 ? 2 : 0);
    }

    /**
     * The host's orientation for an activity's requested one, as Android
     * turns a phone's display for its front activity: 0 follows the host's
     * rotation lock or sensor, 1 portrait, 2 landscape on a fixed side,
     * 3 landscape on the sensor's side, 4 the sensor despite the lock,
     * 5 keeps the current one (larks_orientation_manager_v1).
     */
    static int hostOrientation(int requested) {
        switch (requested) {
            case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_NOSENSOR:
                return 1;
            case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
                return 2;
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
                return 3;
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR:
            case ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR:
                return 4;
            case ActivityInfo.SCREEN_ORIENTATION_LOCKED:
                return 5;
            default:
                return 0;
        }
    }

    LarksDroidTaskBackend(ActivityTaskManagerService service) {
        mService = service;
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mWorker = new Handler(thread.getLooper());
        new LarksDroidFrameworkControl(service, this);
        schedule();
        mWorker.postDelayed(mHealth, 5000);
        // This receiver sleeps in native socket I/O at idle. It never performs
        // publication or holds WMS's lock while waiting/acknowledging records.
        new Thread(this::receiveCommands, TAG + "Control").start();
    }

    // Notification hooks may run under WMS locks: only enqueue/coalesce here.
    void schedule() {
        mWorker.removeCallbacks(mReconcile);
        mWorker.post(mReconcile);
    }

    /**
     * Surface placement of the default display visits a window. Android keeps
     * the screen on while a shown window has FLAG_KEEP_SCREEN_ON; here that is
     * per task, and the host keeps its displays on while the task's window is
     * visible there. Android's obscuring order is ignored: the host knows
     * which windows are seen.
     */
    void placeWindow(WindowState window) {
        if ((window.mAttrs.flags & FLAG_KEEP_SCREEN_ON) == 0 || !window.mHasSurface
                || !window.isDisplayed()) return;
        final Task task = window.getTask();
        if (task != null) mPlacedKeepScreenOn.put(task, Boolean.TRUE);
    }

    /** Surface placement ended: republish when a task's keep-screen-on changed. */
    void windowsPlaced() {
        if (!mPlacedKeepScreenOn.keySet().equals(mKeepScreenOn.keySet())) {
            mKeepScreenOn.clear();
            mKeepScreenOn.putAll(mPlacedKeepScreenOn);
            schedule();
        }
        mPlacedKeepScreenOn.clear();
    }

    void launchCompleted(WaitResult result, ActivityRecord record) {
        if (mLaunches.containsKey(result)) mLaunches.put(result, record);
    }

    private Snapshot snapshot(Task task) {
        Long incarnation = mIncarnations.get(task);
        if (incarnation == null) {
            if (mNextIncarnation == Long.MAX_VALUE) throw new IllegalStateException("Task epoch exhausted");
            incarnation = ++mNextIncarnation;
            mIncarnations.put(task, incarnation);
        }
        Snapshot published = mPublished.get(task);
        return new Snapshot(task, incarnation, task == mHostFocused, mKeepScreenOn.containsKey(task),
                mCreatedOver.get(task), published == null ? 0 : published.parent);
    }

    private ArrayList<Snapshot> snapshot() {
        ArrayList<Snapshot> tasks = new ArrayList<>();
        IdentityHashMap<Task, Boolean> live = new IdentityHashMap<>();
        synchronized (mService.mGlobalLock) {
            if (mHostFocused != null && !mHostFocused.isFocused()) mHostFocused = null;
            mService.mRootWindowContainer.forAllLeafTasks(task -> {
                if (task.mTaskId > 0 && task.mUserId == 0 && task.getDisplayId() == 0
                        && task.isActivityTypeStandard() && task.realActivity != null) {
                    live.put(task, true);
                    tasks.add(snapshot(task));
                }
            }, true);
            mIncarnations.keySet().retainAll(live.keySet());
            mCreatedOver.keySet().retainAll(live.keySet());
            mHostModes.keySet().retainAll(live.keySet());
            for (Map.Entry<Task, Integer> entry : new ArrayList<>(mHostModes.entrySet())) {
                final Task root = entry.getKey().getRootTask();
                if (root != null && root.getWindowingMode() != entry.getValue()) {
                    Slog.i(TAG, "Task " + entry.getKey().mTaskId
                            + " left the host's windowing mode; restoring it");
                    setHostWindowingMode(entry.getKey(), entry.getValue());
                }
            }
            mResizing.keySet().retainAll(live.keySet());
            mResizing.entrySet().removeIf(entry -> entry.getKey().getBounds().equals(entry.getValue()));
            if (SystemClock.uptimeMillis() > mResizeDeadline) mResizing.clear();
            mResizePending = !mResizing.isEmpty();
        }
        return tasks;
    }

    private void reconcile() {
        // Copy Android facts first. Rust socket waits never hold the global lock.
        ArrayList<Snapshot> tasks = snapshot();
        IdentityHashMap<Task, Snapshot> live = new IdentityHashMap<>();
        for (Snapshot task : tasks) live.put(task.token, task);
        boolean retry = false;
        // Invalidate input before attempting any potentially deferred graphics
        // retirement. Native dispatch/cancellation runs outside WMS's lock.
        for (Map.Entry<Task, Snapshot> entry : new ArrayList<>(mInputPublished.entrySet())) {
            Snapshot current = live.get(entry.getKey());
            if (current == null || current.inputToken == null) {
                Snapshot old = entry.getValue();
                if (LarksDroidInputNative.retire(old.id, old.incarnation)) mInputPublished.remove(entry.getKey());
                else retry = true;
            }
        }
        for (Snapshot task : tasks) {
            if (task.inputToken == null || task.sameInput(mInputPublished.get(task.token))) continue;
            if (task.publishInput()) mInputPublished.put(task.token, task);
            else retry = true;
        }
        Task focused = null;
        for (Snapshot task : tasks) if (task.focused && task.ready) focused = task.token;
        for (Map.Entry<Task, Snapshot> entry : new ArrayList<>(mPublished.entrySet())) {
            if (!live.containsKey(entry.getKey())) {
                Snapshot task = entry.getValue();
                if (LarksDroidTaskNative.retireTask(task.id, task.incarnation)) {
                    mPublished.remove(entry.getKey());
                } else {
                    // A retiring task must not starve publication of live apps.
                    retry = true;
                }
            }
        }
        for (Snapshot task : tasks) {
            if (!task.ready && !mPublished.containsKey(task.token)) continue;
            if (task.publish(task.focused && task.token != mFocused && !task.hostFocused) != null) {
                mPublished.put(task.token, task);
                if (task.focused) mFocused = task.token;
            }
            else { retry = true; break; }
        }
        if (retry) mWorker.postDelayed(mReconcile, 1000);
        else {
            mFocused = focused;
            // Republish input once Android applies a deferred host resize.
            if (mResizePending) mWorker.postDelayed(mReconcile, 50);
        }
    }

    private void checkConnection() {
        // Health only: enumerate tasks on events or connection changes, never at idle.
        long epoch = LarksDroidTaskNative.epoch();
        if (epoch != mEpoch || epoch == 0) {
            mEpoch = epoch;
            schedule();
        }
        mWorker.postDelayed(mHealth, 5000);
    }

    private void receiveCommands() {
        while (true) {
            long[] command = LarksDroidTaskNative.nextCommand();
            if (command == null) {
                SystemClock.sleep(1000); // reconnect backoff, never an idle task poll
                continue;
            }
            try {
                applyCommand(command);
            } catch (RuntimeException error) {
                Slog.w(TAG, "Rejected host window command for task " + command[1], error);
            } finally {
                // Rejected/stale commands are consumed too. Unacknowledged
                // commands remain retryable if this receiver disconnects.
                LarksDroidTaskNative.acknowledgeCommand(command[0]);
            }
        }
    }

    private void applyCommand(long[] command) {
        if (command.length != 7) return;
        if (command[4] == 7) {
            // For the tasks to come: it names none.
            if (command[1] != 0 || command[2] != 0 || command[3] != 0
                    || (command[5] != 0 && (command[5] < 72 || command[5] > 1280))) return;
            synchronized (mService.mGlobalLock) { mNewTaskDensity = (int) command[5]; }
            return;
        }
        if (command[1] <= 0 || command[1] > Integer.MAX_VALUE
                || command[2] <= 0 || command[3] != 0) return;
        synchronized (mService.mGlobalLock) {
            final Task task = mService.mRootWindowContainer.anyTaskForId((int) command[1],
                    RootWindowContainer.MATCH_ATTACHED_TASK_ONLY);
            if (task == null || !task.isAttached() || task.mUserId != 0
                    || task.getDisplayId() != 0 || !task.isLeafTask()
                    || !task.isActivityTypeStandard() || task.realActivity == null
                    || !Long.valueOf(command[2]).equals(mIncarnations.get(task))) return;
            // On its way out: the host's late focus or show must not revive it.
            if (mClosing.containsKey(task)) return;
            switch ((int) command[4]) {
                case 1:
                    // Host focus implies the window is shown.
                    setHostHidden(task, false);
                    mHostFocused = task;
                    mService.setFocusedTask(task.mTaskId, null /* touchedActivity */);
                    if (!task.isFocused()) mHostFocused = null;
                    break;
                case 2:
                    if (command[5] <= 0 || command[5] > 16384
                            || command[6] <= 0 || command[6] > 16384) return;
                    final Rect bounds = new Rect(0, 0, (int) command[5], (int) command[6]);
                    // A window the host gives the whole screen, as the phone
                    // layout gives every app, is a fullscreen task as on a
                    // phone; it follows the display through rotations.
                    final boolean fills = fillsDisplay(task.getDisplayContent(), bounds);
                    final int mode = fills ? WINDOWING_MODE_FULLSCREEN : WINDOWING_MODE_FREEFORM;
                    mHostModes.put(task, mode);
                    setHostWindowingMode(task, mode);
                    if (fills || task.getBounds().equals(bounds)) break;
                    task.setResizeMode(ActivityInfo.RESIZE_MODE_RESIZEABLE);
                    // Direct call in system_server: preserve ATMS's existing
                    // Shell transition collection, configuration and surface crop.
                    mService.resizeTask(task.mTaskId, bounds, 0 /* RESIZE_MODE_SYSTEM */);
                    if (!task.getBounds().equals(bounds)) {
                        mResizing.put(task, bounds);
                        mResizeDeadline = SystemClock.uptimeMillis() + 3000;
                    }
                    break;
                case 3:
                    closeTask(task);
                    break;
                case 4:
                case 5:
                    if (command[4] == 4) hideTask(task);
                    else setHostHidden(task, false);
                    break;
                case 6:
                    if (command[5] != 0 && (command[5] < 72 || command[5] > 1280)) return;
                    setHostDensity(task, (int) command[5]);
                    break;
                default:
                    throw new IllegalArgumentException("Unknown host window command");
            }
        }
        schedule();
    }

    /**
     * Task.Builder made an application task, not yet attached. It starts at the
     * density the host expects to give its window, so its first activity is
     * created laid out for it: a density that arrives after the activity started
     * is a configuration change, and relaunches every activity that does not
     * handle one. Set directly, as the builder sets the activity type:
     * onParentChanged resolves it.
     */
    void taskCreated(Task task) {
        if (mNewTaskDensity != 0) {
            task.getRequestedOverrideConfiguration().densityDpi = mNewTaskDensity;
        }
        // Under the global lock, before the new task moves to the front.
        final Task focused = mService.mRootWindowContainer.getTopDisplayFocusedRootTask();
        final Task front = focused == null ? null : focused.getTopLeafTask();
        if (front != null && front != task) mCreatedOver.put(task, front);
    }

    /**
     * Lays the task out at the density of the host output its window is on,
     * so it keeps its size in that output's units on every screen. 0, or the
     * display's own density, drops the override. Activities that do not
     * handle density changes relaunch, as for any configuration change.
     */
    private void setHostDensity(Task task, int dpi) {
        final int inherited = task.getParent().getConfiguration().densityDpi;
        final int wanted = dpi == 0 || dpi == inherited
                ? Configuration.DENSITY_DPI_UNDEFINED : dpi;
        final Configuration requested = task.getRequestedOverrideConfiguration();
        if (requested.densityDpi == wanted) return;
        final Configuration changed = new Configuration(requested);
        changed.densityDpi = wanted;
        task.onRequestedOverrideConfigurationChanged(changed);
        // As WindowOrganizerController does for a configuration-only change.
        task.forAllActivities(r -> {
            if (r.isVisibleRequested()) r.ensureActivityConfiguration(true /* ignoreVisibility */);
        });
        mService.mWindowManager.mWindowPlacerLocked.requestTraversal();
    }

    /**
     * The host window covers the whole display, in either orientation: the
     * display's rotation may reach Android before or after the window's size.
     */
    private static boolean fillsDisplay(DisplayContent display, Rect bounds) {
        if (display == null || bounds == null) return false;
        final Rect screen = display.getBounds();
        return (bounds.width() == screen.width() && bounds.height() == screen.height())
                || (bounds.width() == screen.height() && bounds.height() == screen.width());
    }

    /**
     * Fullscreen tasks are alone on screen, as on a phone: apps are not in
     * multi-window mode (a video player locks landscape for full screen) and
     * the tasks behind stop. Other host windows are freeform tasks with the
     * host's bounds.
     */
    private void setHostWindowingMode(Task task, int windowingMode) {
        final Task root = task.getRootTask();
        if (root == null || root.getWindowingMode() == windowingMode) return;
        final ActionChain chain = mService.mChainTracker.startTransit("larksdroid-host-windowing");
        final TransitionController transitions = mService.getTransitionController();
        final Transition transition = !chain.isCollecting()
                && transitions.isShellTransitionsEnabled()
                ? transitions.createTransition(TRANSIT_CHANGE) : null;
        if (transition != null) {
            chain.attachTransition(transition);
            transition.setReady(root, true /* ready */);
        }
        chain.collect(root);
        root.setWindowingMode(windowingMode);
        if (transition != null) {
            transitions.requestStartTransition(transition, root, null /* remote */, null /* display */);
        }
        mService.mRootWindowContainer.ensureActivitiesVisible();
        mService.mRootWindowContainer.resumeFocusedTasksTopActivities();
        mService.mChainTracker.end();
    }

    private void hideTask(Task task) {
        setHostHidden(task, true);
        // Hiding a task moves Android's focus to the one below it, such as
        // the app behind a dialog. That is the host's doing, not that app
        // asking for the front.
        final Task below = mService.mRootWindowContainer.getTopDisplayFocusedRootTask();
        final Task leaf = below == null ? null : below.getTopLeafTask();
        if (leaf != null && leaf != task) mHostFocused = leaf;
    }

    /**
     * Removes a task as a phone's recents do: there the swiped app has already
     * stopped. An app told of its task's removal while still in front may keep
     * going (Spotify keeps playing), so it is hidden and stopped first.
     */
    private void closeTask(Task task) {
        if (!hasUnstoppedActivity(task)) {
            mService.removeTask(task, "larksdroid-host-close");
            return;
        }
        mClosing.put(task, SystemClock.uptimeMillis() + CLOSE_TIMEOUT_MS);
        // Before hiding, which may throw: the task is removed all the same.
        mWorker.postDelayed(() -> finishClose(task), 50);
        hideTask(task);
    }

    private void finishClose(Task task) {
        synchronized (mService.mGlobalLock) {
            final Long deadline = mClosing.get(task);
            if (deadline == null) return;
            if (task.isAttached() && hasUnstoppedActivity(task)
                    && SystemClock.uptimeMillis() < deadline) {
                mWorker.postDelayed(() -> finishClose(task), 50);
                return;
            }
            mClosing.remove(task);
            if (!task.isAttached()) return;
            try {
                mService.removeTask(task, "larksdroid-host-close");
            } catch (RuntimeException error) {
                Slog.w(TAG, "Could not remove closed task " + task.mTaskId, error);
            }
        }
    }

    private static boolean hasUnstoppedActivity(Task task) {
        return task.getActivity(record -> !record.finishing && !record.mAppStopped) != null;
    }

    /**
     * A minimized host window stops its task, like leaving an app on a phone:
     * activities pause and stop, and stay stopped even if Android reorders tasks.
     * Restoring makes the task visible again; host focus brings it to the front.
     */
    private void setHostHidden(Task task, boolean hidden) {
        final int flag = TaskFragment.FLAG_FORCE_HIDDEN_FOR_TASK_ORG;
        if (((task.mForceHiddenFlags & flag) != 0) == hidden) return;
        // Same transition handling as ATMS.setFocusedTask.
        final ActionChain chain = mService.mChainTracker.startTransit("larksdroid-host-visibility");
        final TransitionController transitions = mService.getTransitionController();
        final Transition transition = !chain.isCollecting()
                && transitions.isShellTransitionsEnabled()
                ? transitions.createTransition(hidden ? TRANSIT_TO_BACK : TRANSIT_TO_FRONT) : null;
        if (transition != null) {
            chain.attachTransition(transition);
            transition.setReady(task, true /* ready */);
        }
        chain.collect(task);
        task.setForceHidden(flag, hidden);
        if (transition != null) {
            transitions.requestStartTransition(transition, task, null /* remote */, null /* display */);
        }
        mService.mRootWindowContainer.ensureActivitiesVisible();
        mService.mRootWindowContainer.resumeFocusedTasksTopActivities();
        mService.mChainTracker.end();
    }

    /** Launch through the real ActivityStarter; retain the exact completed record. */
    String launch(String owner, ComponentName component, int user, Rect bounds) throws Exception {
        if (user != 0 || owner == null || !owner.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
                || (component != null && !owner.equals(component.getPackageName()))) {
            throw new IllegalArgumentException("Invalid LarksDroid launcher identity");
        }
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        if (component != null) intent.setComponent(component); else intent.setPackage(owner);
        return launch(intent, owner, user, bounds);
    }

    /**
     * Starts `intent` as a new task of `owner` and publishes its window: fullscreen when the
     * host gives it the whole display, else freeform with the host's bounds.
     */
    String launch(Intent intent, String owner, int user, Rect bounds) throws Exception {
        return launch(intent, owner, user, bounds, null);
    }

    /** As above; a system caller may name its `callingPackage` (the share sheet needs one). */
    String launch(Intent intent, String owner, int user, Rect bounds, String callingPackage)
            throws Exception {
        return launch(intent, owner, user, bounds, callingPackage, -1);
    }

    /**
     * As above, started on behalf of app `asUid` (with `callingPackage`), as
     * startActivityAsCaller does: its URI grants then go with the intent, which the system's
     * own never do.
     */
    String launch(Intent intent, String owner, int user, Rect bounds, String callingPackage,
            int asUid) throws Exception {
        int uid = Binder.getCallingUid();
        int pid = Binder.getCallingPid();
        if (uid != Process.ROOT_UID && uid != Process.SHELL_UID && uid != Process.SYSTEM_UID) {
            throw new SecurityException("LarksDroid launch requires root, system or shell");
        }
        final int realUid = uid;
        final int realPid = pid;
        if (asUid >= 0) {
            uid = asUid;
            pid = -1;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions options = ActivityOptions.makeBasic();
        options.setLaunchDisplayId(0);
        final boolean fills;
        synchronized (mService.mGlobalLock) {
            fills = fillsDisplay(mService.mRootWindowContainer.getDisplayContent(0), bounds);
        }
        options.setLaunchWindowingMode(fills ? WINDOWING_MODE_FULLSCREEN : WINDOWING_MODE_FREEFORM);
        if (bounds != null && !fills) options.setLaunchBounds(bounds);
        WaitResult result = new WaitResult();
        ActivityRecord[] initial = new ActivityRecord[1];
        synchronized (mService.mGlobalLock) { mLaunches.put(result, null); }
        final Snapshot task;
        try {
            int status = mService.getActivityStartController().obtainStarter(intent, "LarksDroid launch")
                    .setCallingPid(pid).setCallingUid(uid)
                    .setRealCallingPid(realPid).setRealCallingUid(realUid)
                    .setCallingPackage(asUid >= 0 ? callingPackage
                            : uid == Process.SHELL_UID ? "com.android.shell"
                            : uid == Process.SYSTEM_UID ? callingPackage : null)
                    .setActivityOptions(options.toBundle(), pid, uid).setUserId(user)
                    .setWaitResult(result).setOutActivity(initial).execute();
            if (result.timeout || (status != ActivityManager.START_SUCCESS
                    && status != ActivityManager.START_TASK_TO_FRONT
                    && status != ActivityManager.START_DELIVERED_TO_TOP)) {
                throw new IllegalStateException("Activity start failed: " + status);
            }
            synchronized (mService.mGlobalLock) {
                ActivityRecord completed = mLaunches.get(result);
                if (completed == null) completed = initial[0];
                Task selected = completed == null ? null : completed.getTask();
                if (selected == null || selected.mUserId != user || selected.getDisplayId() != 0
                        || !selected.isActivityTypeStandard() || completed.isNoDisplay()
                        || selected.realActivity == null) {
                    throw new IllegalStateException("Launch has no attached application task");
                }
                task = snapshot(selected);
            }
        } finally {
            synchronized (mService.mGlobalLock) { mLaunches.remove(result); }
        }
        FutureTask<long[]> publication = new FutureTask<>(() -> {
            synchronized (mService.mGlobalLock) {
                if (!task.token.isAttached() || task.token.getDisplayId() != task.display
                        || !Long.valueOf(task.incarnation).equals(mIncarnations.get(task.token))) {
                    return null;
                }
            }
            if (!task.publishInput()) return null;
            mInputPublished.put(task.token, task);
            long[] binding = task.publish(true);
            if (binding != null) mPublished.put(task.token, task);
            schedule();
            return binding;
        });
        mWorker.post(publication);
        long[] binding = publication.get(30, TimeUnit.SECONDS);
        if (binding == null) throw new IllegalStateException("Task publication failed");
        return "object=" + binding[0] + " composer_display=" + binding[1]
                + " android_display=" + binding[2] + " task=" + binding[3];
    }
}
