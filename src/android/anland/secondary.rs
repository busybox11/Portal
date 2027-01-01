//! Secondary extended display session (`ANLAND-2`) for dual-monitor Hyprland.
//!
//! Android presents a separate `Presentation` window on the external display
//! while `PortalActivity`'s main `SurfaceView` stays live as `ANLAND-1`.
//! This module wraps that `Surface`'s `ANativeWindow` in a secondary
//! [`AnlandSession`] bound to `<APP_FILES>/anland/display-1.sock`
//! (`/tmp/anland/display-1.sock` inside the guest via the existing bind).

use std::ffi::c_void;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

use jni::objects::{JClass, JObject};
use jni::sys::{jfloat, jint};
use jni::JNIEnv;

use super::anw::{self, AnwApi};
use super::consumer::{AnlandConfig, AnlandSession};

type FromSurfaceFn = unsafe extern "C" fn(*mut jni::sys::JNIEnv, jni::sys::jobject) -> *mut c_void;

static SECONDARY_SESSION: Mutex<Option<AnlandSession>> = Mutex::new(None);
static NEXT_REBIND_GEN: Mutex<u64> = Mutex::new(2);

pub fn host_socket_path() -> PathBuf {
    Path::new(crate::core::config::APP_FILES_ROOT).join("anland/display-1.sock")
}

fn load_from_surface() -> Result<FromSurfaceFn, String> {
    static SYM: OnceLock<Result<usize, String>> = OnceLock::new();
    let ptr = SYM
        .get_or_init(|| unsafe {
            let lib = libloading::Library::new("libandroid.so")
                .map_err(|e| format!("dlopen libandroid.so: {e}"))?;
            let leaked: &'static libloading::Library = Box::leak(Box::new(lib));
            let sym: libloading::Symbol<'static, FromSurfaceFn> = leaked
                .get(b"ANativeWindow_fromSurface")
                .map_err(|e| format!("dlsym ANativeWindow_fromSurface: {e}"))?;
            Ok(*sym as usize)
        })
        .as_ref()
        .map_err(Clone::clone)?;
    // SAFETY: pointer came from dlsym("ANativeWindow_fromSurface") with matching ABI.
    Ok(unsafe { std::mem::transmute::<usize, FromSurfaceFn>(*ptr) })
}

fn refresh_to_mhz(refresh_hz: f32) -> u32 {
    if !refresh_hz.is_finite() || refresh_hz <= 0.0 {
        return 60_000;
    }
    (f64::from(refresh_hz) * 1000.0).round().max(30_000.0) as u32
}

fn start_with_surface(
    env: &mut JNIEnv<'_>,
    surface: &JObject<'_>,
    width_hint: u32,
    height_hint: u32,
    refresh_hz: f32,
) {
    if surface.is_null() {
        log::warn!("anland.secondary received null Surface");
        return;
    }
    let from_surface = match load_from_surface() {
        Ok(f) => f,
        Err(error) => {
            log::error!("anland.secondary cannot resolve ANativeWindow_fromSurface: {error}");
            return;
        }
    };
    let anw = match unsafe { AnwApi::load() } {
        Ok(api) => api,
        Err(error) => {
            log::error!("anland.secondary cannot load libnativewindow.so: {error}");
            return;
        }
    };
    let win = unsafe { from_surface(env.get_raw(), surface.as_raw()) };
    if win.is_null() {
        log::warn!("anland.secondary ANativeWindow_fromSurface returned null");
        return;
    }
    let (nat_w, nat_h) = unsafe { (anw::get_width(win, &anw), anw::get_height(win, &anw)) };
    let w = if nat_w > 0 { nat_w as u32 } else { width_hint };
    let h = if nat_h > 0 { nat_h as u32 } else { height_hint };
    if w == 0 || h == 0 {
        log::info!("anland.secondary surface size is 0x0; waiting for surfaceChanged");
        unsafe { anw::release(win, &anw) };
        return;
    }
    let mut slot = SECONDARY_SESSION
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if let Some(old) = slot.take() {
        old.stop();
    }
    let cfg = AnlandConfig {
        width: w,
        height: h,
        refresh_mhz: refresh_to_mhz(refresh_hz),
        external_display: true,
        is_primary: false,
        socket_path: host_socket_path(),
    };
    let res = unsafe { AnlandSession::start_raw(win, None, &cfg) };
    // `configure_window` acquired its own reference on success; release the
    // temporary ref returned by `ANativeWindow_fromSurface` in either case.
    unsafe { anw::release(win, &anw) };
    match res {
        Ok(session) => {
            log::info!(
                "anland.secondary started {w}x{h} @ {} mHz on {}",
                cfg.refresh_mhz,
                cfg.socket_path.display()
            );
            *NEXT_REBIND_GEN
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner) = 2;
            *slot = Some(session);
        }
        Err(error) => {
            log::error!("anland.secondary start failed: {error}");
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_PortalActivity_nativeSecondarySurfaceCreated(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    surface: JObject<'_>,
    refresh_hz: jfloat,
) {
    start_with_surface(&mut env, &surface, 0, 0, refresh_hz);
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_PortalActivity_nativeSecondarySurfaceChanged(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    surface: JObject<'_>,
    width: jint,
    height: jint,
    refresh_hz: jfloat,
) {
    let w = width.max(0) as u32;
    let h = height.max(0) as u32;
    if w == 0 || h == 0 {
        return;
    }
    let needs_start = {
        let slot = SECONDARY_SESSION
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        match slot.as_ref() {
            Some(session) if session.surface_healthy() => {
                if session.screen_size() != (w, h) {
                    let gen = {
                        let mut next = NEXT_REBIND_GEN
                            .lock()
                            .unwrap_or_else(std::sync::PoisonError::into_inner);
                        let g = *next;
                        *next = next.saturating_add(1);
                        g
                    };
                    if let Err(error) = session.rebind_surface(w, h, gen) {
                        log::warn!("anland.secondary rebind to {w}x{h} failed: {error}");
                    }
                }
                false
            }
            _ => true,
        }
    };
    if needs_start {
        start_with_surface(&mut env, &surface, w, h, refresh_hz);
    }
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_PortalActivity_nativeSecondaryVsync(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    frame_time_ns: jni::sys::jlong,
) {
    let slot = SECONDARY_SESSION
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    if let Some(session) = slot.as_ref() {
        session.note_display_vsync(frame_time_ns.max(0) as u64);
    }
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_PortalActivity_nativeSecondarySurfaceDestroyed(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let session = SECONDARY_SESSION
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .take();
    if let Some(session) = session {
        // Must complete synchronously before Android invalidates the Surface.
        session.stop();
        log::info!("anland.secondary stopped synchronously on surfaceDestroyed");
    }
}
