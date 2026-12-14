//! Optional declaration that Android already supplies application insets.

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
        wayland_scanner::generate_interfaces!("protocol/larks-insets-v1.xml");
    }
    use self::__interfaces::*;
    wayland_scanner::generate_client_code!("protocol/larks-insets-v1.xml");
}

use wayland_client::{Connection, Dispatch, QueueHandle};

use super::{App, TaskObjectId};
use protocol::larks_keyboard_inset_v1;
pub(super) use protocol::{
    larks_insets_manager_v1::LarksInsetsManagerV1,
    larks_keyboard_inset_v1::LarksKeyboardInsetV1,
};
wayland_client::delegate_noop!(super::App: ignore LarksInsetsManagerV1);

impl Dispatch<LarksKeyboardInsetV1, TaskObjectId> for App {
    fn event(
        state: &mut Self,
        _: &LarksKeyboardInsetV1,
        event: larks_keyboard_inset_v1::Event,
        object: &TaskObjectId,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let larks_keyboard_inset_v1::Event::Inset { height, .. } = event;
        let scale_120 = state
            .tasks
            .get(object)
            .map_or(120, |task| task.applied_scale_120.max(120));
        let px = ((u64::from(height) * u64::from(scale_120) + 60) / 120) as u32;
        state.text_input.set_keyboard_inset(px);
    }
}
