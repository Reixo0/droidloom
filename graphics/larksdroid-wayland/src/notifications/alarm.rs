//! Android's next alarm clock (AlarmManager.getNextAlarmClock, what
//! SystemUI's alarm icon shows), as `org.larksdroid.NextAlarm` for the
//! desktop's status bar.
use std::sync::{
    Arc,
    atomic::{AtomicI64, Ordering},
};
use zbus::{Connection, interface};

const NAME: &str = "org.larksdroid.NextAlarm";
const PATH: &str = "/org/larksdroid/NextAlarm";

struct Object {
    at: Arc<AtomicI64>,
}
#[interface(name = "org.larksdroid.NextAlarm")]
impl Object {
    /// When the next alarm rings, in milliseconds since the epoch, or 0
    /// when none is set.
    #[zbus(property)]
    fn at(&self) -> i64 {
        self.at.load(Ordering::Relaxed)
    }
}

/// The next alarm on the session bus.
pub(super) struct Service {
    at: Arc<AtomicI64>,
    conn: Connection,
}
impl Service {
    pub(super) async fn start(conn: &Connection) -> Self {
        let at = Arc::new(AtomicI64::new(0));
        let served = async {
            conn.object_server()
                .at(PATH, Object { at: at.clone() })
                .await?;
            conn.request_name(NAME).await
        };
        if let Err(error) = served.await {
            eprintln!("LarksDroid next alarm: not on the session bus ({error})");
        }
        Self {
            at,
            conn: conn.clone(),
        }
    }

    /// Sets the next alarm; negative values count as none.
    pub(super) async fn set(&self, at: i64) {
        let at = at.max(0);
        if self.at.swap(at, Ordering::Relaxed) == at {
            return;
        }
        if let Ok(object) = self.conn.object_server().interface::<_, Object>(PATH).await {
            let emitter = object.signal_emitter();
            let _ = object.get().await.at_changed(emitter).await;
        }
    }
}
