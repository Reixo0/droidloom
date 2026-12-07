//! Android's share sheet is a translucent activity over the app it was opened
//! from. Started from the host, that app is a host window: Denial shows the
//! sheet over the focused window (denial-overlay-v1) and it stays see-through.

mod protocol {
    #![allow(
        dead_code,
        non_camel_case_types,
        non_upper_case_globals,
        non_snake_case,
        unused_imports,
        unused_unsafe,
        unused_variables,
        clippy::all,
        missing_docs
    )]
    use wayland_client;
    use wayland_client::protocol::*;
    pub mod __interfaces {
        use wayland_client::backend as wayland_backend;
        use wayland_client::protocol::__interfaces::*;
        wayland_scanner::generate_interfaces!("protocol/denial-overlay-v1.xml");
    }
    use self::__interfaces::*;
    wayland_scanner::generate_client_code!("protocol/denial-overlay-v1.xml");
}

pub(super) use protocol::denial_overlay_manager_v1::DenialOverlayManagerV1;
wayland_client::delegate_noop!(super::App: ignore DenialOverlayManagerV1);

/// IntentResolver: its chooser always shows over whatever opened it.
pub(super) const SHARE_SHEET_PACKAGE: &str = "com.android.intentresolver";

/// The sheet's own window animations, which Android would run with a
/// transition player Droidloom does not have: IntentResolver's
/// `resolver_launch_anim` (up from 100% of the window, after the short
/// animation time, over the medium one, accelerate-decelerate) and
/// `resolver_close_anim` (down to 100%, accelerate), with the dim Android's
/// `backgroundDimEnabled` puts behind it fading out alongside the exit
/// (Android ramps the dim in itself as the sheet opens).
pub(super) mod motion {
    use std::collections::BTreeMap;
    use std::f64::consts::PI;
    use std::time::{Duration, Instant};
    use wayland_protocols::wp::alpha_modifier::v1::client::wp_alpha_modifier_surface_v1::WpAlphaModifierSurfaceV1;

    /// config_shortAnimTime: the launch animation's start offset.
    const OPEN_DELAY: Duration = Duration::from_millis(200);
    /// config_mediumAnimTime.
    const OPEN: Duration = Duration::from_millis(400);
    const CLOSE: Duration = Duration::from_millis(200);
    /// Re-placement cadence while moving: the panel's fastest refresh.
    pub(in super::super) const FRAME: Duration = Duration::from_micros(6_944);

    /// A layer as the scene placed it.
    #[derive(Clone, Copy)]
    pub(in super::super) struct Base {
        pub y: i32,
        pub alpha: u32,
        /// A full-window colour layer, the dim: it fades instead of moving.
        pub dim: bool,
    }

    struct Exit {
        since: Instant,
        /// Where the sheet and dim were when the exit began.
        hidden: f64,
        dim: f64,
    }

    pub(in super::super) struct Motion {
        opened: Instant,
        exit: Option<Exit>,
        /// The window goes once the sheet is down.
        pub destroy_after: bool,
        /// The host closed the window (Back): it unmaps once the sheet is down.
        pub unmap_after: bool,
        /// A scene has shown the sheet itself, not only the dim.
        pub shown: bool,
        pub base: BTreeMap<u64, Base>,
        /// The last re-placement.
        pub ticked: Instant,
        /// The window root, which shows Android's composed frames (the first
        /// ones of a new sheet come that way): they fade, as they cannot move.
        pub root_alpha: Option<WpAlphaModifierSurfaceV1>,
    }

    fn fraction(elapsed: Duration, length: Duration) -> f64 {
        (elapsed.as_secs_f64() / length.as_secs_f64()).clamp(0.0, 1.0)
    }

    impl Motion {
        pub fn new(now: Instant) -> Self {
            Self {
                opened: now,
                exit: None,
                destroy_after: false,
                unmap_after: false,
                shown: false,
                base: BTreeMap::new(),
                ticked: now,
                root_alpha: None,
            }
        }

        /// The share of the window height the sheet is below its place, and
        /// the dim's share of its full strength.
        fn state(&self, now: Instant) -> (f64, f64) {
            let open = now.saturating_duration_since(self.opened);
            let rise = fraction(open.saturating_sub(OPEN_DELAY), OPEN);
            // AccelerateDecelerateInterpolator.
            let hidden = 1.0 - ((rise + 1.0) * PI).cos() / 2.0 - 0.5;
            let Some(exit) = &self.exit else {
                return (hidden, 1.0);
            };
            // AccelerateInterpolator.
            let x = fraction(now.saturating_duration_since(exit.since), CLOSE);
            (
                exit.hidden + (1.0 - exit.hidden) * x * x,
                exit.dim * (1.0 - x),
            )
        }

        /// Start sliding down. False when it is already down.
        pub fn close(&mut self, now: Instant) -> bool {
            if self.exit.is_none() {
                let (hidden, dim) = self.state(now);
                self.exit = Some(Exit {
                    since: now,
                    hidden,
                    dim,
                });
            }
            !self.down(now)
        }

        /// The exit has run its course.
        pub fn down(&self, now: Instant) -> bool {
            self.exit
                .as_ref()
                .is_some_and(|exit| now.saturating_duration_since(exit.since) >= CLOSE)
        }

        /// The sheet still moves: the next re-placement is due.
        pub fn deadline(&self) -> Option<Instant> {
            let last = self.ticked;
            let end = match &self.exit {
                Some(exit) => exit.since + CLOSE,
                None => self.opened + OPEN_DELAY + OPEN,
            };
            (last < end).then(|| (last + FRAME).min(end))
        }

        /// The composed root's alpha multiplier now.
        pub fn root_level(&self, now: Instant) -> u32 {
            let (hidden, _) = self.state(now);
            (f64::from(u32::MAX) * (1.0 - hidden)) as u32
        }

        /// Where a layer goes now, in the window's logical height.
        pub fn place(&self, now: Instant, base: Base, height: u32) -> (i32, u32) {
            let (hidden, dim) = self.state(now);
            if base.dim {
                (base.y, (f64::from(base.alpha) * dim) as u32)
            } else {
                (
                    base.y + (f64::from(height) * hidden).round() as i32,
                    base.alpha,
                )
            }
        }
    }
}
