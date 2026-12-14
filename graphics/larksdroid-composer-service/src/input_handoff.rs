//! Startup/recovery FD delegation only. No touch/key records pass through here.
use larksdroid_composer_aidl::larks::LarksPresentationSink;
use larksdroid_larks_ipc::SeqPacket;
use larksdroid_larks_protocol::AndroidMessage;
use std::{
    os::fd::AsFd,
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};

pub(super) struct InputHandoff {
    generation: Arc<AtomicU64>,
    sink: LarksPresentationSink,
    path: PathBuf,
}

impl InputHandoff {
    pub fn new(sink: LarksPresentationSink, path: impl Into<PathBuf>) -> Self {
        Self {
            generation: Arc::new(AtomicU64::new(0)),
            sink,
            path: path.into(),
        }
    }
    pub fn request(&self, generation: u64) -> Result<(), String> {
        if generation == 0 || generation <= self.generation.load(Ordering::Acquire) {
            return Ok(());
        }
        self.generation.store(generation, Ordering::Release);
        let current = Arc::clone(&self.generation);
        let sink = self.sink.clone();
        let path = self.path.clone();
        std::thread::Builder::new()
            .name("larksdroid-input-handoff".into())
            .spawn(move || {
                while current.load(Ordering::Acquire) == generation {
                    if let Ok(input) = SeqPacket::connect_nonblocking(&path) {
                        if current.load(Ordering::Acquire) != generation {
                            return;
                        }
                        match sink.socket().send_android(
                            &AndroidMessage::BindInputChannel {
                                generation,
                                wire: larksdroid_input_protocol::PROTOCOL_MAJOR,
                            },
                            &[input.as_fd()],
                        ) {
                            Ok(()) => return, // SCM_RIGHTS owns the endpoint now; keep no duplicate.
                            Err(error) => {
                                eprintln!("LarksDroid native input handoff: {error}");
                                return;
                            }
                        }
                    }
                    // Only while Android is starting/recovering; no idle worker remains.
                    std::thread::sleep(Duration::from_millis(250));
                }
            })
            .map_err(|error| error.to_string())?;
        Ok(())
    }
}
