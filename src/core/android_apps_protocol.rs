//! Wire protocol between the guest `portal-android-app` Wayland client and
//! Portal's host-side Shizuku zero-copy bridge (`/tmp/portal-android-apps/bridge.sock`).

use std::mem::size_of;

pub const GUEST_DIR: &str = "/tmp/portal-android-apps";
pub const GUEST_SOCKET: &str = "/tmp/portal-android-apps/bridge.sock";
pub const HOST_SUBDIR: &str = "android-apps";

// Guest -> Host
pub const MSG_LIST_APPS: u32 = 1;
pub const MSG_OPEN: u32 = 2;
pub const MSG_RESIZE: u32 = 3;
pub const MSG_POINTER: u32 = 4;
pub const MSG_SCROLL: u32 = 5;
pub const MSG_TOUCH: u32 = 6;
pub const MSG_KEY: u32 = 7;
pub const MSG_FRAME_RELEASE: u32 = 8;
pub const MSG_NAV_BACK: u32 = 9;
pub const MSG_FINGER_SCROLL: u32 = 10;
pub const MSG_PINCH: u32 = 11;
pub const MSG_TEXT: u32 = 12;
pub const MSG_SYNC_ICONS: u32 = 13;
pub const MSG_FOCUS: u32 = 14;
pub const MSG_PREFER_SHM: u32 = 15;

// Host -> Guest
pub const MSG_APPS_JSON: u32 = 101;
pub const MSG_OPENED: u32 = 102;
pub const MSG_FRAME: u32 = 200;
pub const MSG_ERROR: u32 = 201;
pub const MSG_CLOSED: u32 = 202;
pub const MSG_TITLE: u32 = 203;

/// `DRM_FORMAT_XBGR8888` (`'XB24'`).
pub const DRM_FORMAT_XBGR8888: u32 = 0x3432_4258;
/// `DRM_FORMAT_XRGB8888` (`'XR24'`, mandatory `WL_SHM_FORMAT_XRGB8888`).
pub const DRM_FORMAT_XRGB8888: u32 = 0x3432_5258;

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct MsgHeader {
    pub kind: u32,
    pub bytes: u32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct OpenMsg {
    pub width: u32,
    pub height: u32,
    pub dpi: u32,
    pub pkg_len: u32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct OpenedMsg {
    pub status: i32,
    pub display_id: i32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct ResizeMsg {
    pub width: u32,
    pub height: u32,
    pub dpi: u32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default)]
pub struct PointerMsg {
    pub action: u32,
    pub x: f32,
    pub y: f32,
    pub button: u32,
    pub buttons: u32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default)]
pub struct ScrollMsg {
    pub x: f32,
    pub y: f32,
    pub hscroll: f32,
    pub vscroll: f32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default)]
pub struct TouchMsg {
    pub action: u32,
    pub pointer_id: i32,
    pub x: f32,
    pub y: f32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct KeyMsg {
    pub evdev_code: u32,
    pub pressed: u32,
    pub meta_state: u32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FrameReleaseMsg {
    pub seq: u64,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default)]
pub struct FingerScrollMsg {
    pub phase: u32, // 0 = update (auto-begins), 1 = end (fling), 2 = cancel
    pub x: f32,
    pub y: f32,
    pub dx: f32,
    pub dy: f32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default)]
pub struct PinchMsg {
    pub phase: u32, // 0 = begin, 1 = update, 2 = end, 3 = cancel
    pub x: f32,
    pub y: f32,
    pub scale: f32,
}

#[repr(C, packed)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FrameMsg {
    pub width: u32,
    pub height: u32,
    pub stride_bytes: u32,
    pub drm_format: u32,
    pub modifier: u64,
    pub seq: u64,
    pub buffer_id: u64,
    pub flags: u32,
}

pub const FRAME_FLAG_HAS_FENCE: u32 = 1 << 0;
pub const FRAME_FLAG_HAS_FD: u32 = 1 << 1;
/// Attached or cached fd is a linear `memfd` for `wl_shm_create_pool`.
pub const FRAME_FLAG_SHM: u32 = 1 << 2;

const _: [(); 8] = [(); size_of::<MsgHeader>()];
const _: [(); 16] = [(); size_of::<OpenMsg>()];
const _: [(); 8] = [(); size_of::<OpenedMsg>()];
const _: [(); 12] = [(); size_of::<ResizeMsg>()];
const _: [(); 20] = [(); size_of::<PointerMsg>()];
const _: [(); 16] = [(); size_of::<ScrollMsg>()];
const _: [(); 16] = [(); size_of::<TouchMsg>()];
const _: [(); 12] = [(); size_of::<KeyMsg>()];
const _: [(); 8] = [(); size_of::<FrameReleaseMsg>()];
const _: [(); 20] = [(); size_of::<FingerScrollMsg>()];
const _: [(); 16] = [(); size_of::<PinchMsg>()];
const _: [(); 44] = [(); size_of::<FrameMsg>()];

/// Mesa's `fdl6_layout_image` aligns linear `RGBA_8888` rows to multiples of 4.
/// Keep requested `VirtualDisplay` / `ImageReader` dimensions aligned and clamped.
pub fn round_up_4(value: u32) -> u32 {
    let clamped = value.clamp(320, 4096);
    (clamped + 3) & !3
}

/// Convert a packed struct to bytes.
pub fn as_bytes<T: Copy>(value: &T) -> &[u8] {
    // SAFETY: all wire types above are packed plain-old-data with no padding.
    unsafe { std::slice::from_raw_parts(std::ptr::from_ref(value).cast::<u8>(), size_of::<T>()) }
}

/// Parse a `MsgHeader` from 8 little/native-endian bytes.
pub fn decode_header(buf: &[u8; 8]) -> MsgHeader {
    MsgHeader {
        kind: u32::from_ne_bytes([buf[0], buf[1], buf[2], buf[3]]),
        bytes: u32::from_ne_bytes([buf[4], buf[5], buf[6], buf[7]]),
    }
}

/// Encode a `MsgHeader` into 8 native-endian bytes.
pub fn encode_header(kind: u32, bytes: u32) -> [u8; 8] {
    let mut out = [0u8; 8];
    out[0..4].copy_from_slice(&kind.to_ne_bytes());
    out[4..8].copy_from_slice(&bytes.to_ne_bytes());
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rounds_and_clamps_dimensions_to_multiple_of_four() {
        assert_eq!(round_up_4(0), 320);
        assert_eq!(round_up_4(321), 324);
        assert_eq!(round_up_4(720), 720);
        assert_eq!(round_up_4(1081), 1084);
        assert_eq!(round_up_4(9999), 4096);
    }

    #[test]
    fn header_round_trips() {
        let raw = encode_header(MSG_FRAME, 36);
        let parsed = decode_header(&raw);
        let (kind, bytes) = (parsed.kind, parsed.bytes);
        assert_eq!((kind, bytes), (MSG_FRAME, 36));
    }

    #[test]
    fn frame_msg_wire_layout_matches_guest_client() {
        let msg = FrameMsg {
            width: 1280,
            height: 720,
            stride_bytes: 5120,
            drm_format: DRM_FORMAT_XBGR8888,
            modifier: 0x0500_0000_0000_0001,
            seq: 42,
            buffer_id: 0x1122_3344_5566_7788,
            flags: FRAME_FLAG_HAS_FENCE | FRAME_FLAG_HAS_FD,
        };
        let bytes = as_bytes(&msg);
        assert_eq!(bytes.len(), 44);
        assert_eq!(u32::from_ne_bytes(bytes[0..4].try_into().unwrap()), 1280);
        assert_eq!(u32::from_ne_bytes(bytes[4..8].try_into().unwrap()), 720);
        assert_eq!(u32::from_ne_bytes(bytes[8..12].try_into().unwrap()), 5120);
        assert_eq!(
            u32::from_ne_bytes(bytes[12..16].try_into().unwrap()),
            DRM_FORMAT_XBGR8888
        );
        assert_eq!(
            u64::from_ne_bytes(bytes[16..24].try_into().unwrap()),
            0x0500_0000_0000_0001
        );
        assert_eq!(u64::from_ne_bytes(bytes[24..32].try_into().unwrap()), 42);
        assert_eq!(
            u64::from_ne_bytes(bytes[32..40].try_into().unwrap()),
            0x1122_3344_5566_7788
        );
        assert_eq!(
            u32::from_ne_bytes(bytes[40..44].try_into().unwrap()),
            FRAME_FLAG_HAS_FENCE | FRAME_FLAG_HAS_FD
        );
    }

    #[test]
    fn finger_scroll_and_pinch_wire_layout_match_guest_client() {
        let scroll = FingerScrollMsg {
            phase: 0,
            x: 100.5,
            y: 200.25,
            dx: -12.0,
            dy: 34.5,
        };
        let sb = as_bytes(&scroll);
        assert_eq!(sb.len(), 20);
        assert_eq!(u32::from_ne_bytes(sb[0..4].try_into().unwrap()), 0);
        assert_eq!(f32::from_ne_bytes(sb[4..8].try_into().unwrap()), 100.5);
        assert_eq!(f32::from_ne_bytes(sb[8..12].try_into().unwrap()), 200.25);
        assert_eq!(f32::from_ne_bytes(sb[12..16].try_into().unwrap()), -12.0);
        assert_eq!(f32::from_ne_bytes(sb[16..20].try_into().unwrap()), 34.5);

        let pinch = PinchMsg {
            phase: 1,
            x: 320.0,
            y: 240.0,
            scale: 1.5,
        };
        let pb = as_bytes(&pinch);
        assert_eq!(pb.len(), 16);
        assert_eq!(u32::from_ne_bytes(pb[0..4].try_into().unwrap()), 1);
        assert_eq!(f32::from_ne_bytes(pb[4..8].try_into().unwrap()), 320.0);
        assert_eq!(f32::from_ne_bytes(pb[8..12].try_into().unwrap()), 240.0);
        assert_eq!(f32::from_ne_bytes(pb[12..16].try_into().unwrap()), 1.5);
    }

    #[test]
    fn text_sync_closed_title_message_ids_are_distinct() {
        let ids = [
            MSG_LIST_APPS,
            MSG_OPEN,
            MSG_RESIZE,
            MSG_POINTER,
            MSG_SCROLL,
            MSG_TOUCH,
            MSG_KEY,
            MSG_FRAME_RELEASE,
            MSG_NAV_BACK,
            MSG_FINGER_SCROLL,
            MSG_PINCH,
            MSG_TEXT,
            MSG_SYNC_ICONS,
            MSG_FOCUS,
            MSG_PREFER_SHM,
            MSG_APPS_JSON,
            MSG_OPENED,
            MSG_FRAME,
            MSG_ERROR,
            MSG_CLOSED,
            MSG_TITLE,
        ];
        for (i, &a) in ids.iter().enumerate() {
            for &b in &ids[i + 1..] {
                assert_ne!(a, b);
            }
        }
    }
}
