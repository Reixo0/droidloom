//! Android follows the host's dark or light theme. The desktop portal's
//! `org.freedesktop.appearance` `color-scheme` is 1 when the user prefers
//! dark; Android's night mode is set to match at start and on each change.

use std::path::{Path, PathBuf};
use std::thread;
use std::time::Duration;

use async_io::Timer;
use larksdroid_supervisor::control::{ControlRequest, request};
use futures_lite::{StreamExt, future};
use zbus::message::Type;
use zbus::zvariant::{OwnedValue, Value};
use zbus::{Connection, MatchRule, MessageStream, Proxy};

const PORTAL: &str = "org.freedesktop.portal.Desktop";
const PATH: &str = "/org/freedesktop/portal/desktop";
const SETTINGS: &str = "org.freedesktop.portal.Settings";
const NAMESPACE: &str = "org.freedesktop.appearance";
const KEY: &str = "color-scheme";
const ACCENT_KEY: &str = "accent-color";
/// Wait before trying again while the session bus, the portal or Android is
/// not there.
const RETRY: Duration = Duration::from_secs(2);

fn monet_palette_path() -> Option<PathBuf> {
    if let Ok(xdg) = std::env::var("XDG_STATE_HOME") {
        if !xdg.is_empty() {
            return Some(PathBuf::from(xdg).join("larks/monet-palette-v1.json"));
        }
    }
    std::env::var_os("HOME")
        .map(|home| PathBuf::from(home).join(".local/state/larks/monet-palette-v1.json"))
}

fn read_monet_palette() -> Option<String> {
    let text = std::fs::read_to_string(monet_palette_path()?).ok()?;
    let trimmed = text.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

/// Follows the theme on its own thread for the life of the process.
pub fn follow(socket: PathBuf) {
    let spawned = thread::Builder::new()
        .name("larksdroid-theme".into())
        .spawn(move || {
            future::block_on(async {
                loop {
                    if let Err(error) = watch(&socket).await {
                        eprintln!("larksdroid-applications: theme follow deferred: {error}");
                    }
                    Timer::after(RETRY).await;
                }
            });
        });
    if let Err(error) = spawned {
        eprintln!("larksdroid-applications: theme follow unavailable: {error}");
    }
}

async fn watch(socket: &Path) -> zbus::Result<()> {
    let bus = Connection::session().await?;
    let rule = MatchRule::builder()
        .msg_type(Type::Signal)
        .interface(SETTINGS)?
        .member("SettingChanged")?
        .path(PATH)?
        .build();
    let mut changes = MessageStream::for_match_rule(rule, &bus, Some(16)).await?;
    let portal = Proxy::new(&bus, PORTAL, PATH, SETTINGS).await?;
    let scheme: OwnedValue = portal.call("ReadOne", &(NAMESPACE, KEY)).await?;
    let mut pending = Some(is_dark(&scheme));
    let mut pending_palette = read_monet_palette();
    let mut last_palette: Option<String> = None;
    let mut reported = false;
    loop {
        if let Some(night) = pending {
            match request(socket, &ControlRequest::SetNightMode { night }) {
                Ok(response) if response.ok => {
                    pending = None;
                    reported = false;
                }
                // Android is stopped or still booting: once in the log, then quietly.
                Ok(response) if !reported => {
                    eprintln!("larksdroid-applications: theme deferred: {}", response.message);
                    reported = true;
                }
                Err(error) if !reported => {
                    eprintln!("larksdroid-applications: theme deferred: {error}");
                    reported = true;
                }
                _ => {}
            }
        }
        if let Some(palette) = pending_palette.as_ref() {
            if last_palette.as_deref() == Some(palette.as_str()) {
                pending_palette = None;
            } else {
                match request(
                    socket,
                    &ControlRequest::SetMonetPalette {
                        palette: palette.clone(),
                    },
                ) {
                    Ok(response) if response.ok => {
                        last_palette = pending_palette.take();
                        reported = false;
                    }
                    Ok(response) if !reported => {
                        eprintln!("larksdroid-applications: monet deferred: {}", response.message);
                        reported = true;
                    }
                    Err(error) if !reported => {
                        eprintln!("larksdroid-applications: monet deferred: {error}");
                        reported = true;
                    }
                    _ => {}
                }
            }
        }
        let next = async { Some(changes.next().await) };
        let message = if pending.is_some() || pending_palette.is_some() {
            future::or(next, async {
                Timer::after(RETRY).await;
                None
            })
            .await
        } else {
            next.await
        };
        let Some(message) = message else {
            if pending_palette.is_none() {
                if let Some(fresh) = read_monet_palette() {
                    if last_palette.as_deref() != Some(fresh.as_str()) {
                        pending_palette = Some(fresh);
                    }
                }
            }
            continue;
        };
        let message = message.ok_or_else(|| zbus::Error::Failure("session bus closed".into()))??;
        let (namespace, key, value): (String, String, OwnedValue) = message.body().deserialize()?;
        if namespace == NAMESPACE && key == KEY {
            pending = Some(is_dark(&value));
            if let Some(fresh) = read_monet_palette() {
                if last_palette.as_deref() != Some(fresh.as_str()) {
                    pending_palette = Some(fresh);
                }
            }
        } else if namespace == NAMESPACE && key == ACCENT_KEY {
            if let Some(fresh) = read_monet_palette() {
                if last_palette.as_deref() != Some(fresh.as_str()) {
                    pending_palette = Some(fresh);
                }
            }
        }
    }
}

fn is_dark(scheme: &Value<'_>) -> bool {
    matches!(scheme, Value::U32(1))
}

#[cfg(test)]
mod tests {
    use super::is_dark;
    use zbus::zvariant::Value;

    #[test]
    fn only_prefer_dark_is_night() {
        assert!(is_dark(&Value::U32(1)));
        assert!(!is_dark(&Value::U32(0)));
        assert!(!is_dark(&Value::U32(2)));
        assert!(!is_dark(&Value::from("dark")));
    }
}
