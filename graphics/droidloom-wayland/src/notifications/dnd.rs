//! Denial's Do Not Disturb for Android: Android makes its own notification
//! sounds and vibrations, so the host switch must reach its interruption
//! filter too. Denial keeps the switch in `~/.config/denial/settings.json`
//! (`doNotDisturb`); a thread watches the file and sends
//! `{"type":"zen","on":…}` to the bridge on every change.
use std::{
    fs,
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU8, Ordering},
    },
    time::{Duration, SystemTime},
};

const MAX_SETTINGS: u64 = 4 << 20;

/// Stops its thread when dropped.
pub(super) struct Watch {
    stop: Arc<AtomicBool>,
    /// 0 unknown, 1 off, 2 on.
    state: Arc<AtomicU8>,
}

impl Watch {
    pub(super) fn start(commands: async_channel::Sender<serde_json::Value>) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let state = Arc::new(AtomicU8::new(0));
        let Some(home) = std::env::var_os("HOME") else {
            return Self { stop, state };
        };
        let path = PathBuf::from(home).join(".config/denial/settings.json");
        let (thread_stop, thread_state) = (stop.clone(), state.clone());
        let _ = std::thread::Builder::new()
            .name("droidloom-dnd".into())
            .spawn(move || {
                let mut seen: Option<SystemTime> = None;
                while !thread_stop.load(Ordering::Relaxed) {
                    let modified = fs::metadata(&path).and_then(|m| m.modified()).ok();
                    if modified != seen {
                        seen = modified;
                        if let Some(on) = read(&path) {
                            let value = if on { 2 } else { 1 };
                            if thread_state.swap(value, Ordering::Relaxed) != value
                                && commands.send_blocking(command(on)).is_err()
                            {
                                return;
                            }
                        }
                    }
                    std::thread::sleep(Duration::from_secs(1));
                }
            });
        Self { stop, state }
    }

    /// The command for a bridge that just connected, once the switch is known.
    pub(super) fn current(&self) -> Option<serde_json::Value> {
        match self.state.load(Ordering::Relaxed) {
            1 => Some(command(false)),
            2 => Some(command(true)),
            _ => None,
        }
    }
}

impl Drop for Watch {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn command(on: bool) -> serde_json::Value {
    serde_json::json!({"type": "zen", "on": on})
}

fn read(path: &Path) -> Option<bool> {
    if fs::metadata(path).ok()?.len() > MAX_SETTINGS {
        return None;
    }
    let settings: serde_json::Value = serde_json::from_slice(&fs::read(path).ok()?).ok()?;
    find(&settings, 0)
}

/// The first `doNotDisturb` boolean, wherever the settings nest it.
fn find(value: &serde_json::Value, depth: usize) -> Option<bool> {
    if depth > 8 {
        return None;
    }
    match value {
        serde_json::Value::Object(map) => map
            .get("doNotDisturb")
            .and_then(serde_json::Value::as_bool)
            .or_else(|| map.values().find_map(|v| find(v, depth + 1))),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::find;

    #[test]
    fn finds_nested_switch() {
        let v = serde_json::json!({"notifications": {"doNotDisturb": true}});
        assert_eq!(find(&v, 0), Some(true));
        assert_eq!(find(&serde_json::json!({"x": 1}), 0), None);
    }
}
