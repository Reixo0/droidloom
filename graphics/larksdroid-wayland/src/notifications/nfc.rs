//! Android's NFC adapter (NfcTile's state) as `org.larksdroid.Nfc`, for the
//! desktop's Quick Settings NFC tile: `State` is -1 without an adapter or
//! Android, 0 off, 1 on; `SetEnabled` asks Android to switch it.
use std::sync::{
    Arc,
    atomic::{AtomicI32, Ordering},
};
use zbus::{Connection, interface};

const NAME: &str = "org.larksdroid.Nfc";
const PATH: &str = "/org/larksdroid/Nfc";

struct Object {
    state: Arc<AtomicI32>,
    commands: async_channel::Sender<serde_json::Value>,
}
#[interface(name = "org.larksdroid.Nfc")]
impl Object {
    #[zbus(property)]
    fn state(&self) -> i32 {
        self.state.load(Ordering::Relaxed)
    }

    /// Turns NFC on or off in Android; `State` follows once it has.
    async fn set_enabled(&self, on: bool) {
        if self.state.load(Ordering::Relaxed) >= 0 {
            let _ = self
                .commands
                .send(serde_json::json!({"type": "nfc", "on": on}))
                .await;
        }
    }
}

pub(super) struct Service {
    state: Arc<AtomicI32>,
    conn: Connection,
}
impl Service {
    pub(super) async fn start(
        conn: &Connection,
        commands: async_channel::Sender<serde_json::Value>,
    ) -> Self {
        let state = Arc::new(AtomicI32::new(-1));
        let served = async {
            conn.object_server()
                .at(
                    PATH,
                    Object {
                        state: state.clone(),
                        commands,
                    },
                )
                .await?;
            conn.request_name(NAME).await
        };
        if let Err(error) = served.await {
            eprintln!("LarksDroid NFC: not on the session bus ({error})");
        }
        Self {
            state,
            conn: conn.clone(),
        }
    }

    pub(super) async fn set(&self, state: i32) {
        let state = state.clamp(-1, 1);
        if self.state.swap(state, Ordering::Relaxed) == state {
            return;
        }
        if let Ok(object) = self.conn.object_server().interface::<_, Object>(PATH).await {
            let emitter = object.signal_emitter();
            let _ = object.get().await.state_changed(emitter).await;
        }
    }
}
