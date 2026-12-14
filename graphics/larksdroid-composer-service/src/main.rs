//! Android vendor Composer V5 service entry point for LarksDroid.

#![forbid(unsafe_code)]

mod control;
mod input_handoff;
mod surface_bridge;

use std::fs::OpenOptions;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use binder::ProcessState;
use larksdroid_composer::larks::AppliedLarksEvent;
use larksdroid_composer::hwc3::Session;
use larksdroid_composer_aidl::larks::LarksPresentationSink;
use larksdroid_composer_aidl::minigbm::MinigbmBufferAdapter;
use larksdroid_composer_aidl::service::{ComposerLifecycle, ComposerService, SharedSession};
use larksdroid_larks_ipc::{ProtocolSocket, SeqPacket, SeqPacketListener};
use larksdroid_larks_protocol::{
    AndroidMessage, LarksMessage, PROTOCOL_MAJOR, TaskObjectId, Visibility, capability,
};
use larksdroid_syncobj::SyncobjDevice;

use crate::control::TaskCoordinator;
use crate::input_handoff::InputHandoff;
use crate::surface_bridge::SurfaceBridge;

const DEFAULT_SOCKET: &str = "/dev/socket/larksdroid/larks";
const DEFAULT_RENDER_NODE: &str = "/dev/dri/renderD128";
const CONTROL_SOCKET_NAME: &str = "larksdroid-task-control";
const SURFACE_SOCKET_NAME: &str = "larksdroid-surfaceflinger";
const INPUT_SOCKET: &str = "/dev/socket/larksdroid-framework/input";
const SERVICE_NAME: &str = "android.hardware.graphics.composer3.IComposer/default";
const BOOTSTRAP_PACKAGE: &str = "android.larksdroid.bootstrap";

fn main() {
    // Keep metadata in the executable itself, tied to the linked wire encoder.
    let compatibility = std::str::from_utf8(&larksdroid_input_protocol::BUILD_COMPATIBILITY)
        .expect("input compatibility marker is ASCII");
    if std::env::args().any(|arg| arg == "--compatibility") {
        println!(
            "{compatibility} LARKSDROID_TASK_BACKEND_ABI=6; LARKSDROID_DIRECT_INPUT_ABI=1; LARKSDROID_NATIVE_INPUT_ABI=2;"
        );
        return;
    }
    eprintln!(
        "LarksDroid Composer {compatibility} LARKSDROID_TASK_BACKEND_ABI=6; LARKSDROID_DIRECT_INPUT_ABI=1; LARKSDROID_NATIVE_INPUT_ABI=2;"
    );
    if let Err(error) = run() {
        eprintln!("LarksDroid Composer fatal: {error}");
        std::process::exit(1);
    }
}

fn run() -> Result<(), String> {
    let (socket_path, render_node) = arguments()?;
    let control_listener = SeqPacketListener::from_android_init_socket(CONTROL_SOCKET_NAME)
        .map_err(|error| format!("adopt Android init task-control socket: {error}"))?;
    let surface_listener = SeqPacketListener::from_android_init_socket(SURFACE_SOCKET_NAME)
        .map_err(|error| format!("adopt Android init SurfaceFlinger socket: {error}"))?;
    let render_file = OpenOptions::new()
        .read(true)
        .write(true)
        .open(&render_node)
        .map_err(|error| format!("open render node {}: {error}", render_node.display()))?;
    let socket = ProtocolSocket::new(
        SeqPacket::connect(&socket_path)
            .map_err(|error| format!("connect {}: {error}", socket_path.display()))?,
    );
    let capabilities = handshake(&socket)?;

    let sink = LarksPresentationSink::new(socket, SyncobjDevice::from_file(render_file))
        .with_activation_requests(capabilities & capability::TASK_ACTIVATION != 0)
        .with_lazy_render_targets(capabilities & capability::LAZY_RENDER_TARGETS != 0)
        .with_keep_screen_on(capabilities & capability::KEEP_SCREEN_ON != 0)
        .with_task_parents(capabilities & capability::TASK_PARENTS != 0)
        .with_task_orientation(capabilities & capability::TASK_ORIENTATION != 0)
        .with_system_bars(capabilities & capability::SYSTEM_BARS != 0);
    let session: SharedSession = Arc::new(Mutex::new(Session::default()));
    let factory_sink = sink.clone();
    let service = ComposerService::new(
        Arc::clone(&session),
        move || MinigbmBufferAdapter::new(factory_sink.clone()),
        capabilities & capability::HOST_CLOCK != 0,
    );
    let rate_sink = sink.clone();
    service.set_frame_rate_listener(Box::new(move |display, millihz| {
        if let Err(error) = rate_sink.set_frame_rate(display, millihz) {
            eprintln!("larksdroid-composer: frame rate for {display:?}: {error}");
        }
    }));
    let lifecycle = service.lifecycle();
    let coordinator = TaskCoordinator::new(sink.clone(), lifecycle.clone());
    let input = InputHandoff::new(sink.clone(), INPUT_SOCKET);

    ProcessState::set_thread_pool_max_thread_count(4);
    ProcessState::start_thread_pool();
    let service = service.into_binder();
    binder::add_service(SERVICE_NAME, service.as_binder())
        .map_err(|error| format!("register {SERVICE_NAME}: {error:?}"))?;

    let event_coordinator = coordinator.clone();
    let event_session = Arc::clone(&session);
    let surface_sink = sink.clone();
    let _event_thread = std::thread::Builder::new()
        .name("larksdroid-larks-events".to_owned())
        .spawn(move || {
            if let Err(error) = event_loop(
                &sink,
                &event_session,
                &lifecycle,
                &event_coordinator,
                &input,
            ) {
                eprintln!("LarksDroid Larks event loop fatal: {error}");
                std::process::exit(1);
            }
        })
        .map_err(|error| format!("start Larks event loop: {error}"))?;

    let (bootstrap_object, bootstrap_display) = coordinator
        .stage_bootstrap_display(BOOTSTRAP_PACKAGE.to_owned())
        .map_err(|error| format!("stage SurfaceFlinger bootstrap display: {error}"))?;
    eprintln!(
        "LarksDroid bootstrap display configured: object={} display={}",
        bootstrap_object.0, bootstrap_display.0
    );

    let surface_bridge = SurfaceBridge::new(
        surface_sink,
        Arc::clone(&session),
        coordinator.clone(),
        bootstrap_display,
    );
    let _surface_thread = std::thread::Builder::new()
        .name("larksdroid-surfaceflinger".to_owned())
        .spawn(move || {
            if let Err(error) = surface_bridge.serve(surface_listener) {
                eprintln!("LarksDroid SurfaceFlinger listener fatal: {error}");
                std::process::exit(1);
            }
        })
        .map_err(|error| format!("start SurfaceFlinger bridge thread: {error}"))?;

    let _control_thread = std::thread::Builder::new()
        .name("larksdroid-task-control".to_owned())
        .spawn(move || {
            if let Err(error) = coordinator.serve(control_listener) {
                eprintln!("LarksDroid task-control listener fatal: {error}");
                std::process::exit(1);
            }
        })
        .map_err(|error| format!("start task-control listener: {error}"))?;

    ProcessState::join_thread_pool();
    Err("Binder thread pool exited unexpectedly".to_owned())
}

fn arguments() -> Result<(PathBuf, PathBuf), String> {
    let mut arguments = std::env::args_os().skip(1);
    let socket = arguments
        .next()
        .map_or_else(|| PathBuf::from(DEFAULT_SOCKET), PathBuf::from);
    let render_node = arguments
        .next()
        .map_or_else(|| PathBuf::from(DEFAULT_RENDER_NODE), PathBuf::from);
    if arguments.next().is_some() {
        return Err("usage: composer-service [LARKS_SOCKET [DRM_RENDER_NODE]]".to_owned());
    }
    Ok((socket, render_node))
}

fn handshake(socket: &ProtocolSocket) -> Result<u64, String> {
    socket
        .send_android(
            &AndroidMessage::ClientHello {
                min_major: PROTOCOL_MAJOR,
                max_major: PROTOCOL_MAJOR,
                capabilities: capability::REQUIRED_V1
                    | capability::TASK_ACTIVATION
                    | capability::DIRECT_INPUT
                    | capability::LAZY_RENDER_TARGETS
                    | capability::SCENE_PRESENTATION
                    | capability::HOST_CLOCK
                    | capability::KEEP_SCREEN_ON
                    | capability::TASK_DENSITY
                    | capability::TASK_PARENTS
                    | capability::TASK_ORIENTATION
                    | capability::SYSTEM_BARS,
            },
            &[],
        )
        .map_err(|error| format!("send ClientHello: {error}"))?;
    match socket
        .receive_larks()
        .map_err(|error| format!("receive ServerHello: {error}"))?
        .message
    {
        LarksMessage::ServerHello {
            major,
            capabilities,
            ..
        } if major == PROTOCOL_MAJOR
            && capabilities & (capability::REQUIRED_V1 | capability::DIRECT_INPUT)
                == capability::REQUIRED_V1 | capability::DIRECT_INPUT =>
        {
            Ok(capabilities)
        }
        LarksMessage::Error { message, .. } => {
            Err(format!("Larks rejected handshake: {message}"))
        }
        _ => Err("Larks returned an incompatible handshake response".to_owned()),
    }
}

fn event_loop(
    sink: &LarksPresentationSink,
    session: &SharedSession,
    lifecycle: &ComposerLifecycle,
    coordinator: &TaskCoordinator,
    input: &InputHandoff,
) -> Result<(), String> {
    let mut receive_buffer = vec![0; larksdroid_larks_protocol::MAX_PACKET_BYTES];
    loop {
        let received = sink
            .socket()
            .receive_larks_into(&mut receive_buffer)
            .map_err(|error| error.to_string())?;
        let message = received.message;
        match message {
            LarksMessage::RequestInputChannel { generation } => input.request(generation)?,
            LarksMessage::Ping { cookie } => sink
                .socket()
                .send_android(&AndroidMessage::Pong { cookie }, &[])
                .map_err(|error| error.to_string())?,
            LarksMessage::FrameGrant {
                latch_nanos,
                period_nanos,
                ..
            } => lifecycle.frame_grant(latch_nanos, period_nanos),
            LarksMessage::Error { message, .. } => {
                return Err(format!("Larks protocol error: {message}"));
            }
            LarksMessage::ServerHello { .. } => {
                return Err("repeated Larks ServerHello".to_owned());
            }
            LarksMessage::DisplayPower { .. } | LarksMessage::Input { .. } => {
                return Err(
                    "legacy input forwarding is retired; native input capability is required"
                        .into(),
                );
            }
            LarksMessage::RegisterRenderTarget {
                object,
                configure_serial,
                buffer,
            } => {
                if coordinator.is_retired(object) || coordinator.is_removing(object) {
                    continue;
                }
                if let Err(error) = sink.register_render_target(
                    object,
                    configure_serial,
                    buffer,
                    received.descriptors,
                ) {
                    // Retirement may complete between the phase check above
                    // and acquiring the sink's task map.
                    if coordinator.is_removing(object) || coordinator.is_retired(object) {
                        continue;
                    }
                    return Err(error.to_string());
                }
            }
            LarksMessage::UnregisterRenderTarget { object, buffer } => {
                if coordinator.is_retired(object) || coordinator.is_removing(object) {
                    continue;
                }
                if let Err(error) = sink.unregister_render_target(object, buffer) {
                    if coordinator.is_removing(object) || coordinator.is_retired(object) {
                        continue;
                    }
                    return Err(error.to_string());
                }
            }
            LarksMessage::ScenePresented {
                object,
                timestamp_nanos,
                refresh_period_nanos,
                ..
            } => {
                if !coordinator.is_retired(object)
                    && !coordinator.is_removing(object)
                    && coordinator.is_direct_task(object)
                {
                    lifecycle.observe_presentation(timestamp_nanos, refresh_period_nanos);
                }
            }
            task_message => {
                if let LarksMessage::Presented {
                    timestamp_nanos,
                    refresh_period_nanos,
                    ..
                } = &task_message
                {
                    lifecycle.observe_presentation(*timestamp_nanos, *refresh_period_nanos);
                }
                let object = task_object(&task_message)
                    .ok_or_else(|| "task event omitted object identity".to_owned())?;
                if coordinator.is_retired(object)
                    || (coordinator.is_removing(object)
                        && !matches!(task_message, LarksMessage::BufferReleased { .. }))
                {
                    continue;
                }
                let display = match sink.display_for_object(object) {
                    Ok(display) => display,
                    Err(_) if coordinator.is_retired(object) => continue,
                    Err(error) => return Err(error.to_string()),
                };
                let event = {
                    let mut session = session
                        .lock()
                        .map_err(|_| "Composer session lock is poisoned".to_owned())?;
                    let event = sink
                        .apply_task_event(&mut session, &task_message)
                        .map_err(|error| error.to_string())?;
                    if let AppliedLarksEvent::Configure { serial, .. } = event {
                        sink.acknowledge_configure(&mut session, display, serial)
                            .map_err(|error| error.to_string())?;
                    }
                    event
                };
                // A configure has completed once its state has been applied and
                // acknowledged to Larks. Wake the reservation before invoking
                // Android's hotplug callback: during SurfaceFlinger bootstrap
                // that callback may wait for the reservation owner to proceed.
                if let AppliedLarksEvent::Configure { .. } = &event {
                    coordinator.display_connected(object)?;
                }
                dispatch_event(lifecycle, coordinator, object, display, event)?;
            }
        }
    }
}

fn dispatch_event(
    lifecycle: &ComposerLifecycle,
    coordinator: &TaskCoordinator,
    object: TaskObjectId,
    display: larksdroid_composer::DisplayId,
    event: AppliedLarksEvent,
) -> Result<(), String> {
    match event {
        AppliedLarksEvent::Configure { width, height, .. } => {
            if coordinator.is_direct_task(object) {
                if let Err(error) = coordinator.queue_window_command(
                    object,
                    larksdroid_task_control::TaskAction::Resize { width, height },
                ) {
                    eprintln!(
                        "LarksDroid deferred Android object {} bounds: {error}",
                        object.0
                    );
                }
                return Ok(());
            }
            if lifecycle
                .is_connected(display)
                .map_err(|error| format!("query hotplug state: {error:?}"))?
            {
                lifecycle
                    .refresh(display)
                    .map_err(|error| format!("refresh task display: {error:?}"))?;
            } else {
                lifecycle
                    .connect_display(display)
                    .map_err(|error| format!("connect task display: {error:?}"))?;
            }
        }
        AppliedLarksEvent::Presented(_) => {}
        AppliedLarksEvent::Density { dpi } => {
            if coordinator.is_direct_task(object) {
                // Queued before the configure's resize, so Android lays the
                // task out once at its new size and density.
                if let Err(error) = coordinator.queue_window_command(
                    object,
                    larksdroid_task_control::TaskAction::Density { dpi },
                ) {
                    eprintln!(
                        "LarksDroid deferred Android object {} density: {error}",
                        object.0
                    );
                }
            } else if let Err(error) = coordinator.queue_new_task_density(object, dpi) {
                // On the bootstrap display: the density tasks are created at.
                eprintln!("LarksDroid deferred the density of new tasks: {error}");
            }
        }
        AppliedLarksEvent::Visibility {
            visibility,
            focused,
        } => {
            if coordinator.is_direct_task(object) {
                use larksdroid_task_control::TaskAction;
                // A minimized window stops its Android task; Android ignores
                // repeats, so every report is mirrored without local state.
                let hidden = visibility == Visibility::Hidden;
                let focus = (focused && !hidden).then_some(TaskAction::Focus);
                let show = if hidden { TaskAction::Hide } else { TaskAction::Show };
                for action in std::iter::once(show).chain(focus) {
                    if let Err(error) = coordinator.queue_window_command(object, action) {
                        eprintln!(
                            "LarksDroid deferred Android object {} {action:?}: {error}",
                            object.0
                        );
                    }
                }
            }
        }
        AppliedLarksEvent::FormatFeedback { .. }
        | AppliedLarksEvent::Insets { .. }
        | AppliedLarksEvent::BufferReleased(_) => {}
        AppliedLarksEvent::Close => {
            if !coordinator.is_direct_task(object) {
                eprintln!(
                    "LarksDroid ignored close for non-task display {display:?} object={}",
                    object.0
                );
                return Ok(());
            }
            if let Err(error) =
                coordinator.queue_window_command(object, larksdroid_task_control::TaskAction::Close)
            {
                eprintln!(
                    "LarksDroid could not request Android object {} removal for host close: {error}",
                    object.0
                );
            }
        }
        AppliedLarksEvent::Input { .. } => {
            return Err("legacy task input forwarding is retired".into());
        }
    }
    Ok(())
}

fn task_object(message: &LarksMessage) -> Option<TaskObjectId> {
    match message {
        LarksMessage::FormatFeedback { object, .. }
        | LarksMessage::RegisterRenderTarget { object, .. }
        | LarksMessage::UnregisterRenderTarget { object, .. }
        | LarksMessage::Configure { object, .. }
        | LarksMessage::Insets { object, .. }
        | LarksMessage::Density { object, .. }
        | LarksMessage::Visibility { object, .. }
        | LarksMessage::Close { object }
        | LarksMessage::BufferReleased { object, .. }
        | LarksMessage::Presented { object, .. }
        | LarksMessage::ScenePresented { object, .. }
        | LarksMessage::Input { object, .. } => Some(*object),
        LarksMessage::Error { object, .. } => *object,
        LarksMessage::ServerHello { .. }
        | LarksMessage::RequestInputChannel { .. }
        | LarksMessage::DisplayPower { .. }
        | LarksMessage::Ping { .. }
        | LarksMessage::FrameGrant { .. } => None,
    }
}
