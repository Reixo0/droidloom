# Host status bar and bottom navigation indicator

Android applications normally discover system navigation through
[`WindowInsets`](https://developer.android.com/reference/android/view/WindowInsets):

```java
WindowInsets insets = view.getRootWindowInsets(); // Once the view is attached.
boolean visible = insets.isVisible(WindowInsets.Type.navigationBars());
int bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
boolean statusVisible = insets.isVisible(WindowInsets.Type.statusBars());
int top = insets.getInsets(WindowInsets.Type.statusBars()).top;
```

`getInsetsIgnoringVisibility(navigationBars())` describes the stable reserved
area. `mandatorySystemGestures()` and `systemGestures()` describe the bottom
gesture area. Android's resource values alone do not create an inset source,
and are not a substitute for these APIs.

LarksDroid launches ordinary applications in Android freeform tasks. The pinned
Android 17 `InsetsPolicy.enforceInsetsPolicyForTarget()` removes navigation
sources from floating windows. LarksDroid's existing `LarksMessage::Insets`
transport is also not applied to Android. Setting a navigation resource or
adding a task-local source alone therefore cannot fulfil this contract.

`android/framework/0001-larksdroid-bottom-navigation-insets.patch` makes Android
report the host's bars to app windows as a gesture-navigation phone does, in
both orientations: a **27.7 dp status bar** on top, a **24 dp navigation bar**
and **32 dp mandatory gesture area** at the bottom, the status bar's height as
the top mandatory gesture area, and **30 dp back-gesture edges** left and right.
The dp are Larks's: the display's short side is 1216 px at 468 dpi, so on the
NX809J that is 81, 70, 94 and 88 px, whatever density Android runs at.
It uses
the existing `ro.vendor.larksdroid.surfaceflinger_tasks=true` product marker,
already set by both LarksDroid products, to preserve upstream behaviour outside
LarksDroid.

A window that asks to hide the status or navigation bar (immersive mode,
`WindowInsetsController.hide`) gets that source invisible; the gesture areas
stay. The task backend sends the front window's hidden bars to the host
(task-control flags bits 5-6, `SetSystemBars`, larks-insets-v1
`set_hidden_bars`), which hides its own bars and shows them transiently after
an edge swipe.

The patch inserts status, navigation and mandatory-gesture sources after freeform,
transient-bar and keyboard policy, and also into activity `WindowMetrics`.
Android 17's attached-inset geometry follows the recipient's bounds, including
current versus maximum metrics, resizing and orientation changes. The existing
size-compatibility scaling still runs afterward. Android maps mandatory gestures
into system gestures as well. These sources have no surface or control leash; an
app's hide request reaches the host through the task backend instead.
Keyboard and cutout sources retain their own policy. The tappable area is the
status bar; no Android system-bar window is created. Drawing the bars and
handling gestures remain host responsibilities.

The app may consume or ignore its delivered insets. A dialog that does not
overlap a host edge correctly receives zero overlap for that edge, even though
bar visibility remains true. The heights are a fixed LarksDroid policy;
the host-provided `LarksMessage::Insets` values remain separate future work.

Inset reporting and task surface geometry must stay consistent. The input bridge
uses Android's privileged `ActivityTaskManager.resizeTask` API after checking
the task's display. With Shell transitions enabled, that API collects the task
into a synchronized resize transition so its configuration and surface crop
update together. The resize path supports unorganized tasks in the minimal
SystemUI configuration as well as organized tasks.

## Build and packaging

The [Rust package build](../../packaging/arch/README.md) requests framework
services together with all other modified Android components. It reuses pinned
CI base partitions and projects the rebuilt services JAR into the runtime.

For specialist component work, the older vendor/HAL smoke build reuses CI system
partitions too, but rebuilding framework services is an explicit operation:

```sh
LARKSDROID_SOONG_SERVICES_ONLY=1 tools/larksdroid-soong-core-smoke
# For x86_64:
LARKSDROID_ANDROID_PRODUCT=larksdroid_x86_64 LARKSDROID_SOONG_SERVICES_ONLY=1 \
    tools/larksdroid-soong-core-smoke
```

This verifies the source lock, applies the framework patch only for the build,
builds the aligned, dex-containing `services.jar`, stages it under
`out/target/product/<product>/system/framework/`, writes a digest/provenance
sidecar and restores the source checkout on exit. It does not fetch additional
sources. Building framework
services needs a larger source closure than the vendor-only build; missing
dependencies must be added at the pinned superproject revisions through the
existing source-lock/reconciliation workflow.

The focused build temporarily imports the pinned SDK's public, system,
module-lib and system-server API jars for compilation. It does not rebuild
unmodified Mainline implementations. App-only parent build rules are projected
to package/license metadata while their required flag directories remain
visible. Both projections are restored on exit and also apply to vendor-only
build modes so that the expanded checkout remains usable for those builds.
Metalava is built from the pinned Android 17 sources. The focused jar target
avoids building native runtime binaries already supplied by the CI base.
Permission's module-lib API stubs are generated from its pinned API signatures
because the released SDK omits flagged role constants used by platform
services. This includes their upstream values without rebuilding the Permission
runtime. Source-to-signature validation does not apply to these snapshot imports;
their exact revision is verified by the source lock.

Full ARM64 and x86_64 packaging requires that verified `services.jar` and
projects it over `/system/framework/services.jar` through the existing cell
file-override mechanism. The base partition images and boot `framework.jar`
are reused. Incremental presenter/IME/launcher updates do not install this
framework change. Activation requires an Android-cell restart after an
authorized installation; rebuilding alone does not change a running cell.

## Validation

The patch adds `WmTests:LarksDroidSystemBarInsetsTest`. Run that target from a
framework-capable Android build with the patch applied. It checks actual
WindowInsets calculations, density, moved/resized/maximum bounds, replacement
of hidden status/navigation sources, preservation of IME sources, idempotence,
freeform immersive windows, metrics, lack of hide/show control, and confinement
to LarksDroid app windows.

For runtime validation, inspect `getRootWindowInsets()` and both window-metrics
APIs before/after `hide(systemBars())`, keyboard show/hide, task resizing,
rotation and a density change. At 160/240/320/420 dpi, expect 17/25/34/44 px
at the bottom edge. The 33.6 dp status bar rounds to 34/50/67/88 px at the top
edge. Both `isVisible(statusBars())` and `isVisible(navigationBars())` stay true.
