// portal-android-app — guest Wayland client for zero-copy Android app windows.
//
// One process per Android app session. It talks to Portal's host-side Shizuku
// bridge over /tmp/portal-android-apps/bridge.sock (bind-mounted by
// session_binds(), protocol: src/core/android_apps_protocol.rs) and renders
// each Android VirtualDisplay frame as a Wayland buffer imported zero-copy
// from the ImageReader dma-buf (XBGR8888, possibly UBWC-compressed).
//
// Usage:
//   portal-android-app list
//       Query launchable Android apps and print the JSON to stdout.
//   portal-android-app sync-desktop
//       Export Android app icons and sync ~/.local/share/applications/*.desktop.
//   portal-android-app open <package> [width height dpi]
//       Open <package> in a Wayland window (default 1280x800 @ 160 dpi).
//   portal-android-app --socket PATH ...   Override the bridge socket.
//
// Wire protocol (see src/core/android_apps_protocol.rs):
//   Host -> guest: MSG_APPS_JSON(101) MSG_OPENED(102) MSG_FRAME(200)
//                  MSG_ERROR(201) MSG_CLOSED(202) MSG_TITLE(203)
//   Guest -> host: MSG_LIST_APPS(1) MSG_OPEN(2) MSG_RESIZE(3) MSG_POINTER(4)
//                  MSG_SCROLL(5) MSG_TOUCH(6) MSG_KEY(7) MSG_FRAME_RELEASE(8)
//                  MSG_NAV_BACK(9) MSG_FINGER_SCROLL(10) MSG_PINCH(11)
//                  MSG_TEXT(12) MSG_SYNC_ICONS(13) MSG_FOCUS(14)
//   MSG_FRAME carries the dma-buf fd (and optional acquire fence fd) via
//   SCM_RIGHTS attached to the 8-byte header, followed by the 36-byte FrameMsg.

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/timerfd.h>
#include <sys/un.h>
#include <unistd.h>
#include <xkbcommon/xkbcommon-compose.h>
#include <xkbcommon/xkbcommon-keysyms.h>
#include <xkbcommon/xkbcommon.h>

#include <wayland-client.h>

#include "fractional-scale-v1-client-protocol.h"
#include "linux-dmabuf-client-protocol.h"
#include "pointer-gestures-unstable-v1-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-shell-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"

// ---- Wire protocol constants (must match android_apps_protocol.rs) ----

#define MSG_LIST_APPS 1u
#define MSG_OPEN 2u
#define MSG_RESIZE 3u
#define MSG_POINTER 4u
#define MSG_SCROLL 5u
#define MSG_TOUCH 6u
#define MSG_KEY 7u
#define MSG_FRAME_RELEASE 8u
#define MSG_NAV_BACK 9u
#define MSG_FINGER_SCROLL 10u
#define MSG_PINCH 11u
#define MSG_TEXT 12u
#define MSG_SYNC_ICONS 13u
#define MSG_FOCUS 14u
#define MSG_PREFER_SHM 15u

#define MSG_APPS_JSON 101u
#define MSG_OPENED 102u
#define MSG_FRAME 200u
#define MSG_ERROR 201u
#define MSG_CLOSED 202u
#define MSG_TITLE 203u

#define DRM_FORMAT_XBGR8888 0x34324258u
#define DRM_FORMAT_XRGB8888 0x34325258u
#define FRAME_FLAG_HAS_FENCE (1u << 0)
#define FRAME_FLAG_HAS_FD (1u << 1)
#define FRAME_FLAG_SHM (1u << 2)

static void put_u32(uint8_t *p, uint32_t v) { memcpy(p, &v, 4); }
static void put_i32(uint8_t *p, int32_t v) { put_u32(p, (uint32_t)v); }
static void put_f32(uint8_t *p, float v) { memcpy(p, &v, 4); }
static void put_u64(uint8_t *p, uint64_t v) { memcpy(p, &v, 8); }
static uint32_t get_u32(const uint8_t *p, uint32_t off) {
    uint32_t v;
    memcpy(&v, p + off, 4);
    return v;
}
static int32_t get_i32(const uint8_t *p, uint32_t off) { return (int32_t)get_u32(p, off); }
static uint64_t get_u64(const uint8_t *p, uint32_t off) {
    uint64_t v;
    memcpy(&v, p + off, 8);
    return v;
}

#define FRAME_MSG_BYTES 44u
#define DEFAULT_SOCKET "/tmp/portal-android-apps/bridge.sock"
#define MAX_APP_NAME 512

// ---- Bridge connection ----

static int bridge_fd = -1;

// Sends header + payload (+ optional SCM_RIGHTS fds) as one sendmsg. Bridge
// messages are small enough that a partial send cannot happen (the socket
// buffer always accepts 8 + <=36 or <=16 KiB bytes when the peer is alive).
static int bridge_send(uint32_t kind, const void *payload, uint32_t payload_len, const int *fds,
                       int fd_count) {
    uint8_t header[8];
    put_u32(header, kind);
    put_u32(header + 4, payload_len);
    struct msghdr msg;
    struct iovec iov[2];
    memset(&msg, 0, sizeof(msg));
    size_t n = 0;
    iov[n].iov_base = header;
    iov[n].iov_len = 8;
    n++;
    if (payload_len) {
        iov[n].iov_base = (void *)payload;
        iov[n].iov_len = payload_len;
        n++;
    }
    msg.msg_iov = iov;
    msg.msg_iovlen = n;

    char control[CMSG_SPACE(sizeof(int) * 2)];
    if (fd_count > 0) {
        memset(control, 0, sizeof(control));
        msg.msg_control = control;
        msg.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)fd_count);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int) * (size_t)fd_count);
        memcpy(CMSG_DATA(cmsg), fds, sizeof(int) * (size_t)fd_count);
    }
    ssize_t sent;
    do {
        sent = sendmsg(bridge_fd, &msg, MSG_NOSIGNAL);
    } while (sent < 0 && errno == EINTR);
    if (sent < 0 || (size_t)sent < 8 + (size_t)payload_len) {
        if (sent >= 0) errno = EIO;
        return -1;
    }
    return 0;
}

static int bridge_send_msg(uint32_t kind, const void *payload, uint32_t payload_len) {
    return bridge_send(kind, payload, payload_len, NULL, 0);
}

// Reads exactly `len` bytes, blocking. Returns 0 or -1 (peer closed / error).
static int read_exact(uint8_t *buf, size_t len) {
    while (len > 0) {
        ssize_t r = read(bridge_fd, buf, len);
        if (r == 0) return -1;
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        buf += (size_t)r;
        len -= (size_t)r;
    }
    return 0;
}

// Receives one bridge message. `fds` receives up to 2 received fds (closed by
// caller if unused). Returns 0, or -1 on EOF/error.
static int bridge_recv(uint32_t *kind, uint8_t **payload, uint32_t *payload_len, int *fds,
                       int *fd_count) {
    uint8_t header[8];
    struct msghdr msg;
    struct iovec iov = {.iov_base = header, .iov_len = 8};
    char control[CMSG_SPACE(sizeof(int) * 2)];
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);
    ssize_t r;
    do {
        r = recvmsg(bridge_fd, &msg, MSG_CMSG_CLOEXEC);
    } while (r < 0 && errno == EINTR);
    if (r <= 0) return -1;
    if ((size_t)r < 8) return -1; // The header is always sent atomically.
    *kind = get_u32(header, 0);
    uint32_t bytes = get_u32(header, 4);
    *payload = NULL;
    *payload_len = 0;
    *fd_count = 0;
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
            int count = (int)((cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            if (count > 2) count = 2;
            memcpy(fds, CMSG_DATA(cmsg), sizeof(int) * (size_t)count);
            *fd_count = count;
        }
    }
    if (bytes > 16u * 1024u * 1024u) return -1;
    if (bytes > 0) {
        uint8_t *buf = malloc(bytes);
        if (!buf) return -1;
        if (read_exact(buf, bytes) < 0) {
            free(buf);
            return -1;
        }
        *payload = buf;
        *payload_len = bytes;
    }
    return 0;
}

// ---- Wayland state ----

static struct wl_display *display;
static struct wl_registry *registry;
static struct wl_compositor *compositor;
static struct xdg_wm_base *wm_base;
static struct zxdg_decoration_manager_v1 *decoration_manager;
static struct wl_seat *seat;
static struct zwp_linux_dmabuf_v1 *dmabuf;
static struct wl_shm *shm;
static struct wp_viewporter *viewporter;
static struct wp_fractional_scale_manager_v1 *fractional_scale_manager;

static struct wl_surface *surface;
static struct wp_viewport *viewport;
static struct wp_fractional_scale_v1 *fractional_scale;
static struct xdg_surface *xdg_surface;
static struct xdg_toplevel *xdg_toplevel;
static struct zxdg_toplevel_decoration_v1 *toplevel_decoration;
static int configured = 0;
static int decoration_configured = 0;
static int have_configure_size = 0;
static int logical_w = 0, logical_h = 0;
static int pending_w = 0, pending_h = 0;
static uint32_t scale120 = 120; // 120 = 1.0x (e.g. 204 = 1.7x).
static int frame_w = 0, frame_h = 0;
static uint32_t sent_w = 0, sent_h = 0, sent_dpi = 0;
static int cli_dpi = 0; // 0 = auto-scale from 160 * scale120 / 120.
static int session_opened = 0;
static int has_buffer = 0;
static int geometry_dirty = 1;
static int resize_timer_fd = -1;

static uint32_t round_up_4_clamped(uint32_t v) {
    if (v < 320u) v = 320u;
    if (v > 4096u) v = 4096u;
    return (v + 3u) & ~3u;
}

static uint32_t scale_dim(int logical, uint32_t s120) {
    if (logical < 1) logical = 1;
    uint32_t px = (uint32_t)(((uint64_t)(uint32_t)logical * s120 + 60u) / 120u);
    return round_up_4_clamped(px);
}

static uint32_t scale_dpi(int explicit_dpi, uint32_t s120) {
    uint32_t dpi = explicit_dpi > 0 ? (uint32_t)explicit_dpi : (160u * s120 + 60u) / 120u;
    if (dpi < 120u) dpi = 120u;
    if (dpi > 640u) dpi = 640u;
    return dpi;
}

static void apply_surface_geometry(void) {
    if (logical_w <= 0 || logical_h <= 0) return;
    if (viewport) wp_viewport_set_destination(viewport, logical_w, logical_h);
    if (xdg_surface) xdg_surface_set_window_geometry(xdg_surface, 0, 0, logical_w, logical_h);
    if (compositor && surface) {
        struct wl_region *opaque = wl_compositor_create_region(compositor);
        wl_region_add(opaque, 0, 0, logical_w, logical_h);
        wl_surface_set_opaque_region(surface, opaque);
        wl_region_destroy(opaque);
    }
    geometry_dirty = 0;
}

static void schedule_resize_if_needed(void) {
    if (!session_opened || resize_timer_fd < 0 || logical_w <= 0 || logical_h <= 0) return;
    uint32_t want_w = scale_dim(logical_w, scale120);
    uint32_t want_h = scale_dim(logical_h, scale120);
    uint32_t want_dpi = scale_dpi(cli_dpi, scale120);
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    if (want_w != sent_w || want_h != sent_h || want_dpi != sent_dpi) {
        its.it_value.tv_nsec = 80 * 1000 * 1000; // 80 ms debounce
    }
    timerfd_settime(resize_timer_fd, 0, &its, NULL);
}

static void surface_to_android(float sx, float sy, float *ax, float *ay) {
    float x = sx;
    float y = sy;
    if (viewport && logical_w > 0 && logical_h > 0 && frame_w > 0 && frame_h > 0) {
        x = sx * ((float)frame_w / (float)logical_w);
        y = sy * ((float)frame_h / (float)logical_h);
    }
    if (frame_w > 0) {
        if (x < 0.0f) x = 0.0f;
        if (x > (float)(frame_w - 1)) x = (float)(frame_w - 1);
    }
    if (frame_h > 0) {
        if (y < 0.0f) y = 0.0f;
        if (y > (float)(frame_h - 1)) y = (float)(frame_h - 1);
    }
    *ax = x;
    *ay = y;
}

#define BUFFER_CACHE_MAX 16

struct cached_buffer {
    uint64_t buffer_id;
    uint32_t width, height, stride, format;
    uint64_t modifier;
    struct wl_buffer *wl_buf;
    uint64_t in_use_seq;
    int busy;
    int retire_on_release;
    int used;
    uint64_t last_used_seq;
};
static struct cached_buffer buffer_cache[BUFFER_CACHE_MAX];

static struct wl_callback *frame_cb = NULL;
static int has_pending_frame = 0;
static struct cached_buffer *pending_entry = NULL;
static uint64_t pending_seq = 0;
static uint32_t pending_frame_w = 0, pending_frame_h = 0;

static void send_frame_release(uint64_t seq) {
    if (!seq || bridge_fd < 0) return;
    uint8_t buf[8];
    put_u64(buf, seq);
    bridge_send_msg(MSG_FRAME_RELEASE, buf, 8);
}

static void commit_pending_frame(void);

static void frame_cb_done(void *data, struct wl_callback *cb, uint32_t cb_time) {
    (void)data;
    (void)cb_time;
    wl_callback_destroy(cb);
    if (frame_cb == cb) frame_cb = NULL;
    if (has_pending_frame) commit_pending_frame();
}

static const struct wl_callback_listener frame_cb_listener = {
    .done = frame_cb_done,
};

static void commit_pending_frame(void) {
    if (!has_pending_frame || !pending_entry || !pending_entry->used || !pending_entry->wl_buf) {
        has_pending_frame = 0;
        pending_entry = NULL;
        return;
    }
    struct cached_buffer *entry = pending_entry;
    uint64_t seq = pending_seq;
    uint32_t w = pending_frame_w;
    uint32_t h = pending_frame_h;
    has_pending_frame = 0;
    pending_entry = NULL;
    if (entry->busy) {
        send_frame_release(seq);
        return;
    }
    entry->busy = 1;
    entry->in_use_seq = seq;

    int dims_changed = (frame_w != (int)w || frame_h != (int)h);
    frame_w = (int)w;
    frame_h = (int)h;
    if (logical_w <= 0 || logical_h <= 0) {
        logical_w = frame_w;
        logical_h = frame_h;
        geometry_dirty = 1;
    }

    if (!frame_cb) {
        frame_cb = wl_surface_frame(surface);
        wl_callback_add_listener(frame_cb, &frame_cb_listener, NULL);
    }
    wl_surface_attach(surface, entry->wl_buf, 0, 0);
    if (dims_changed || geometry_dirty) apply_surface_geometry();
    if (wl_compositor_get_version(compositor) >= 4u)
        wl_surface_damage_buffer(surface, 0, 0, (int32_t)w, (int32_t)h);
    else
        wl_surface_damage(surface, 0, 0, INT32_MAX, INT32_MAX);
    wl_surface_commit(surface);
    has_buffer = 1;
}

// ---- Pointer ----

static struct wl_pointer *wl_pointer_obj;
static struct zwp_pointer_gestures_v1 *pointer_gestures;
static struct zwp_pointer_gesture_pinch_v1 *pinch_gesture;

static uint32_t pointer_buttons = 0; // Android MotionEvent button mask.
static int pointer_inside = 0;
static float pointer_x = 0, pointer_y = 0;
static int pointer_motion_pending = 0;
static int pointer_has_last_sent = 0;
static float pointer_last_ax = -1.0f, pointer_last_ay = -1.0f;
static uint32_t pointer_last_buttons = 0;

// Pending axis events within one wl_pointer.frame.
static int axis_has_source = 0;
static uint32_t axis_source = 0;
static int axis_has_h = 0, axis_has_v = 0;
static float axis_h = 0.0f, axis_v = 0.0f;
static int axis_stopped = 0;
// KWin's Anland backend scales finger axis values by 0.1 so Qt's angleDelta
// (12 times the axis) stays usable. Android apps consume the axis as pixels.
static float finger_scroll_gain = 1.0f;
static int finger_scroll_active = 0;
static int pinch_active = 0;
static float pinch_scale = 1.0f;

static void send_finger_scroll(uint32_t phase, float dx_px, float dy_px) {
    float ax, ay;
    surface_to_android(pointer_x, pointer_y, &ax, &ay);
    uint8_t buf[20];
    put_u32(buf, phase);
    put_f32(buf + 4, ax);
    put_f32(buf + 8, ay);
    put_f32(buf + 12, dx_px);
    put_f32(buf + 16, dy_px);
    bridge_send_msg(MSG_FINGER_SCROLL, buf, sizeof(buf));
}

static void end_finger_scroll(uint32_t phase) {
    if (!finger_scroll_active) return;
    send_finger_scroll(phase, 0.0f, 0.0f);
    finger_scroll_active = 0;
}

static void send_pinch(uint32_t phase, float scale) {
    float ax, ay;
    surface_to_android(pointer_x, pointer_y, &ax, &ay);
    uint8_t buf[16];
    put_u32(buf, phase);
    put_f32(buf + 4, ax);
    put_f32(buf + 8, ay);
    put_f32(buf + 12, scale);
    bridge_send_msg(MSG_PINCH, buf, sizeof(buf));
}

static void pinch_handle_begin(void *data, struct zwp_pointer_gesture_pinch_v1 *pg,
                               uint32_t serial, uint32_t time, struct wl_surface *s,
                               uint32_t fingers) {
    (void)data;
    (void)pg;
    (void)serial;
    (void)time;
    (void)s;
    (void)fingers;
    end_finger_scroll(2u);
    pinch_active = 1;
    pinch_scale = 1.0f;
    send_pinch(0u, 1.0f);
}
static void pinch_handle_update(void *data, struct zwp_pointer_gesture_pinch_v1 *pg,
                                uint32_t time, wl_fixed_t dx, wl_fixed_t dy, wl_fixed_t scale,
                                wl_fixed_t rotation) {
    (void)data;
    (void)pg;
    (void)time;
    (void)dx;
    (void)dy;
    (void)rotation;
    if (!pinch_active) return;
    pinch_scale = (float)wl_fixed_to_double(scale);
    send_pinch(1u, pinch_scale);
}
static void pinch_handle_end(void *data, struct zwp_pointer_gesture_pinch_v1 *pg, uint32_t serial,
                             uint32_t time, int32_t cancelled) {
    (void)data;
    (void)pg;
    (void)serial;
    (void)time;
    if (!pinch_active) return;
    pinch_active = 0;
    send_pinch(cancelled ? 3u : 2u, pinch_scale);
}

static const struct zwp_pointer_gesture_pinch_v1_listener pinch_listener = {
    .begin = pinch_handle_begin,
    .update = pinch_handle_update,
    .end = pinch_handle_end,
};

static void maybe_bind_pinch_gesture(void) {
    if (!pointer_gestures || !wl_pointer_obj || pinch_gesture) return;
    pinch_gesture = zwp_pointer_gestures_v1_get_pinch_gesture(pointer_gestures, wl_pointer_obj);
    zwp_pointer_gesture_pinch_v1_add_listener(pinch_gesture, &pinch_listener, NULL);
}

static void pointer_send(uint32_t action, float x, float y, uint32_t button) {
    float ax, ay;
    surface_to_android(x, y, &ax, &ay);
    uint8_t buf[20];
    put_u32(buf, action);
    put_f32(buf + 4, ax);
    put_f32(buf + 8, ay);
    put_u32(buf + 12, button);
    put_u32(buf + 16, pointer_buttons);
    bridge_send_msg(MSG_POINTER, buf, sizeof(buf));
}

static uint32_t wayland_button_to_android(uint32_t button) {
    switch (button) {
    case 0x110: return 1; // BTN_LEFT -> BUTTON_PRIMARY
    case 0x111: return 2; // BTN_RIGHT -> BUTTON_SECONDARY
    case 0x112: return 4; // BTN_MIDDLE -> BUTTON_TERTIARY
    case 0x113: // BTN_SIDE
    case 0x116: return 8; // BTN_BACK -> BUTTON_BACK
    case 0x114: // BTN_EXTRA
    case 0x115: return 16; // BTN_FORWARD -> BUTTON_FORWARD
    default: return 0;
    }
}

static void flush_pending_pointer_motion(int had_axis) {
    if (!pointer_motion_pending || !pointer_inside) {
        pointer_motion_pending = 0;
        return;
    }
    pointer_motion_pending = 0;
    if (!had_axis && finger_scroll_active) end_finger_scroll(1u);
    float ax, ay;
    surface_to_android(pointer_x, pointer_y, &ax, &ay);
    if (pointer_has_last_sent && ax == pointer_last_ax && ay == pointer_last_ay &&
        pointer_buttons == pointer_last_buttons)
        return;
    pointer_has_last_sent = 1;
    pointer_last_ax = ax;
    pointer_last_ay = ay;
    pointer_last_buttons = pointer_buttons;
    // 7 = ACTION_HOVER_MOVE, 2 = ACTION_MOVE.
    pointer_send(pointer_buttons ? 2u : 7u, pointer_x, pointer_y, 0u);
}

static void pointer_handle_enter(void *data, struct wl_pointer *pointer, uint32_t serial,
                                 struct wl_surface *s, wl_fixed_t sx, wl_fixed_t sy) {
    (void)data;
    (void)pointer;
    (void)serial;
    (void)s;
    pointer_inside = 1;
    pointer_x = wl_fixed_to_double(sx);
    pointer_y = wl_fixed_to_double(sy);
    pointer_has_last_sent = 0;
    pointer_motion_pending = 1;
}
static void pointer_handle_leave(void *data, struct wl_pointer *pointer, uint32_t serial,
                                 struct wl_surface *s) {
    (void)data;
    (void)pointer;
    (void)serial;
    (void)s;
    pointer_motion_pending = 0;
    pointer_has_last_sent = 0;
    end_finger_scroll(2u);
    if (pinch_active) {
        pinch_active = 0;
        send_pinch(3u, pinch_scale);
    }
    axis_has_source = axis_has_h = axis_has_v = axis_stopped = 0;
    axis_h = axis_v = 0.0f;
    // 10 = ACTION_HOVER_EXIT.
    if (pointer_inside && pointer_buttons == 0) pointer_send(10u, pointer_x, pointer_y, 0u);
    pointer_inside = 0;
    pointer_buttons = 0;
}
static void pointer_handle_motion(void *data, struct wl_pointer *pointer, uint32_t time,
                                  wl_fixed_t sx, wl_fixed_t sy) {
    (void)data;
    (void)pointer;
    (void)time;
    pointer_x = wl_fixed_to_double(sx);
    pointer_y = wl_fixed_to_double(sy);
    pointer_motion_pending = 1;
}
static void pointer_handle_button(void *data, struct wl_pointer *pointer, uint32_t serial,
                                  uint32_t time, uint32_t button, uint32_t state) {
    (void)data;
    (void)pointer;
    (void)serial;
    (void)time;
    flush_pending_pointer_motion(0);
    end_finger_scroll(1u);
    if (button == 0x113 || button == 0x116) {
        if (state == WL_POINTER_BUTTON_STATE_PRESSED) bridge_send_msg(MSG_NAV_BACK, NULL, 0);
        return;
    }
    uint32_t android_button = wayland_button_to_android(button);
    if (android_button == 0) return;
    uint32_t prev_buttons = pointer_buttons;
    if (state == WL_POINTER_BUTTON_STATE_PRESSED)
        pointer_buttons |= android_button;
    else
        pointer_buttons &= ~android_button;
    if (!pointer_inside) return;
    // 0 = ACTION_DOWN, 1 = ACTION_UP, 11 = ACTION_BUTTON_PRESS, 12 = ACTION_BUTTON_RELEASE.
    uint32_t action;
    if (state == WL_POINTER_BUTTON_STATE_PRESSED)
        action = (prev_buttons == 0 && pointer_buttons != 0) ? 0u : 11u;
    else
        action = (prev_buttons != 0 && pointer_buttons == 0) ? 1u : 12u;
    float ax, ay;
    surface_to_android(pointer_x, pointer_y, &ax, &ay);
    pointer_has_last_sent = 1;
    pointer_last_ax = ax;
    pointer_last_ay = ay;
    pointer_last_buttons = pointer_buttons;
    pointer_send(action, pointer_x, pointer_y, android_button);
}
static void pointer_handle_axis(void *data, struct wl_pointer *pointer, uint32_t time,
                                uint32_t axis, wl_fixed_t value) {
    (void)data;
    (void)pointer;
    (void)time;
    float v = (float)wl_fixed_to_double(value);
    if (axis == WL_POINTER_AXIS_HORIZONTAL_SCROLL) {
        axis_h += v;
        axis_has_h = 1;
    } else if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL) {
        axis_v += v;
        axis_has_v = 1;
    }
}
static void pointer_handle_frame(void *data, struct wl_pointer *pointer) {
    (void)data;
    (void)pointer;
    int had_axis = axis_has_h || axis_has_v || axis_stopped;
    if (pointer_inside) {
        int is_finger = (axis_has_source &&
                         (axis_source == WL_POINTER_AXIS_SOURCE_FINGER ||
                          axis_source == WL_POINTER_AXIS_SOURCE_CONTINUOUS)) ||
                        (finger_scroll_active && !axis_has_source &&
                         (axis_stopped || axis_has_h || axis_has_v));
        if (is_finger) {
            float sx = (viewport && logical_w > 0 && frame_w > 0)
                           ? (float)frame_w / (float)logical_w
                           : 1.0f;
            float sy = (viewport && logical_h > 0 && frame_h > 0)
                           ? (float)frame_h / (float)logical_h
                           : 1.0f;
            float dx_px = axis_h * sx * finger_scroll_gain;
            float dy_px = axis_v * sy * finger_scroll_gain;
            if (dx_px != 0.0f || dy_px != 0.0f) {
                send_finger_scroll(0u, dx_px, dy_px);
                finger_scroll_active = 1;
            }
            if (axis_stopped && finger_scroll_active) {
                end_finger_scroll(1u);
            }
        } else if (axis_has_h || axis_has_v) {
            end_finger_scroll(1u);
            float ax, ay;
            surface_to_android(pointer_x, pointer_y, &ax, &ay);
            // Wayland: positive = away from the user (scroll down / right).
            // Android: AXIS_VSCROLL positive = scroll up, AXIS_HSCROLL positive = right.
            uint8_t buf[16];
            put_f32(buf, ax);
            put_f32(buf + 4, ay);
            put_f32(buf + 8, axis_h / 15.0f);
            put_f32(buf + 12, -axis_v / 15.0f);
            bridge_send_msg(MSG_SCROLL, buf, sizeof(buf));
        }
        if (!had_axis) flush_pending_pointer_motion(0);
    } else {
        pointer_motion_pending = 0;
    }
    axis_has_source = axis_has_h = axis_has_v = axis_stopped = 0;
    axis_h = axis_v = 0.0f;
}
static void pointer_handle_axis_source(void *data, struct wl_pointer *pointer, uint32_t source) {
    (void)data;
    (void)pointer;
    axis_has_source = 1;
    axis_source = source;
}
static void pointer_handle_axis_stop(void *data, struct wl_pointer *pointer, uint32_t time,
                                     uint32_t axis) {
    (void)data;
    (void)pointer;
    (void)time;
    (void)axis;
    axis_stopped = 1;
}
static void pointer_handle_axis_discrete(void *data, struct wl_pointer *pointer, uint32_t axis,
                                         int32_t discrete) {
    (void)data;
    (void)pointer;
    (void)axis;
    (void)discrete;
}
static void pointer_handle_axis_value120(void *data, struct wl_pointer *pointer, uint32_t axis,
                                         int32_t value120) {
    (void)data;
    (void)pointer;
    (void)axis;
    (void)value120;
}

static const struct wl_pointer_listener pointer_listener = {
    .enter = pointer_handle_enter,
    .leave = pointer_handle_leave,
    .motion = pointer_handle_motion,
    .button = pointer_handle_button,
    .axis = pointer_handle_axis,
    .frame = pointer_handle_frame,
    .axis_source = pointer_handle_axis_source,
    .axis_stop = pointer_handle_axis_stop,
    .axis_discrete = pointer_handle_axis_discrete,
    .axis_value120 = pointer_handle_axis_value120,
};

// ---- Keyboard ----

struct held_key {
    uint32_t raw;
    uint32_t sent;
};

// xkb modifier bit -> Android KeyEvent meta mask.
static uint32_t keyboard_meta = 0;
static struct held_key held_keys[16];
static int held_key_count = 0;
static uint32_t text_keys[16];
static int text_key_count = 0;

static struct xkb_context *xkb_ctx = NULL;
static struct xkb_keymap *xkb_keymap = NULL;
static struct xkb_state *xkb_state = NULL;
static struct xkb_compose_table *xkb_compose_table = NULL;
static struct xkb_compose_state *xkb_compose_state = NULL;
static xkb_layout_index_t xkb_group = 0;

static void xkb_cleanup(void) {
    if (xkb_compose_state) {
        xkb_compose_state_unref(xkb_compose_state);
        xkb_compose_state = NULL;
    }
    if (xkb_compose_table) {
        xkb_compose_table_unref(xkb_compose_table);
        xkb_compose_table = NULL;
    }
    if (xkb_state) {
        xkb_state_unref(xkb_state);
        xkb_state = NULL;
    }
    if (xkb_keymap) {
        xkb_keymap_unref(xkb_keymap);
        xkb_keymap = NULL;
    }
    if (xkb_ctx) {
        xkb_context_unref(xkb_ctx);
        xkb_ctx = NULL;
    }
}

static uint32_t xkb_mods_to_android(uint32_t depressed, uint32_t locked) {
    uint32_t meta = 0;
    if (depressed & (1u << 0)) meta |= 0x1; // Shift -> META_SHIFT_ON
    if (locked & (1u << 1)) meta |= 0x100000; // CapsLock -> META_CAPS_LOCK_ON
    if (depressed & (1u << 2)) meta |= 0x1000; // Control -> META_CTRL_ON
    if (depressed & (1u << 3)) meta |= 0x2; // Mod1/Alt -> META_ALT_ON
    if (locked & (1u << 4)) meta |= 0x200000; // Mod2/NumLock -> META_NUM_LOCK_ON
    // Do not forward Mod4/Super so Hyprland owns compositor shortcuts.
    return meta;
}

static void text_key_add(uint32_t raw) {
    for (int i = 0; i < text_key_count; i++)
        if (text_keys[i] == raw) return;
    if (text_key_count < 16) text_keys[text_key_count++] = raw;
}

static int text_key_take(uint32_t raw) {
    for (int i = 0; i < text_key_count; i++) {
        if (text_keys[i] == raw) {
            for (int j = i + 1; j < text_key_count; j++) text_keys[j - 1] = text_keys[j];
            text_key_count--;
            return 1;
        }
    }
    return 0;
}

static void send_key_msg(uint32_t evdev_code, int pressed) {
    uint8_t buf[12];
    put_u32(buf, evdev_code);
    put_u32(buf + 4, (uint32_t)(pressed != 0));
    put_u32(buf + 8, keyboard_meta);
    bridge_send_msg(MSG_KEY, buf, sizeof(buf));
    if (pressed && evdev_code == 158) bridge_send_msg(MSG_NAV_BACK, NULL, 0);
}

static void keyboard_send(uint32_t raw_key, uint32_t mapped_code, int pressed) {
    if (pressed) {
        int found = 0;
        for (int i = 0; i < held_key_count; i++) {
            if (held_keys[i].raw == raw_key) {
                held_keys[i].sent = mapped_code;
                found = 1;
                break;
            }
        }
        if (!found && held_key_count < 16) {
            held_keys[held_key_count].raw = raw_key;
            held_keys[held_key_count].sent = mapped_code;
            held_key_count++;
        }
    } else {
        for (int i = 0; i < held_key_count; i++) {
            if (held_keys[i].raw == raw_key) {
                mapped_code = held_keys[i].sent;
                for (int j = i + 1; j < held_key_count; j++) held_keys[j - 1] = held_keys[j];
                held_key_count--;
                break;
            }
        }
    }
    send_key_msg(mapped_code, pressed);
}

static uint32_t keysym_to_evdev(xkb_keysym_t sym) {
    if (sym >= XKB_KEY_A && sym <= XKB_KEY_Z) sym = sym - XKB_KEY_A + XKB_KEY_a;
    switch (sym) {
    case XKB_KEY_a: return 30u;
    case XKB_KEY_b: return 48u;
    case XKB_KEY_c: return 46u;
    case XKB_KEY_d: return 32u;
    case XKB_KEY_e: return 18u;
    case XKB_KEY_f: return 33u;
    case XKB_KEY_g: return 34u;
    case XKB_KEY_h: return 35u;
    case XKB_KEY_i: return 23u;
    case XKB_KEY_j: return 36u;
    case XKB_KEY_k: return 37u;
    case XKB_KEY_l: return 38u;
    case XKB_KEY_m: return 50u;
    case XKB_KEY_n: return 49u;
    case XKB_KEY_o: return 24u;
    case XKB_KEY_p: return 25u;
    case XKB_KEY_q: return 16u;
    case XKB_KEY_r: return 19u;
    case XKB_KEY_s: return 31u;
    case XKB_KEY_t: return 20u;
    case XKB_KEY_u: return 22u;
    case XKB_KEY_v: return 47u;
    case XKB_KEY_w: return 17u;
    case XKB_KEY_x: return 45u;
    case XKB_KEY_y: return 21u;
    case XKB_KEY_z: return 44u;
    case XKB_KEY_1: return 2u;
    case XKB_KEY_2: return 3u;
    case XKB_KEY_3: return 4u;
    case XKB_KEY_4: return 5u;
    case XKB_KEY_5: return 6u;
    case XKB_KEY_6: return 7u;
    case XKB_KEY_7: return 8u;
    case XKB_KEY_8: return 9u;
    case XKB_KEY_9: return 10u;
    case XKB_KEY_0: return 11u;
    default: return 0u;
    }
}

static int is_special_keysym(xkb_keysym_t sym) {
    if (sym == XKB_KEY_NoSymbol) return 1;
    if (sym >= 0x10080000u && sym <= 0x1008ffffu) return 1; // XF86*
    if (sym >= XKB_KEY_F1 && sym <= XKB_KEY_F20) return 1;
    if (sym >= XKB_KEY_KP_Space && sym <= XKB_KEY_KP_9) return 1;
    switch (sym) {
    case XKB_KEY_Shift_L:
    case XKB_KEY_Shift_R:
    case XKB_KEY_Control_L:
    case XKB_KEY_Control_R:
    case XKB_KEY_Alt_L:
    case XKB_KEY_Alt_R:
    case XKB_KEY_Meta_L:
    case XKB_KEY_Meta_R:
    case XKB_KEY_Super_L:
    case XKB_KEY_Super_R:
    case XKB_KEY_Hyper_L:
    case XKB_KEY_Hyper_R:
    case XKB_KEY_Caps_Lock:
    case XKB_KEY_Num_Lock:
    case XKB_KEY_Scroll_Lock:
    case XKB_KEY_ISO_Level3_Shift:
    case XKB_KEY_ISO_Level5_Shift:
    case XKB_KEY_Return:
    case XKB_KEY_KP_Enter:
    case XKB_KEY_BackSpace:
    case XKB_KEY_Tab:
    case XKB_KEY_ISO_Left_Tab:
    case XKB_KEY_Escape:
    case XKB_KEY_Delete:
    case XKB_KEY_Insert:
    case XKB_KEY_Home:
    case XKB_KEY_End:
    case XKB_KEY_Page_Up:
    case XKB_KEY_Page_Down:
    case XKB_KEY_Left:
    case XKB_KEY_Right:
    case XKB_KEY_Up:
    case XKB_KEY_Down:
    case XKB_KEY_Pause:
    case XKB_KEY_Break:
        return 1;
    default:
        return 0;
    }
}

static void keyboard_handle_keymap(void *data, struct wl_keyboard *keyboard, uint32_t format,
                                   int32_t fd, uint32_t size) {
    (void)data;
    (void)keyboard;
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1 || size == 0) {
        close(fd);
        return;
    }
    char *map = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (map == MAP_FAILED) return;

    xkb_cleanup();
    xkb_ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    if (xkb_ctx) {
        size_t len = (size > 0 && map[size - 1] == '\0') ? (size_t)size - 1 : (size_t)size;
        xkb_keymap = xkb_keymap_new_from_buffer(xkb_ctx, map, len, XKB_KEYMAP_FORMAT_TEXT_V1,
                                                XKB_KEYMAP_COMPILE_NO_FLAGS);
        if (xkb_keymap) {
            xkb_state = xkb_state_new(xkb_keymap);
            const char *locale = getenv("LC_ALL");
            if (!locale || !*locale) locale = getenv("LC_CTYPE");
            if (!locale || !*locale) locale = getenv("LANG");
            if (!locale || !*locale) locale = "C";
            xkb_compose_table =
                xkb_compose_table_new_from_locale(xkb_ctx, locale, XKB_COMPOSE_COMPILE_NO_FLAGS);
            if (!xkb_compose_table && strcmp(locale, "C") != 0) {
                xkb_compose_table =
                    xkb_compose_table_new_from_locale(xkb_ctx, "C", XKB_COMPOSE_COMPILE_NO_FLAGS);
            }
            if (xkb_compose_table) {
                xkb_compose_state =
                    xkb_compose_state_new(xkb_compose_table, XKB_COMPOSE_STATE_NO_FLAGS);
            }
        }
    }
    munmap(map, size);
}
static void send_focus_msg(int focused) {
    uint8_t buf[4];
    put_u32(buf, focused ? 1u : 0u);
    bridge_send_msg(MSG_FOCUS, buf, sizeof(buf));
}
static void keyboard_handle_enter(void *data, struct wl_keyboard *keyboard, uint32_t serial,
                                  struct wl_surface *s, struct wl_array *keys) {
    (void)data;
    (void)keyboard;
    (void)serial;
    (void)s;
    (void)keys;
    send_focus_msg(1);
}
static void keyboard_handle_leave(void *data, struct wl_keyboard *keyboard, uint32_t serial,
                                  struct wl_surface *s) {
    (void)data;
    (void)keyboard;
    (void)serial;
    (void)s;
    // Flush held keys so a Hyprland shortcut stealing focus doesn't leave
    // keys stuck inside Android, then reset compose & modifiers.
    while (held_key_count > 0) {
        uint32_t code = held_keys[--held_key_count].sent;
        send_key_msg(code, 0);
    }
    text_key_count = 0;
    if (xkb_compose_state) xkb_compose_state_reset(xkb_compose_state);
    keyboard_meta = 0;
    send_focus_msg(0);
}
static void keyboard_handle_key(void *data, struct wl_keyboard *keyboard, uint32_t serial,
                                uint32_t time, uint32_t key, uint32_t state) {
    (void)data;
    (void)keyboard;
    (void)serial;
    (void)time;
    // Leave Super/Meta exclusively to Hyprland.
    if (key == 125u || key == 126u) return;
    int pressed = (state == WL_KEYBOARD_KEY_STATE_PRESSED);
    int has_shortcut_mod = (keyboard_meta & (0x1000u | 0x2u)) != 0; // Ctrl or Alt

    if (!pressed && text_key_take(key)) return;

    if (xkb_state && !has_shortcut_mod) {
        xkb_keysym_t sym = xkb_state_key_get_one_sym(xkb_state, key + 8u);
        if (!is_special_keysym(sym)) {
            if (pressed) {
                char utf8[64];
                int len = 0;
                if (xkb_compose_state &&
                    xkb_compose_state_feed(xkb_compose_state, sym) == XKB_COMPOSE_FEED_ACCEPTED) {
                    enum xkb_compose_status cs = xkb_compose_state_get_status(xkb_compose_state);
                    if (cs == XKB_COMPOSE_COMPOSING || cs == XKB_COMPOSE_CANCELLED) {
                        text_key_add(key);
                        return;
                    }
                    if (cs == XKB_COMPOSE_COMPOSED) {
                        len = xkb_compose_state_get_utf8(xkb_compose_state, utf8, sizeof(utf8));
                        xkb_compose_state_reset(xkb_compose_state);
                    }
                } else if (sym >= 0xfe50u && sym <= 0xfe6fu) {
                    text_key_add(key);
                    return;
                }
                if (len <= 0) {
                    len = xkb_state_key_get_utf8(xkb_state, key + 8u, utf8, sizeof(utf8));
                }
                if (len > 0 && (unsigned char)utf8[0] >= 0x20u && (unsigned char)utf8[0] != 0x7fu) {
                    bridge_send_msg(MSG_TEXT, utf8, (uint32_t)len);
                    text_key_add(key);
                    return;
                }
            }
        }
    }

    uint32_t mapped = key;
    if (pressed && xkb_keymap && has_shortcut_mod) {
        const xkb_keysym_t *syms = NULL;
        int nsyms = xkb_keymap_key_get_syms_by_level(xkb_keymap, key + 8u, xkb_group, 0, &syms);
        if (nsyms > 0) {
            uint32_t ev = keysym_to_evdev(syms[0]);
            if (ev != 0u) mapped = ev;
        }
    }
    keyboard_send(key, mapped, pressed);
}
static void keyboard_handle_modifiers(void *data, struct wl_keyboard *keyboard, uint32_t serial,
                                      uint32_t depressed, uint32_t latched, uint32_t locked,
                                      uint32_t group) {
    (void)data;
    (void)keyboard;
    (void)serial;
    xkb_group = group;
    if (xkb_state) {
        xkb_state_update_mask(xkb_state, depressed, latched, locked, 0, 0, group);
    }
    keyboard_meta = xkb_mods_to_android(depressed, locked);
}
static void keyboard_handle_repeat_info(void *data, struct wl_keyboard *keyboard, int32_t rate,
                                        int32_t delay) {
    (void)data;
    (void)keyboard;
    (void)rate;
    (void)delay;
}

static const struct wl_keyboard_listener keyboard_listener = {
    .keymap = keyboard_handle_keymap,
    .enter = keyboard_handle_enter,
    .leave = keyboard_handle_leave,
    .key = keyboard_handle_key,
    .modifiers = keyboard_handle_modifiers,
    .repeat_info = keyboard_handle_repeat_info,
};

// ---- Touch ----

struct touch_point {
    uint32_t wl_id;
    int active;
    float x, y;
};
static struct touch_point touch_points[10];

static struct touch_point *touch_by_wl(uint32_t wl_id) {
    for (int i = 0; i < 10; i++)
        if (touch_points[i].active && touch_points[i].wl_id == wl_id) return &touch_points[i];
    return NULL;
}
static struct touch_point *touch_alloc(uint32_t wl_id) {
    for (int i = 0; i < 10; i++)
        if (!touch_points[i].active) {
            touch_points[i].active = 1;
            touch_points[i].wl_id = wl_id;
            return &touch_points[i];
        }
    return NULL;
}

static void touch_send(uint32_t action, int32_t android_id, float x, float y) {
    float ax, ay;
    surface_to_android(x, y, &ax, &ay);
    uint8_t buf[16];
    put_u32(buf, action);
    put_i32(buf + 4, android_id);
    put_f32(buf + 8, ax);
    put_f32(buf + 12, ay);
    bridge_send_msg(MSG_TOUCH, buf, sizeof(buf));
}

static void touch_handle_down(void *data, struct wl_touch *touch, uint32_t serial, uint32_t time,
                              struct wl_surface *s, int32_t id, wl_fixed_t x_w, wl_fixed_t y_w) {
    (void)data;
    (void)touch;
    (void)serial;
    (void)time;
    (void)s;
    struct touch_point *p = touch_alloc((uint32_t)id);
    if (!p) return;
    p->x = wl_fixed_to_double(x_w);
    p->y = wl_fixed_to_double(y_w);
    // ACTION_DOWN(0) for the first pointer, ACTION_POINTER_DOWN(5) afterwards.
    int first = 1;
    for (int i = 0; i < 10; i++)
        if (touch_points[i].active && &touch_points[i] != p) first = 0;
    touch_send(first ? 0 : 5, id, p->x, p->y);
}
static void touch_handle_up(void *data, struct wl_touch *touch, uint32_t serial, uint32_t time,
                            int32_t id) {
    (void)data;
    (void)touch;
    (void)serial;
    (void)time;
    struct touch_point *p = touch_by_wl((uint32_t)id);
    if (!p) return;
    int remaining = 0;
    for (int i = 0; i < 10; i++)
        if (touch_points[i].active && &touch_points[i] != p) remaining++;
    touch_send(remaining ? 6 : 1, id, p->x, p->y); // POINTER_UP(6) / ACTION_UP(1)
    p->active = 0;
}
static void touch_handle_motion(void *data, struct wl_touch *touch, uint32_t time, int32_t id,
                                wl_fixed_t x_w, wl_fixed_t y_w) {
    (void)data;
    (void)touch;
    (void)time;
    struct touch_point *p = touch_by_wl((uint32_t)id);
    if (!p) return;
    p->x = wl_fixed_to_double(x_w);
    p->y = wl_fixed_to_double(y_w);
    touch_send(2, id, p->x, p->y); // ACTION_MOVE
}
static void touch_handle_frame(void *data, struct wl_touch *touch) {
    (void)data;
    (void)touch;
}
static void touch_handle_cancel(void *data, struct wl_touch *touch) {
    (void)data;
    (void)touch;
    for (int i = 0; i < 10; i++)
        if (touch_points[i].active) {
            touch_send(3, (int32_t)touch_points[i].wl_id, touch_points[i].x, touch_points[i].y);
            touch_points[i].active = 0;
        }
}
static void touch_handle_shape(void *data, struct wl_touch *touch, int32_t id, wl_fixed_t major,
                               wl_fixed_t minor) {
    (void)data;
    (void)touch;
    (void)id;
    (void)major;
    (void)minor;
}
static void touch_handle_orientation(void *data, struct wl_touch *touch, int32_t id,
                                     wl_fixed_t orientation) {
    (void)data;
    (void)touch;
    (void)id;
    (void)orientation;
}

static const struct wl_touch_listener touch_listener = {
    .down = touch_handle_down,
    .up = touch_handle_up,
    .motion = touch_handle_motion,
    .frame = touch_handle_frame,
    .cancel = touch_handle_cancel,
    .shape = touch_handle_shape,
    .orientation = touch_handle_orientation,
};

// ---- Seat / registry / shell ----

static void seat_handle_capabilities(void *data, struct wl_seat *s, uint32_t capabilities) {
    (void)data;
    if (capabilities & WL_SEAT_CAPABILITY_POINTER) {
        if (!wl_pointer_obj) {
            wl_pointer_obj = wl_seat_get_pointer(s);
            wl_pointer_add_listener(wl_pointer_obj, &pointer_listener, NULL);
            maybe_bind_pinch_gesture();
        }
    }
    if (capabilities & WL_SEAT_CAPABILITY_KEYBOARD) {
        struct wl_keyboard *keyboard = wl_seat_get_keyboard(s);
        wl_keyboard_add_listener(keyboard, &keyboard_listener, NULL);
    }
    if (capabilities & WL_SEAT_CAPABILITY_TOUCH) {
        struct wl_touch *touch = wl_seat_get_touch(s);
        wl_touch_add_listener(touch, &touch_listener, NULL);
    }
}
static void seat_handle_name(void *data, struct wl_seat *s, const char *name) {
    (void)data;
    (void)s;
    (void)name;
}

static const struct wl_seat_listener seat_listener = {
    .capabilities = seat_handle_capabilities,
    .name = seat_handle_name,
};

static void buffer_handle_release(void *data, struct wl_buffer *buffer) {
    struct cached_buffer *entry = (struct cached_buffer *)data;
    if (entry && entry->used && entry->wl_buf == buffer) {
        uint64_t seq = entry->in_use_seq;
        entry->in_use_seq = 0;
        entry->busy = 0;
        if (seq) send_frame_release(seq);
        if (entry->retire_on_release || entry->buffer_id == 0) {
            wl_buffer_destroy(buffer);
            memset(entry, 0, sizeof(*entry));
        }
        return;
    }
    wl_buffer_destroy(buffer);
}

static const struct wl_buffer_listener buffer_listener = {
    .release = buffer_handle_release,
};

static void dmabuf_handle_format(void *data, struct zwp_linux_dmabuf_v1 *d, uint32_t format) {
    (void)data;
    (void)d;
    (void)format;
}
static void dmabuf_handle_modifier(void *data, struct zwp_linux_dmabuf_v1 *d, uint32_t format,
                                   uint32_t modifier_hi, uint32_t modifier_lo) {
    (void)data;
    (void)d;
    (void)format;
    (void)modifier_hi;
    (void)modifier_lo;
}

static const struct zwp_linux_dmabuf_v1_listener dmabuf_listener = {
    .format = dmabuf_handle_format,
    .modifier = dmabuf_handle_modifier,
};

static void fractional_scale_handle_preferred_scale(void *data,
                                                    struct wp_fractional_scale_v1 *fs,
                                                    uint32_t scale) {
    (void)data;
    (void)fs;
    if (scale > 0 && scale != scale120) {
        scale120 = scale;
        schedule_resize_if_needed();
    }
}

static const struct wp_fractional_scale_v1_listener fractional_scale_listener = {
    .preferred_scale = fractional_scale_handle_preferred_scale,
};

static void toplevel_handle_configure(void *data, struct xdg_toplevel *toplevel, int32_t width,
                                      int32_t height, struct wl_array *states) {
    (void)data;
    (void)toplevel;
    (void)states;
    pending_w = width;
    pending_h = height;
}
static void toplevel_handle_close(void *data, struct xdg_toplevel *toplevel) {
    (void)data;
    (void)toplevel;
    // Dropping the socket makes the host close the Android session.
    if (bridge_fd >= 0) {
        close(bridge_fd);
        bridge_fd = -1;
    }
}
static void toplevel_handle_configure_bounds(void *data, struct xdg_toplevel *toplevel,
                                             int32_t width, int32_t height) {
    (void)data;
    (void)toplevel;
    (void)width;
    (void)height;
}
static void toplevel_handle_wm_capabilities(void *data, struct xdg_toplevel *toplevel,
                                            struct wl_array *capabilities) {
    (void)data;
    (void)toplevel;
    (void)capabilities;
}

static const struct xdg_toplevel_listener toplevel_listener = {
    .configure = toplevel_handle_configure,
    .close = toplevel_handle_close,
    .configure_bounds = toplevel_handle_configure_bounds,
    .wm_capabilities = toplevel_handle_wm_capabilities,
};

static void decoration_handle_configure(void *data, struct zxdg_toplevel_decoration_v1 *decoration,
                                        uint32_t mode) {
    (void)data;
    (void)decoration;
    (void)mode;
    decoration_configured = 1;
}

static const struct zxdg_toplevel_decoration_v1_listener decoration_listener = {
    .configure = decoration_handle_configure,
};

static void xdg_surface_handle_configure(void *data, struct xdg_surface *xdg, uint32_t serial) {
    (void)data;
    xdg_surface_ack_configure(xdg, serial);
    configured = 1;
    if (pending_w > 0 && pending_h > 0) {
        if (logical_w != pending_w || logical_h != pending_h) geometry_dirty = 1;
        logical_w = pending_w;
        logical_h = pending_h;
        have_configure_size = 1;
    }
    if (has_buffer && geometry_dirty) {
        apply_surface_geometry();
        wl_surface_commit(surface);
    }
    schedule_resize_if_needed();
}

static const struct xdg_surface_listener xdg_surface_listener = {
    .configure = xdg_surface_handle_configure,
};

static void registry_handle_global(void *data, struct wl_registry *r, uint32_t name,
                                   const char *interface, uint32_t version) {
    (void)data;
    if (strcmp(interface, wl_compositor_interface.name) == 0) {
        compositor =
            wl_registry_bind(r, name, &wl_compositor_interface, version < 5u ? version : 5u);
    } else if (strcmp(interface, xdg_wm_base_interface.name) == 0) {
        wm_base = wl_registry_bind(r, name, &xdg_wm_base_interface, version < 2u ? version : 2u);
    } else if (strcmp(interface, zxdg_decoration_manager_v1_interface.name) == 0) {
        decoration_manager =
            wl_registry_bind(r, name, &zxdg_decoration_manager_v1_interface, 1u);
    } else if (strcmp(interface, wl_seat_interface.name) == 0) {
        seat = wl_registry_bind(r, name, &wl_seat_interface, version < 5u ? version : 5u);
        wl_seat_add_listener(seat, &seat_listener, NULL);
    } else if (strcmp(interface, zwp_linux_dmabuf_v1_interface.name) == 0) {
        // create_immed needs v2; cap at 3 for stable behaviour.
        uint32_t v = version < 3u ? version : 3u;
        if (v < 2) return;
        dmabuf = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, v);
        zwp_linux_dmabuf_v1_add_listener(dmabuf, &dmabuf_listener, NULL);
    } else if (strcmp(interface, wl_shm_interface.name) == 0) {
        shm = wl_registry_bind(r, name, &wl_shm_interface, 1u);
    } else if (strcmp(interface, wp_viewporter_interface.name) == 0) {
        viewporter = wl_registry_bind(r, name, &wp_viewporter_interface, 1u);
    } else if (strcmp(interface, wp_fractional_scale_manager_v1_interface.name) == 0) {
        fractional_scale_manager =
            wl_registry_bind(r, name, &wp_fractional_scale_manager_v1_interface, 1u);
    } else if (strcmp(interface, zwp_pointer_gestures_v1_interface.name) == 0) {
        uint32_t v = version < 3u ? version : 3u;
        pointer_gestures = wl_registry_bind(r, name, &zwp_pointer_gestures_v1_interface, v);
        maybe_bind_pinch_gesture();
    }
}
static void registry_handle_global_remove(void *data, struct wl_registry *r, uint32_t name) {
    (void)data;
    (void)r;
    (void)name;
}

static const struct wl_registry_listener registry_listener = {
    .global = registry_handle_global,
    .global_remove = registry_handle_global_remove,
};

static void wm_base_handle_ping(void *data, struct xdg_wm_base *wm, uint32_t serial) {
    (void)data;
    xdg_wm_base_pong(wm, serial);
}

static const struct xdg_wm_base_listener wm_base_listener = {
    .ping = wm_base_handle_ping,
};

static struct cached_buffer *alloc_cache_slot(void) {
    for (int i = 0; i < BUFFER_CACHE_MAX; i++) {
        if (!buffer_cache[i].used) return &buffer_cache[i];
    }
    int best = -1;
    for (int i = 0; i < BUFFER_CACHE_MAX; i++) {
        if (buffer_cache[i].busy) continue;
        if (has_pending_frame && pending_entry == &buffer_cache[i]) continue;
        if (best < 0 || buffer_cache[i].last_used_seq < buffer_cache[best].last_used_seq) {
            best = i;
        }
    }
    if (best < 0) return NULL;
    if (buffer_cache[best].wl_buf) wl_buffer_destroy(buffer_cache[best].wl_buf);
    memset(&buffer_cache[best], 0, sizeof(buffer_cache[best]));
    return &buffer_cache[best];
}

// Queues a frame (importing a new dma-buf fd only when FRAME_FLAG_HAS_FD is
// set) in the single-slot mailbox; commits happen on wl_surface.frame ticks.
// Takes ownership of dma_fd when >= 0 (always closes it).
static int present_frame(const uint8_t *payload, int dma_fd) {
    uint32_t width = get_u32(payload, 0);
    uint32_t height = get_u32(payload, 4);
    uint32_t stride = get_u32(payload, 8);
    uint32_t format = get_u32(payload, 12);
    uint64_t modifier = get_u64(payload, 16);
    uint64_t seq = get_u64(payload, 24);
    uint64_t buffer_id = get_u64(payload, 32);
    uint32_t flags = get_u32(payload, 40);

    struct cached_buffer *entry = NULL;
    if (flags & FRAME_FLAG_HAS_FD) {
        if (dma_fd < 0) {
            send_frame_release(seq);
            return -1;
        }
        if (buffer_id != 0) {
            for (int i = 0; i < BUFFER_CACHE_MAX; i++) {
                if (buffer_cache[i].used && !buffer_cache[i].retire_on_release &&
                    buffer_cache[i].buffer_id == buffer_id) {
                    if (!buffer_cache[i].busy &&
                        !(has_pending_frame && pending_entry == &buffer_cache[i])) {
                        wl_buffer_destroy(buffer_cache[i].wl_buf);
                        memset(&buffer_cache[i], 0, sizeof(buffer_cache[i]));
                        entry = &buffer_cache[i];
                    } else {
                        buffer_cache[i].retire_on_release = 1;
                    }
                    break;
                }
            }
        }
        if (!entry) entry = alloc_cache_slot();
        if (!entry) {
            close(dma_fd);
            send_frame_release(seq);
            return -1;
        }
        struct wl_buffer *buffer = NULL;
        if ((flags & FRAME_FLAG_SHM) || !dmabuf) {
            if (!shm || height == 0 || stride == 0 || (size_t)stride > SIZE_MAX / (size_t)height) {
                close(dma_fd);
                send_frame_release(seq);
                return -1;
            }
            size_t pool_size = (size_t)stride * (size_t)height;
            if (pool_size > (size_t)INT32_MAX) {
                close(dma_fd);
                send_frame_release(seq);
                return -1;
            }
            uint32_t shm_fmt =
                (format == DRM_FORMAT_XRGB8888) ? WL_SHM_FORMAT_XRGB8888 : WL_SHM_FORMAT_XBGR8888;
            struct wl_shm_pool *pool = wl_shm_create_pool(shm, dma_fd, (int32_t)pool_size);
            if (pool) {
                buffer = wl_shm_pool_create_buffer(pool, 0, (int32_t)width, (int32_t)height,
                                                   (int32_t)stride, shm_fmt);
                wl_shm_pool_destroy(pool);
            }
            close(dma_fd);
        } else {
            struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(dmabuf);
            zwp_linux_buffer_params_v1_add(params, dma_fd, 0, 0, stride, (uint32_t)(modifier >> 32),
                                           (uint32_t)(modifier & 0xffffffffu));
            buffer = zwp_linux_buffer_params_v1_create_immed(params, (int32_t)width,
                                                             (int32_t)height, format, 0);
            zwp_linux_buffer_params_v1_destroy(params);
            close(dma_fd);
        }
        if (!buffer) {
            send_frame_release(seq);
            return -1;
        }
        entry->buffer_id = buffer_id;
        entry->width = width;
        entry->height = height;
        entry->stride = stride;
        entry->format = format;
        entry->modifier = modifier;
        entry->wl_buf = buffer;
        entry->in_use_seq = 0;
        entry->busy = 0;
        entry->retire_on_release = 0;
        entry->used = 1;
        wl_buffer_add_listener(buffer, &buffer_listener, entry);
    } else {
        if (dma_fd >= 0) close(dma_fd);
        for (int i = 0; i < BUFFER_CACHE_MAX; i++) {
            if (buffer_cache[i].used && !buffer_cache[i].retire_on_release &&
                buffer_cache[i].buffer_id == buffer_id) {
                entry = &buffer_cache[i];
                break;
            }
        }
        if (!entry) {
            send_frame_release(seq);
            return 0;
        }
    }
    entry->last_used_seq = seq;

    static int logged_first_frame = 0;
    if (!logged_first_frame) {
        logged_first_frame = 1;
        fprintf(stderr,
                "portal-android-app: first frame %ux%u stride=%u format=0x%08x modifier=0x%016llx buf_id=0x%016llx\n",
                width, height, stride, format, (unsigned long long)modifier,
                (unsigned long long)buffer_id);
    }

    if (has_pending_frame) {
        send_frame_release(pending_seq);
    }
    pending_entry = entry;
    pending_seq = seq;
    pending_frame_w = width;
    pending_frame_h = height;
    has_pending_frame = 1;
    return 0;
}

static int is_safe_pkg(const char *pkg) {
    if (!pkg || !*pkg) return 0;
    if (strstr(pkg, "..") != NULL) return 0;
    for (const char *p = pkg; *p; p++) {
        unsigned char c = (unsigned char)*p;
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
              c == '.' || c == '_' || c == '-'))
            return 0;
    }
    return 1;
}

static int open_window(const char *pkg, int fallback_w, int fallback_h, int explicit_dpi) {
    cli_dpi = explicit_dpi;
    surface = wl_compositor_create_surface(compositor);
    if (viewporter) viewport = wp_viewporter_get_viewport(viewporter, surface);
    if (fractional_scale_manager) {
        fractional_scale =
            wp_fractional_scale_manager_v1_get_fractional_scale(fractional_scale_manager, surface);
        wp_fractional_scale_v1_add_listener(fractional_scale, &fractional_scale_listener, NULL);
    }
    xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &xdg_surface_listener, NULL);
    xdg_toplevel = xdg_surface_get_toplevel(xdg_surface);
    xdg_toplevel_add_listener(xdg_toplevel, &toplevel_listener, NULL);
    const char *slash = strrchr(pkg, '.');
    char title[160];
    snprintf(title, sizeof(title), "%s", slash ? slash + 1 : pkg);
    xdg_toplevel_set_title(xdg_toplevel, title);
    char app_id[256];
    if (is_safe_pkg(pkg))
        snprintf(app_id, sizeof(app_id), "portal-android-%s", pkg);
    else
        snprintf(app_id, sizeof(app_id), "portal-android-app");
    xdg_toplevel_set_app_id(xdg_toplevel, app_id);
    // KWin draws no titlebar unless the client asks for server-side decorations
    // before the first commit. Hyprland already decorated these windows without
    // that request, so the missing protocol only showed up on Plasma.
    if (decoration_manager) {
        toplevel_decoration =
            zxdg_decoration_manager_v1_get_toplevel_decoration(decoration_manager, xdg_toplevel);
        zxdg_toplevel_decoration_v1_add_listener(toplevel_decoration, &decoration_listener, NULL);
        zxdg_toplevel_decoration_v1_set_mode(toplevel_decoration,
                                             ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    }
    wl_surface_commit(surface);

    // Wait for initial configure and any preferred_scale sent alongside it.
    while (!configured)
        if (wl_display_dispatch(display) < 0) return -1;
    if (toplevel_decoration) {
        while (!decoration_configured)
            if (wl_display_dispatch(display) < 0) return -1;
    }
    if (wl_display_roundtrip(display) < 0) return -1;
    if (!have_configure_size || logical_w <= 0 || logical_h <= 0) {
        logical_w = fallback_w > 0 ? fallback_w : 1280;
        logical_h = fallback_h > 0 ? fallback_h : 800;
    }

    uint32_t init_w = scale_dim(logical_w, scale120);
    uint32_t init_h = scale_dim(logical_h, scale120);
    uint32_t init_dpi = scale_dpi(cli_dpi, scale120);
    fprintf(stderr, "portal-android-app: opening %s logical=%dx%d scale120=%u phys=%ux%u dpi=%u\n",
            pkg, logical_w, logical_h, scale120, init_w, init_h, init_dpi);

    // OPEN: OpenMsg (16 bytes) + package name.
    size_t pkg_len = strlen(pkg);
    if (pkg_len > MAX_APP_NAME) pkg_len = MAX_APP_NAME;
    uint8_t payload[16 + MAX_APP_NAME];
    put_u32(payload, init_w);
    put_u32(payload + 4, init_h);
    put_u32(payload + 8, init_dpi);
    put_u32(payload + 12, (uint32_t)pkg_len);
    memcpy(payload + 16, pkg, pkg_len);
    if (bridge_send_msg(MSG_OPEN, payload, (uint32_t)(16 + pkg_len)) < 0) {
        fprintf(stderr, "portal-android-app: failed to send OPEN\n");
        return -1;
    }

    // Wait for OPENED (blocking; Wayland events queue in the socket meanwhile).
    for (;;) {
        uint32_t kind;
        uint8_t *body;
        uint32_t body_len;
        int fds[2], fd_count;
        if (bridge_recv(&kind, &body, &body_len, fds, &fd_count) < 0) {
            fprintf(stderr, "portal-android-app: bridge closed while opening\n");
            return -1;
        }
        for (int i = 0; i < fd_count; i++) close(fds[i]);
        if (kind == MSG_OPENED && body_len >= 8) {
            int status = get_i32(body, 0);
            int display_id = get_i32(body, 4);
            free(body);
            if (status != 0) {
                fprintf(stderr, "portal-android-app: open failed (status %d)\n", status);
                return -1;
            }
            fprintf(stderr, "portal-android-app: session on Android display %d\n", display_id);
            break;
        }
        if (kind == MSG_TITLE && xdg_toplevel && body_len > 0) {
            char title[256];
            size_t n = body_len < sizeof(title) - 1 ? body_len : sizeof(title) - 1;
            memcpy(title, body, n);
            title[n] = '\0';
            xdg_toplevel_set_title(xdg_toplevel, title);
        }
        if (kind == MSG_ERROR) {
            fprintf(stderr, "portal-android-app: host error: %.*s\n", (int)body_len,
                    (const char *)body);
            free(body);
            return -1;
        }
        free(body);
    }

    sent_w = init_w;
    sent_h = init_h;
    sent_dpi = init_dpi;
    session_opened = 1;
    resize_timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    schedule_resize_if_needed();
    return 0;
}

static int bridge_connect(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static int run_list(void) {
    if (bridge_send_msg(MSG_LIST_APPS, NULL, 0) < 0) {
        fprintf(stderr, "portal-android-app: failed to send LIST_APPS\n");
        return 1;
    }
    for (;;) {
        uint32_t kind;
        uint8_t *body;
        uint32_t body_len;
        int fds[2], fd_count;
        if (bridge_recv(&kind, &body, &body_len, fds, &fd_count) < 0) return 1;
        for (int i = 0; i < fd_count; i++) close(fds[i]);
        if (kind == MSG_APPS_JSON) {
            fwrite(body, 1, body_len, stdout);
            fputc('\n', stdout);
            free(body);
            return 0;
        }
        if (kind == MSG_ERROR) {
            fprintf(stderr, "portal-android-app: %.*s\n", (int)body_len, (const char *)body);
            free(body);
            return 1;
        }
        free(body);
    }
}

static void dispatch_bridge_message(void) {
    uint32_t kind;
    uint8_t *body;
    uint32_t body_len;
    int fds[2], fd_count;
    if (bridge_recv(&kind, &body, &body_len, fds, &fd_count) < 0) {
        // Host went away (Portal closed) — exit and take the window down.
        if (bridge_fd >= 0) close(bridge_fd);
        bridge_fd = -1;
        return;
    }
    switch (kind) {
    case MSG_FRAME:
        if (body_len >= FRAME_MSG_BYTES) {
            int dma_fd = (fd_count >= 1) ? fds[0] : -1;
            present_frame(body, dma_fd);
            for (int i = 1; i < fd_count; i++) close(fds[i]);
        } else {
            for (int i = 0; i < fd_count; i++) close(fds[i]);
        }
        break;
    case MSG_ERROR:
        fprintf(stderr, "portal-android-app: host error: %.*s\n", (int)body_len,
                (const char *)body);
        break;
    case MSG_CLOSED:
        fprintf(stderr, "portal-android-app: Android app exited, closing window\n");
        if (bridge_fd >= 0) {
            close(bridge_fd);
            bridge_fd = -1;
        }
        break;
    case MSG_TITLE:
        if (xdg_toplevel && body_len > 0) {
            char title[256];
            size_t n = body_len < sizeof(title) - 1 ? body_len : sizeof(title) - 1;
            memcpy(title, body, n);
            title[n] = '\0';
            xdg_toplevel_set_title(xdg_toplevel, title);
        }
        break;
    default:
        break;
    }
    free(body);
}

// ---- .desktop entry sync ----

static void json_skip_ws(const char **p) {
    while (**p == ' ' || **p == '\t' || **p == '\r' || **p == '\n') (*p)++;
}

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static void append_utf8(char *out, size_t cap, size_t *pos, uint32_t cp) {
    if (cp < 0x80u) {
        if (*pos + 1 < cap) out[(*pos)++] = (char)cp;
    } else if (cp < 0x800u) {
        if (*pos + 2 < cap) {
            out[(*pos)++] = (char)(0xc0u | (cp >> 6));
            out[(*pos)++] = (char)(0x80u | (cp & 0x3fu));
        }
    } else if (cp < 0x10000u) {
        if (*pos + 3 < cap) {
            out[(*pos)++] = (char)(0xe0u | (cp >> 12));
            out[(*pos)++] = (char)(0x80u | ((cp >> 6) & 0x3fu));
            out[(*pos)++] = (char)(0x80u | (cp & 0x3fu));
        }
    } else if (cp <= 0x10ffffu) {
        if (*pos + 4 < cap) {
            out[(*pos)++] = (char)(0xf0u | (cp >> 18));
            out[(*pos)++] = (char)(0x80u | ((cp >> 12) & 0x3fu));
            out[(*pos)++] = (char)(0x80u | ((cp >> 6) & 0x3fu));
            out[(*pos)++] = (char)(0x80u | (cp & 0x3fu));
        }
    }
}

static int json_parse_hex4(const char **p, uint32_t *out) {
    uint32_t v = 0;
    for (int i = 0; i < 4; i++) {
        int d = hex_val((*p)[i]);
        if (d < 0) return -1;
        v = (v << 4) | (uint32_t)d;
    }
    *p += 4;
    *out = v;
    return 0;
}

static int json_parse_string(const char **p, char *out, size_t cap) {
    json_skip_ws(p);
    if (**p != '"') return -1;
    (*p)++;
    size_t pos = 0;
    while (**p && **p != '"') {
        char c = *(*p)++;
        if (c == '\\') {
            char e = *(*p)++;
            if (!e) return -1;
            switch (e) {
            case '"':
            case '\\':
            case '/':
                if (pos + 1 < cap) out[pos++] = e;
                break;
            case 'b':
                if (pos + 1 < cap) out[pos++] = '\b';
                break;
            case 'f':
                if (pos + 1 < cap) out[pos++] = '\f';
                break;
            case 'n':
                if (pos + 1 < cap) out[pos++] = '\n';
                break;
            case 'r':
                if (pos + 1 < cap) out[pos++] = '\r';
                break;
            case 't':
                if (pos + 1 < cap) out[pos++] = '\t';
                break;
            case 'u': {
                uint32_t cp = 0;
                if (json_parse_hex4(p, &cp) < 0) return -1;
                if (cp >= 0xd800u && cp <= 0xdbffu && (*p)[0] == '\\' && (*p)[1] == 'u') {
                    const char *q = *p + 2;
                    uint32_t low = 0;
                    if (json_parse_hex4(&q, &low) == 0 && low >= 0xdc00u && low <= 0xdfffu) {
                        *p = q;
                        cp = 0x10000u + (((cp - 0xd800u) << 10) | (low - 0xdc00u));
                    }
                }
                append_utf8(out, cap, &pos, cp);
                break;
            }
            default:
                if (pos + 1 < cap) out[pos++] = e;
                break;
            }
        } else if (pos + 1 < cap) {
            out[pos++] = c;
        }
    }
    if (**p != '"') return -1;
    (*p)++;
    out[pos] = '\0';
    return 0;
}

static void mkdir_p(const char *path) {
    char buf[1024];
    snprintf(buf, sizeof(buf), "%s", path);
    for (char *p = buf + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            mkdir(buf, 0755);
            *p = '/';
        }
    }
    mkdir(buf, 0755);
}

static void sanitize_desktop_value(const char *in, char *out, size_t cap) {
    size_t pos = 0;
    for (const char *p = in; *p && pos + 2 < cap; p++) {
        if (*p == '\n' || *p == '\r')
            out[pos++] = ' ';
        else
            out[pos++] = *p;
    }
    out[pos] = '\0';
}

struct pkg_list {
    char **items;
    size_t count;
    size_t cap;
};

static void pkg_list_add(struct pkg_list *list, const char *pkg) {
    if (list->count == list->cap) {
        size_t ncap = list->cap ? list->cap * 2 : 64;
        char **nitems = realloc(list->items, ncap * sizeof(char *));
        if (!nitems) return;
        list->items = nitems;
        list->cap = ncap;
    }
    list->items[list->count++] = strdup(pkg);
}

static int pkg_list_contains(const struct pkg_list *list, const char *pkg) {
    for (size_t i = 0; i < list->count; i++)
        if (list->items[i] && strcmp(list->items[i], pkg) == 0) return 1;
    return 0;
}

static void pkg_list_free(struct pkg_list *list) {
    for (size_t i = 0; i < list->count; i++) free(list->items[i]);
    free(list->items);
}

static int run_sync_desktop(void) {
    const char *home = getenv("HOME");
    if (!home || !*home) {
        fprintf(stderr, "portal-android-app: HOME is not set\n");
        return 1;
    }
    if (bridge_send_msg(MSG_SYNC_ICONS, NULL, 0) < 0) {
        fprintf(stderr, "portal-android-app: failed to send SYNC_ICONS\n");
        return 1;
    }
    uint8_t *json = NULL;
    uint32_t json_len = 0;
    for (;;) {
        uint32_t kind;
        uint8_t *body;
        uint32_t body_len;
        int fds[2], fd_count;
        if (bridge_recv(&kind, &body, &body_len, fds, &fd_count) < 0) return 1;
        for (int i = 0; i < fd_count; i++) close(fds[i]);
        if (kind == MSG_APPS_JSON) {
            json = realloc(body, (size_t)body_len + 1);
            if (!json) {
                free(body);
                return 1;
            }
            json[body_len] = '\0';
            json_len = body_len;
            break;
        }
        if (kind == MSG_ERROR) {
            fprintf(stderr, "portal-android-app: %.*s\n", (int)body_len, (const char *)body);
            free(body);
            return 1;
        }
        free(body);
    }

    char apps_dir[1024];
    snprintf(apps_dir, sizeof(apps_dir), "%s/.local/share/applications", home);
    mkdir_p(apps_dir);

    struct pkg_list seen = {0};
    const char *p = (const char *)json;
    json_skip_ws(&p);
    if (*p == '[') {
        p++;
        while (*p) {
            json_skip_ws(&p);
            if (*p == ']') break;
            if (*p == ',') {
                p++;
                continue;
            }
            if (*p != '{') break;
            p++;
            char pkg[256] = {0}, label[256] = {0}, scratch[512];
            while (*p) {
                json_skip_ws(&p);
                if (*p == '}') {
                    p++;
                    break;
                }
                if (*p == ',') {
                    p++;
                    continue;
                }
                char key[64];
                if (json_parse_string(&p, key, sizeof(key)) < 0) break;
                json_skip_ws(&p);
                if (*p == ':') p++;
                if (json_parse_string(&p, scratch, sizeof(scratch)) < 0) break;
                if (strcmp(key, "package") == 0)
                    snprintf(pkg, sizeof(pkg), "%s", scratch);
                else if (strcmp(key, "label") == 0)
                    snprintf(label, sizeof(label), "%s", scratch);
            }
            if (!is_safe_pkg(pkg)) continue;
            if (!label[0]) snprintf(label, sizeof(label), "%s", pkg);
            char clean_label[256];
            sanitize_desktop_value(label, clean_label, sizeof(clean_label));
            pkg_list_add(&seen, pkg);

            char icon_path[512];
            snprintf(icon_path, sizeof(icon_path), "/tmp/portal-android-apps/icons/%s.png", pkg);
            struct stat st;
            int has_icon = (stat(icon_path, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0);

            char dst[1280], tmp[1300];
            snprintf(dst, sizeof(dst), "%s/portal-android-%s.desktop", apps_dir, pkg);
            snprintf(tmp, sizeof(tmp), "%s.tmp", dst);
            FILE *f = fopen(tmp, "w");
            if (!f) continue;
            fprintf(f, "[Desktop Entry]\n");
            fprintf(f, "Type=Application\n");
            fprintf(f, "Name=%s\n", clean_label);
            fprintf(f, "Comment=Android app (%s)\n", pkg);
            fprintf(f, "Exec=/usr/local/bin/portal-android-app open %s\n", pkg);
            if (has_icon) fprintf(f, "Icon=%s\n", icon_path);
            fprintf(f, "StartupWMClass=portal-android-%s\n", pkg);
            fprintf(f, "Terminal=false\n");
            fprintf(f, "Categories=Utility;X-Android;\n");
            if (fclose(f) == 0)
                rename(tmp, dst);
            else
                unlink(tmp);
        }
    }

    int removed = 0;
    if (seen.count > 0) {
        DIR *dir = opendir(apps_dir);
        if (dir) {
            const char *prefix = "portal-android-";
            const char *suffix = ".desktop";
            size_t plen = strlen(prefix), slen = strlen(suffix);
            struct dirent *ent;
            while ((ent = readdir(dir)) != NULL) {
                const char *name = ent->d_name;
                size_t nlen = strlen(name);
                if (nlen <= plen + slen) continue;
                if (strncmp(name, prefix, plen) != 0) continue;
                if (strcmp(name + nlen - slen, suffix) != 0) continue;
                char pkg[256];
                size_t pkglen = nlen - plen - slen;
                if (pkglen >= sizeof(pkg)) continue;
                memcpy(pkg, name + plen, pkglen);
                pkg[pkglen] = '\0';
                if (!pkg_list_contains(&seen, pkg)) {
                    char path[1280];
                    snprintf(path, sizeof(path), "%s/%s", apps_dir, name);
                    if (unlink(path) == 0) removed++;
                }
            }
            closedir(dir);
        }
    }

    fprintf(stderr, "portal-android-app: synced %zu desktop entries (removed %d stale, json=%u bytes)\n",
            seen.count, removed, json_len);
    pkg_list_free(&seen);
    free(json);
    return 0;
}

static void handle_resize_timer(void) {
    uint64_t exp = 0;
    while (read(resize_timer_fd, &exp, sizeof(exp)) > 0) {}
    if (!session_opened || bridge_fd < 0 || logical_w <= 0 || logical_h <= 0) return;
    uint32_t want_w = scale_dim(logical_w, scale120);
    uint32_t want_h = scale_dim(logical_h, scale120);
    uint32_t want_dpi = scale_dpi(cli_dpi, scale120);
    if (want_w == sent_w && want_h == sent_h && want_dpi == sent_dpi) return;
    uint8_t buf[12];
    put_u32(buf, want_w);
    put_u32(buf + 4, want_h);
    put_u32(buf + 8, want_dpi);
    if (bridge_send_msg(MSG_RESIZE, buf, sizeof(buf)) == 0) {
        sent_w = want_w;
        sent_h = want_h;
        sent_dpi = want_dpi;
        fprintf(stderr, "portal-android-app: resize logical=%dx%d scale120=%u phys=%ux%u dpi=%u\n",
                logical_w, logical_h, scale120, want_w, want_h, want_dpi);
    }
}

static int run_open(const char *pkg, int width, int height, int dpi) {
    display = wl_display_connect(NULL);
    if (!display) {
        fprintf(stderr, "portal-android-app: cannot connect to Wayland display\n");
        return 1;
    }
    registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    wl_display_roundtrip(display); // Seat capabilities / dmabuf listener events.
    if (!compositor || !wm_base || (!dmabuf && !shm) || !seat) {
        fprintf(stderr,
                "portal-android-app: missing Wayland globals (compositor=%p wm=%p dmabuf=%p "
                "shm=%p seat=%p)\n",
                (void *)compositor, (void *)wm_base, (void *)dmabuf, (void *)shm, (void *)seat);
        wl_display_disconnect(display);
        return 1;
    }
    if (!dmabuf && shm) {
        fprintf(stderr, "portal-android-app: dmabuf unavailable, using wl_shm fallback\n");
        bridge_send_msg(MSG_PREFER_SHM, NULL, 0);
    }
    xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);

    int ret = 1;
    if (open_window(pkg, width, height, dpi) < 0) goto done;

    ret = 0;
    for (;;) {
        if (bridge_fd < 0) break;
        while (wl_display_prepare_read(display) != 0) {
            if (wl_display_dispatch_pending(display) < 0) goto done;
            if (bridge_fd < 0) goto done;
        }
        int flush_eagain = 0;
        if (wl_display_flush(display) < 0) {
            if (errno == EAGAIN) {
                flush_eagain = 1;
            } else {
                wl_display_cancel_read(display);
                break;
            }
        }
        struct pollfd pfds[3];
        pfds[0].fd = wl_display_get_fd(display);
        pfds[0].events = POLLIN | (flush_eagain ? POLLOUT : 0);
        pfds[1].fd = bridge_fd;
        pfds[1].events = POLLIN;
        nfds_t nfds = 2;
        if (resize_timer_fd >= 0) {
            pfds[2].fd = resize_timer_fd;
            pfds[2].events = POLLIN;
            nfds = 3;
        }
        int r = poll(pfds, nfds, 1000);
        if (r < 0) {
            wl_display_cancel_read(display);
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[0].revents & POLLIN) {
            if (wl_display_read_events(display) < 0) break;
        } else {
            wl_display_cancel_read(display);
        }
        if (wl_display_dispatch_pending(display) < 0) break;
        if (bridge_fd < 0) break;
        if (pfds[0].revents & (POLLHUP | POLLERR)) break;
        if (pfds[1].revents & POLLIN) {
            for (int n = 0; n < 16 && bridge_fd >= 0; n++) {
                dispatch_bridge_message();
                if (bridge_fd < 0) break;
                struct pollfd more = {.fd = bridge_fd, .events = POLLIN};
                if (poll(&more, 1, 0) <= 0 || !(more.revents & POLLIN)) break;
            }
        }
        if (has_pending_frame && !frame_cb && bridge_fd >= 0) {
            commit_pending_frame();
        }
        if (bridge_fd < 0) break;
        if (pfds[1].revents & (POLLHUP | POLLERR)) break;
        if (nfds == 3 && (pfds[2].revents & POLLIN)) handle_resize_timer();
    }

done:
    if (frame_cb) {
        wl_callback_destroy(frame_cb);
        frame_cb = NULL;
    }
    has_pending_frame = 0;
    pending_entry = NULL;
    for (int i = 0; i < BUFFER_CACHE_MAX; i++) {
        if (buffer_cache[i].used && buffer_cache[i].wl_buf) {
            wl_buffer_destroy(buffer_cache[i].wl_buf);
        }
        memset(&buffer_cache[i], 0, sizeof(buffer_cache[i]));
    }
    if (resize_timer_fd >= 0) {
        close(resize_timer_fd);
        resize_timer_fd = -1;
    }
    if (bridge_fd >= 0) {
        close(bridge_fd);
        bridge_fd = -1;
    }
    if (toplevel_decoration) zxdg_toplevel_decoration_v1_destroy(toplevel_decoration);
    if (xdg_toplevel) xdg_toplevel_destroy(xdg_toplevel);
    if (xdg_surface) xdg_surface_destroy(xdg_surface);
    if (pinch_gesture) zwp_pointer_gesture_pinch_v1_destroy(pinch_gesture);
    if (wl_pointer_obj) wl_pointer_destroy(wl_pointer_obj);
    if (fractional_scale) wp_fractional_scale_v1_destroy(fractional_scale);
    if (viewport) wp_viewport_destroy(viewport);
    if (surface) wl_surface_destroy(surface);
    xkb_cleanup();
    wl_display_disconnect(display);
    return ret;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    const char *desktop = getenv("XDG_CURRENT_DESKTOP");
    if (desktop && strstr(desktop, "KDE")) finger_scroll_gain = 10.0f;
    const char *socket_path = DEFAULT_SOCKET;
    int argi = 1;
    if (argi < argc && strcmp(argv[argi], "--socket") == 0 && argi + 1 < argc) {
        socket_path = argv[argi + 1];
        argi += 2;
    }
    if (argi >= argc) {
        fprintf(stderr,
                "usage: portal-android-app [--socket PATH] list\n"
                "       portal-android-app [--socket PATH] sync-desktop\n"
                "       portal-android-app [--socket PATH] open <package> [width height dpi]\n");
        return 2;
    }

    bridge_fd = bridge_connect(socket_path);
    if (bridge_fd < 0) {
        fprintf(stderr, "portal-android-app: cannot connect to %s: %s\n", socket_path,
                strerror(errno));
        return 1;
    }

    int status;
    if (strcmp(argv[argi], "list") == 0) {
        status = run_list();
    } else if (strcmp(argv[argi], "sync-desktop") == 0) {
        status = run_sync_desktop();
    } else if (strcmp(argv[argi], "open") == 0 && argi + 1 < argc) {
        const char *pkg = argv[argi + 1];
        int width = 1280, height = 800, dpi = 0;
        if (argi + 4 < argc) {
            width = atoi(argv[argi + 2]);
            height = atoi(argv[argi + 3]);
            dpi = atoi(argv[argi + 4]);
        }
        status = run_open(pkg, width, height, dpi);
    } else {
        fprintf(stderr,
                "usage: portal-android-app [--socket PATH] list\n"
                "       portal-android-app [--socket PATH] sync-desktop\n"
                "       portal-android-app [--socket PATH] open <package> [width height dpi]\n");
        status = 2;
    }
    if (bridge_fd >= 0) close(bridge_fd);
    return status;
}
