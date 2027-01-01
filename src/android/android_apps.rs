//! Host-side bridge for zero-copy Shizuku Android app windows inside Linux.
//!
//! `AImageReader` lives natively in Portal (`u:r:untrusted_app_34`) so frame
//! acquisition, dma-buf `sync_file` import/export, buffer-ID caching, and Unix
//! `SCM_RIGHTS` transfer to the guest `portal-android-app` client run with zero
//! per-frame JNI calls and zero CPU fence stalls.

use std::collections::{HashMap, HashSet, VecDeque};
use std::ffi::c_void;
use std::fs;
use std::io;
use std::mem::size_of;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Instant;

use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jint, jobject, JNIEnv as JniEnv};
use jni::JNIEnv;
use winit::platform::android::activity::AndroidApp;

use crate::android::anland::anw::NativeHandle;
use crate::android::anland::protocol::{
    classify_rgba8888_buffer_modifier, DRM_FORMAT_MOD_QCOM_COMPRESSED,
};
use crate::android::anland::sys;
use crate::android::utils::ndk;
use crate::core::android_apps_protocol as proto;
use crate::core::config;

const BRIDGE_CLASS_DOT: &str = "app.polarbear.AndroidAppsBridge";

const AIMAGE_FORMAT_RGBA_8888: i32 = 1;
const MAX_IMAGES: i32 = 6;
/// Keep at least 5 of the 6 slots available so we never evict a buffer Hyprland
/// is still scanning out.
const MAX_IN_FLIGHT_PER_READER: usize = 5;

const USAGE_GPU_BASE: u64 = (1 << 8) | (1 << 9); // GPU_SAMPLED_IMAGE | GPU_COLOR_OUTPUT
const USAGE_GPU_LINEAR: u64 = USAGE_GPU_BASE | (1 << 11); // | COMPOSER_OVERLAY
const USAGE_GPU_UBWC: u64 = USAGE_GPU_LINEAR | (1 << 28); // | GRALLOC_USAGE_PRIVATE_ALLOC_UBWC
const USAGE_CPU_READ_OFTEN: u64 = (1 << 1) | (1 << 0); // CPU_READ_RARELY | CPU_READ_OFTEN
const USAGE_SHM_READER: u64 = USAGE_GPU_BASE | USAGE_CPU_READ_OFTEN;
const SHM_POOL_SLOTS: usize = 3;

const DMA_BUF_SYNC_READ: u32 = 1;
const DMA_BUF_SYNC_WRITE: u32 = 2;
const DMA_BUF_IOCTL_EXPORT_SYNC_FILE: u32 = 0xC008_6202; // _IOWR('b', 2, struct dma_buf_export_sync_file)
const DMA_BUF_IOCTL_IMPORT_SYNC_FILE: u32 = 0x4008_6203; // _IOW('b', 3, struct dma_buf_import_sync_file)

#[repr(C)]
struct DmaBufSyncFile {
    flags: u32,
    fd: i32,
}

const _: [(); 8] = [(); size_of::<DmaBufSyncFile>()];

fn import_sync_file(dma_fd: i32, fence_fd: i32) -> bool {
    if dma_fd < 0 || fence_fd < 0 {
        return false;
    }
    let req = DmaBufSyncFile {
        flags: DMA_BUF_SYNC_WRITE,
        fd: fence_fd,
    };
    // SAFETY: valid dma-buf fd and sync_file fd; kernel reads `DmaBufSyncFile`.
    unsafe { libc::ioctl(dma_fd, DMA_BUF_IOCTL_IMPORT_SYNC_FILE as libc::c_int, &req) == 0 }
}

fn export_sync_file(dma_fd: i32) -> i32 {
    if dma_fd < 0 {
        return -1;
    }
    let mut req = DmaBufSyncFile {
        flags: DMA_BUF_SYNC_READ,
        fd: -1,
    };
    // SAFETY: valid dma-buf fd; kernel fills `req.fd` with a new sync_file fd.
    let rc = unsafe {
        libc::ioctl(
            dma_fd,
            DMA_BUF_IOCTL_EXPORT_SYNC_FILE as libc::c_int,
            &raw mut req,
        )
    };
    if rc == 0 && req.fd >= 0 {
        req.fd
    } else {
        -1
    }
}

/// Cached `app.polarbear.AndroidAppsBridge` class loaded through the app's
/// `PathClassLoader`. `JNIEnv::find_class` from an attached native thread only
/// sees the boot classloader, and caching the `GlobalRef` avoids a `loadClass`
/// lookup and `JString` allocation on every input event.
fn bridge_class<'local>(env: &mut JNIEnv<'local>, app: &AndroidApp) -> Option<JClass<'local>> {
    static BRIDGE_CLASS: OnceLock<Option<jni::objects::GlobalRef>> = OnceLock::new();
    let cls_ref = BRIDGE_CLASS
        .get_or_init(|| {
            // SAFETY: `activity_as_ptr` is a live local ref owned by `app`.
            let activity = unsafe { JObject::from_raw(app.activity_as_ptr().cast()) };
            let class = env.get_object_class(&activity).ok()?;
            let class_loader = env
                .call_method(class, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])
                .ok()
                .and_then(|value| value.l().ok())?;
            let name = env.new_string(BRIDGE_CLASS_DOT).ok()?;
            let loaded = env
                .call_method(
                    class_loader,
                    "loadClass",
                    "(Ljava/lang/String;)Ljava/lang/Class;",
                    &[JValue::Object(&name)],
                )
                .ok()
                .and_then(|value| value.l().ok())?;
            if loaded.is_null() {
                return None;
            }
            env.new_global_ref(loaded).ok()
        })
        .as_ref()?;
    let local = env.new_local_ref(cls_ref.as_obj()).ok()?;
    Some(JClass::from(local))
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct AHardwareBufferDesc {
    width: u32,
    height: u32,
    layers: u32,
    format: u32,
    usage: u64,
    stride: u32,
    rfu0: u32,
    rfu1: u64,
}

const _: [(); 40] = [(); size_of::<AHardwareBufferDesc>()];

type DescribeFn = unsafe extern "C" fn(*const c_void, *mut AHardwareBufferDesc);
type GetNativeHandleFn = unsafe extern "C" fn(*const c_void) -> *const NativeHandle;
type GetIdFn = unsafe extern "C" fn(*const c_void, *mut u64) -> libc::c_int;
type LockFn =
    unsafe extern "C" fn(*mut c_void, u64, i32, *const c_void, *mut *mut c_void) -> libc::c_int;
type UnlockFn = unsafe extern "C" fn(*mut c_void, *mut i32) -> libc::c_int;
type AnativeWindowToSurfaceFn = unsafe extern "C" fn(*mut JniEnv, *mut c_void) -> jobject;

struct AhbApi {
    describe: DescribeFn,
    get_native_handle: GetNativeHandleFn,
    get_id: Option<GetIdFn>,
    lock: Option<LockFn>,
    unlock: Option<UnlockFn>,
    to_surface: AnativeWindowToSurfaceFn,
}

fn load_ahb_api() -> Result<&'static AhbApi, String> {
    static API: OnceLock<Result<AhbApi, String>> = OnceLock::new();
    API.get_or_init(|| unsafe {
        let lib = libloading::Library::new("libandroid.so")
            .map_err(|e| format!("dlopen libandroid.so: {e}"))?;
        let leaked: &'static libloading::Library = Box::leak(Box::new(lib));
        let describe: libloading::Symbol<'static, DescribeFn> = leaked
            .get(b"AHardwareBuffer_describe")
            .map_err(|e| format!("dlsym AHardwareBuffer_describe: {e}"))?;
        let get_native_handle: libloading::Symbol<'static, GetNativeHandleFn> = leaked
            .get(b"AHardwareBuffer_getNativeHandle")
            .map_err(|e| format!("dlsym AHardwareBuffer_getNativeHandle: {e}"))?;
        let get_id = leaked
            .get::<GetIdFn>(b"AHardwareBuffer_getId")
            .ok()
            .map(|sym| *sym);
        let lock = leaked
            .get::<LockFn>(b"AHardwareBuffer_lock")
            .ok()
            .map(|sym| *sym);
        let unlock = leaked
            .get::<UnlockFn>(b"AHardwareBuffer_unlock")
            .ok()
            .map(|sym| *sym);
        let to_surface: libloading::Symbol<'static, AnativeWindowToSurfaceFn> = leaked
            .get(b"ANativeWindow_toSurface")
            .map_err(|e| format!("dlsym ANativeWindow_toSurface: {e}"))?;
        Ok(AhbApi {
            describe: *describe,
            get_native_handle: *get_native_handle,
            get_id,
            lock,
            unlock,
            to_surface: *to_surface,
        })
    })
    .as_ref()
    .map_err(Clone::clone)
}

#[repr(C)]
struct AImageReaderImageListener {
    context: *mut c_void,
    on_image_available: Option<unsafe extern "C" fn(*mut c_void, *mut c_void)>,
}

type ImageReaderNewWithUsageFn =
    unsafe extern "C" fn(i32, i32, i32, u64, i32, *mut *mut c_void) -> i32;
type ImageReaderGetWindowFn = unsafe extern "C" fn(*mut c_void, *mut *mut c_void) -> i32;
type ImageReaderSetImageListenerFn =
    unsafe extern "C" fn(*mut c_void, *mut AImageReaderImageListener) -> i32;
type ImageReaderAcquireLatestAsyncFn =
    unsafe extern "C" fn(*mut c_void, *mut *mut c_void, *mut i32) -> i32;
type ImageReaderDeleteFn = unsafe extern "C" fn(*mut c_void);
type ImageGetHardwareBufferFn = unsafe extern "C" fn(*const c_void, *mut *mut c_void) -> i32;
type ImageDeleteFn = unsafe extern "C" fn(*mut c_void);
type ImageDeleteAsyncFn = unsafe extern "C" fn(*mut c_void, i32);

struct MediaNdkApi {
    new_with_usage: ImageReaderNewWithUsageFn,
    get_window: ImageReaderGetWindowFn,
    set_image_listener: ImageReaderSetImageListenerFn,
    acquire_latest_async: ImageReaderAcquireLatestAsyncFn,
    delete_reader: ImageReaderDeleteFn,
    get_hardware_buffer: ImageGetHardwareBufferFn,
    delete_image: ImageDeleteFn,
    delete_image_async: ImageDeleteAsyncFn,
}

fn load_mediandk_api() -> Result<&'static MediaNdkApi, String> {
    static API: OnceLock<Result<MediaNdkApi, String>> = OnceLock::new();
    API.get_or_init(|| unsafe {
        let lib = libloading::Library::new("libmediandk.so")
            .map_err(|e| format!("dlopen libmediandk.so: {e}"))?;
        let leaked: &'static libloading::Library = Box::leak(Box::new(lib));
        Ok(MediaNdkApi {
            new_with_usage: *leaked
                .get::<ImageReaderNewWithUsageFn>(b"AImageReader_newWithUsage")
                .map_err(|e| format!("dlsym AImageReader_newWithUsage: {e}"))?,
            get_window: *leaked
                .get::<ImageReaderGetWindowFn>(b"AImageReader_getWindow")
                .map_err(|e| format!("dlsym AImageReader_getWindow: {e}"))?,
            set_image_listener: *leaked
                .get::<ImageReaderSetImageListenerFn>(b"AImageReader_setImageListener")
                .map_err(|e| format!("dlsym AImageReader_setImageListener: {e}"))?,
            acquire_latest_async: *leaked
                .get::<ImageReaderAcquireLatestAsyncFn>(b"AImageReader_acquireLatestImageAsync")
                .map_err(|e| format!("dlsym AImageReader_acquireLatestImageAsync: {e}"))?,
            delete_reader: *leaked
                .get::<ImageReaderDeleteFn>(b"AImageReader_delete")
                .map_err(|e| format!("dlsym AImageReader_delete: {e}"))?,
            get_hardware_buffer: *leaked
                .get::<ImageGetHardwareBufferFn>(b"AImage_getHardwareBuffer")
                .map_err(|e| format!("dlsym AImage_getHardwareBuffer: {e}"))?,
            delete_image: *leaked
                .get::<ImageDeleteFn>(b"AImage_delete")
                .map_err(|e| format!("dlsym AImage_delete: {e}"))?,
            delete_image_async: *leaked
                .get::<ImageDeleteAsyncFn>(b"AImage_deleteAsync")
                .map_err(|e| format!("dlsym AImage_deleteAsync: {e}"))?,
        })
    })
    .as_ref()
    .map_err(Clone::clone)
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct ReaderHandle(*mut c_void);
// SAFETY: AImageReader is thread-safe for concurrent acquire/listener calls;
// deletion only occurs after detaching its listener and draining in-flight AImages.
unsafe impl Send for ReaderHandle {}

struct ImageHandle(*mut c_void);
// SAFETY: AImage ownership moves strictly through `in_flight` and is deleted once.
unsafe impl Send for ImageHandle {}

struct InFlightImage {
    seq: u64,
    reader_gen: u64,
    image: ImageHandle,
}

struct RetiredReader {
    reader_gen: u64,
    handle: ReaderHandle,
    surface_detached: bool,
}

struct SessionStats {
    window_start: Instant,
    logged_first: bool,
    frames_sent: u64,
    fd_imports: u64,
    cached_hits: u64,
    gpu_sync_ok: u64,
    cpu_sync_fallback: u64,
    evictions: u64,
}

impl SessionStats {
    fn new() -> Self {
        Self {
            window_start: Instant::now(),
            logged_first: false,
            frames_sent: 0,
            fd_imports: 0,
            cached_hits: 0,
            gpu_sync_ok: 0,
            cpu_sync_fallback: 0,
            evictions: 0,
        }
    }

    fn maybe_log(&mut self, session_id: i32) {
        let elapsed = self.window_start.elapsed().as_secs_f64();
        if elapsed < 5.0 || self.frames_sent == 0 {
            return;
        }
        let fps = self.frames_sent as f64 / elapsed;
        let cached_pct = self.cached_hits.saturating_mul(100) / self.frames_sent.max(1);
        log::info!(
            "android-apps: session={session_id} fps={fps:.1} cached={cached_pct}% imports={} gpu_sync={} cpu_fb={} evictions={}",
            self.fd_imports,
            self.gpu_sync_ok,
            self.cpu_sync_fallback,
            self.evictions,
        );
        self.window_start = Instant::now();
        self.frames_sent = 0;
        self.fd_imports = 0;
        self.cached_hits = 0;
        self.gpu_sync_ok = 0;
        self.cpu_sync_fallback = 0;
        self.evictions = 0;
    }
}

struct ShmSlot {
    buffer_id: u64,
    width: u32,
    height: u32,
    stride_bytes: u32,
    fd: OwnedFd,
    ptr: *mut u8,
    len: usize,
}

// SAFETY: `ptr`/`len` own a private `MAP_SHARED` mapping of `fd`; writes are
// serialized per slot by `ShmSlotEntry::in_use_seq` while the mapping lives
// until `Drop`.
unsafe impl Send for ShmSlot {}
unsafe impl Sync for ShmSlot {}

impl Drop for ShmSlot {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            // SAFETY: `ptr`/`len` came from `libc::mmap` in `ShmSlot::new`.
            unsafe {
                libc::munmap(self.ptr.cast::<c_void>(), self.len);
            }
        }
    }
}

impl ShmSlot {
    fn new(buffer_id: u64, width: u32, height: u32, stride_bytes: u32) -> io::Result<Self> {
        let len = (stride_bytes as usize)
            .checked_mul(height as usize)
            .filter(|&n| n > 0)
            .ok_or_else(|| io::Error::other("invalid shm buffer dimensions"))?;
        let fd = ndk::memory_file(c"portal-aapp-shm", len)?;
        // SAFETY: valid `fd` sized to `len`.
        let ptr = unsafe {
            libc::mmap(
                ptr::null_mut(),
                len,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                fd.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED || ptr.is_null() {
            return Err(io::Error::last_os_error());
        }
        Ok(Self {
            buffer_id,
            width,
            height,
            stride_bytes,
            fd,
            ptr: ptr.cast::<u8>(),
            len,
        })
    }
}

struct ShmSlotEntry {
    slot: Arc<ShmSlot>,
    in_use_seq: Option<u64>,
    sent_to_guest: bool,
}

struct SessionFrameState {
    reader_gen: u64,
    active_reader: Option<ReaderHandle>,
    retired_readers: Vec<RetiredReader>,
    known_buffers: HashSet<u64>,
    in_flight: VecDeque<InFlightImage>,
    shm_mode: bool,
    shm_slots: Vec<ShmSlotEntry>,
    next_shm_buf_id: u64,
    next_seq: u64,
    stats: SessionStats,
}

struct NativeSession {
    conn: Arc<ClientConn>,
    state: Mutex<SessionFrameState>,
}

fn native_sessions() -> &'static Mutex<HashMap<i32, Arc<NativeSession>>> {
    static MAP: OnceLock<Mutex<HashMap<i32, Arc<NativeSession>>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

struct ClientConn {
    writer: Mutex<OwnedFd>,
}

fn sessions() -> &'static Mutex<HashMap<i32, Arc<ClientConn>>> {
    static MAP: OnceLock<Mutex<HashMap<i32, Arc<ClientConn>>>> = OnceLock::new();
    MAP.get_or_init(|| Mutex::new(HashMap::new()))
}

static STARTED: AtomicBool = AtomicBool::new(false);
static NEXT_SESSION_ID: AtomicI32 = AtomicI32::new(1);

pub fn host_dir() -> PathBuf {
    Path::new(config::APP_FILES_ROOT).join(proto::HOST_SUBDIR)
}

pub fn host_socket_path() -> PathBuf {
    host_dir().join("bridge.sock")
}

pub fn ensure_dirs() -> io::Result<PathBuf> {
    let dir = host_dir();
    fs::create_dir_all(dir.join("icons"))?;
    Ok(dir)
}

pub fn spawn_bridge(android_app: AndroidApp) {
    if STARTED.swap(true, Ordering::AcqRel) {
        return;
    }
    if let Err(error) = ensure_dirs() {
        log::warn!("android-apps: failed to create socket dirs: {error}");
        STARTED.store(false, Ordering::Release);
        return;
    }
    let path = host_socket_path();
    let _ = fs::remove_file(&path);
    let listener = match UnixListener::bind(&path) {
        Ok(listener) => listener,
        Err(error) => {
            log::warn!("android-apps: bind {} failed: {error}", path.display());
            STARTED.store(false, Ordering::Release);
            return;
        }
    };
    let spawned = thread::Builder::new()
        .name("portal-android-apps".into())
        .spawn(move || {
            log::info!("android-apps: listening on {}", path.display());
            for incoming in listener.incoming() {
                match incoming {
                    Ok(stream) => {
                        let app = android_app.clone();
                        let session_id = NEXT_SESSION_ID.fetch_add(1, Ordering::Relaxed);
                        let _ = thread::Builder::new()
                            .name(format!("portal-aapp-{session_id}"))
                            .spawn(move || handle_client(session_id, stream, app));
                    }
                    Err(error) => {
                        log::warn!("android-apps: accept failed: {error}");
                        thread::sleep(std::time::Duration::from_millis(100));
                    }
                }
            }
        });
    if let Err(error) = spawned {
        log::warn!("android-apps: listener thread failed: {error}");
        STARTED.store(false, Ordering::Release);
    }
}

fn send_msg(conn: &ClientConn, kind: u32, payload: &[u8]) -> io::Result<()> {
    let hdr = proto::encode_header(kind, payload.len() as u32);
    let guard = conn
        .writer
        .lock()
        .map_err(|_| io::Error::other("android-apps writer poisoned"))?;
    sys::send_all(&guard, &hdr)?;
    if !payload.is_empty() {
        sys::send_all(&guard, payload)?;
    }
    Ok(())
}

fn send_frame_with_fds(conn: &ClientConn, frame: &proto::FrameMsg, fds: &[i32]) -> io::Result<()> {
    let hdr = proto::encode_header(proto::MSG_FRAME, size_of::<proto::FrameMsg>() as u32);
    let guard = conn
        .writer
        .lock()
        .map_err(|_| io::Error::other("android-apps writer poisoned"))?;
    sys::send_fds(&guard, &hdr, fds)?;
    sys::send_all(&guard, proto::as_bytes(frame))
}

fn read_u32(buf: &[u8], off: usize) -> u32 {
    u32::from_ne_bytes(buf[off..off + 4].try_into().unwrap())
}

fn read_i32(buf: &[u8], off: usize) -> i32 {
    i32::from_ne_bytes(buf[off..off + 4].try_into().unwrap())
}

fn read_f32(buf: &[u8], off: usize) -> f32 {
    f32::from_ne_bytes(buf[off..off + 4].try_into().unwrap())
}

fn read_u64(buf: &[u8], off: usize) -> u64 {
    u64::from_ne_bytes(buf[off..off + 8].try_into().unwrap())
}

fn create_reader(
    api: &MediaNdkApi,
    width: u32,
    height: u32,
    shm_mode: bool,
) -> Option<ReaderHandle> {
    let gpu_candidates = [
        ("UBWC", USAGE_GPU_UBWC),
        ("GPU-linear", USAGE_GPU_LINEAR),
        ("GPU-base", USAGE_GPU_BASE),
    ];
    let shm_candidates = [
        ("SHM-CPU", USAGE_SHM_READER),
        ("CPU-only", USAGE_CPU_READ_OFTEN),
    ];
    let candidates: &[(&str, u64)] = if shm_mode {
        &shm_candidates
    } else {
        &gpu_candidates
    };
    for &(label, usage) in candidates {
        let mut reader: *mut c_void = ptr::null_mut();
        // SAFETY: `new_with_usage` writes `reader` on status == 0.
        let status = unsafe {
            (api.new_with_usage)(
                width as i32,
                height as i32,
                AIMAGE_FORMAT_RGBA_8888,
                usage,
                MAX_IMAGES,
                &raw mut reader,
            )
        };
        if status == 0 && !reader.is_null() {
            log::info!(
                "android-apps: AImageReader {width}x{height} mode={label} usage=0x{usage:x}"
            );
            return Some(ReaderHandle(reader));
        }
        log::warn!(
            "android-apps: AImageReader {width}x{height} mode={label} failed status={status}"
        );
    }
    None
}

fn attach_listener(api: &MediaNdkApi, session_id: i32, reader: ReaderHandle) {
    let mut listener = AImageReaderImageListener {
        context: session_id as usize as *mut c_void,
        on_image_available: Some(on_image_available),
    };
    // SAFETY: `AImageReader_setImageListener` copies the listener struct.
    unsafe {
        let _ = (api.set_image_listener)(reader.0, &raw mut listener);
    }
}

fn detach_listener(api: &MediaNdkApi, reader: ReaderHandle) {
    // SAFETY: clearing listener prevents new callbacks from firing.
    unsafe {
        let _ = (api.set_image_listener)(reader.0, ptr::null_mut());
    }
}

fn drain_discard(api: &MediaNdkApi, reader_ptr: *mut c_void) {
    let mut image: *mut c_void = ptr::null_mut();
    let mut fence_fd: i32 = -1;
    // SAFETY: valid live reader pointer while listener runs.
    let status =
        unsafe { (api.acquire_latest_async)(reader_ptr, &raw mut image, &raw mut fence_fd) };
    let _fence = (fence_fd >= 0).then(|| unsafe { OwnedFd::from_raw_fd(fence_fd) });
    if status == 0 && !image.is_null() {
        unsafe { (api.delete_image)(image) };
    }
}

fn image_dmabuf_fd(
    media: &MediaNdkApi,
    ahb: &AhbApi,
    image: *mut c_void,
) -> Option<(i32, *mut c_void)> {
    let mut buf: *mut c_void = ptr::null_mut();
    // SAFETY: `AImage_getHardwareBuffer` borrows the buffer owned by `image`.
    if unsafe { (media.get_hardware_buffer)(image, &raw mut buf) } != 0 || buf.is_null() {
        return None;
    }
    let handle = unsafe { (ahb.get_native_handle)(buf) };
    if handle.is_null() {
        return None;
    }
    let dma_fd = unsafe {
        let h = &*handle;
        if h.num_fds < 1 {
            return None;
        }
        *handle.add(1).cast::<libc::c_int>()
    };
    (dma_fd >= 0).then_some((dma_fd, buf))
}

#[expect(clippy::too_many_lines)]
unsafe extern "C" fn on_image_available(ctx: *mut c_void, reader_ptr: *mut c_void) {
    if reader_ptr.is_null() {
        return;
    }
    let Ok(media) = load_mediandk_api() else {
        return;
    };
    let Ok(ahb_api) = load_ahb_api() else {
        drain_discard(media, reader_ptr);
        return;
    };

    let session_id = ctx as usize as i32;
    let Some(session) = native_sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .get(&session_id)
        .cloned()
    else {
        drain_discard(media, reader_ptr);
        return;
    };

    thread_local! {
        static BOOSTED: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
    }
    if BOOSTED.with(|b| !b.replace(true)) {
        crate::android::utils::frame_pacing::prioritize_current_render_thread();
    }

    let (active, shm_mode, evicted) = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let is_active = st.active_reader.is_some_and(|r| r.0 == reader_ptr);
        if !is_active {
            (false, false, None)
        } else if st.shm_mode {
            (true, true, None)
        } else {
            let gen = st.reader_gen;
            let count = st.in_flight.iter().filter(|f| f.reader_gen == gen).count();
            let evicted = if count >= MAX_IN_FLIGHT_PER_READER {
                st.in_flight
                    .iter()
                    .position(|f| f.reader_gen == gen)
                    .and_then(|idx| {
                        st.stats.evictions += 1;
                        st.in_flight.remove(idx)
                    })
            } else {
                None
            };
            (true, false, evicted)
        }
    };
    if let Some(old) = evicted {
        unsafe { (media.delete_image)(old.image.0) };
    }
    if !active {
        drain_discard(media, reader_ptr);
        return;
    }

    let mut image: *mut c_void = ptr::null_mut();
    let mut acquire_fence_fd: i32 = -1;
    let status = unsafe {
        (media.acquire_latest_async)(reader_ptr, &raw mut image, &raw mut acquire_fence_fd)
    };
    let acquire_fence =
        (acquire_fence_fd >= 0).then(|| unsafe { OwnedFd::from_raw_fd(acquire_fence_fd) });
    if status != 0 || image.is_null() {
        return;
    }

    if shm_mode {
        unsafe {
            handle_shm_image(
                session_id,
                &session,
                reader_ptr,
                media,
                ahb_api,
                image,
                acquire_fence,
            );
        }
        return;
    }

    let Some((dma_fd, ahb)) = image_dmabuf_fd(media, ahb_api, image) else {
        drop(acquire_fence);
        unsafe { (media.delete_image)(image) };
        return;
    };

    // GPU-to-GPU acquire sync via dma-buf sync_file import; fall back to CPU wait only on error.
    let mut used_gpu_sync = false;
    let mut used_cpu_fallback = false;
    if let Some(fence) = acquire_fence {
        if import_sync_file(dma_fd, fence.as_raw_fd()) {
            used_gpu_sync = true;
        } else {
            used_cpu_fallback = true;
            if sys::wait_fence(&fence, 100).is_err() {
                log::debug!("android-apps: fallback fence wait timed out session={session_id}");
            }
        }
        drop(fence);
    }

    let mut desc = AHardwareBufferDesc::default();
    unsafe { (ahb_api.describe)(ahb, &raw mut desc) };
    let mut buffer_id: u64 = 0;
    if let Some(get_id) = ahb_api.get_id {
        if unsafe { get_id(ahb, &raw mut buffer_id) } != 0 {
            buffer_id = 0;
        }
    }
    let w = desc.width;
    let h = desc.height;
    let stride_px = if desc.stride > 0 { desc.stride } else { w };
    let fd_size = sys::dmabuf_size(dma_fd);
    let modifier = classify_rgba8888_buffer_modifier(w, h, stride_px, fd_size, desc.usage, true);

    let (seq, need_fd) = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if st.active_reader.is_none_or(|r| r.0 != reader_ptr) {
            unsafe { (media.delete_image)(image) };
            return;
        }
        st.next_seq += 1;
        let seq = st.next_seq;
        let need_fd = buffer_id == 0 || !st.known_buffers.contains(&buffer_id);
        if need_fd && buffer_id != 0 {
            st.known_buffers.insert(buffer_id);
        }
        let gen = st.reader_gen;
        st.in_flight.push_back(InFlightImage {
            seq,
            reader_gen: gen,
            image: ImageHandle(image),
        });
        record_frame_sent(
            &mut st,
            session_id,
            need_fd,
            used_gpu_sync,
            used_cpu_fallback,
            || {
                format!(
                    "android-apps: session={session_id} first frame {w}x{h} stride={stride_px} ubwc={} buf_id=0x{buffer_id:x} gpu_sync={used_gpu_sync} cpu_fb={used_cpu_fallback}",
                    modifier == DRM_FORMAT_MOD_QCOM_COMPRESSED,
                )
            },
        );
        (seq, need_fd)
    };

    let frame = proto::FrameMsg {
        width: w,
        height: h,
        stride_bytes: stride_px.saturating_mul(4),
        drm_format: proto::DRM_FORMAT_XBGR8888,
        modifier,
        seq,
        buffer_id,
        flags: if need_fd { proto::FRAME_FLAG_HAS_FD } else { 0 },
    };
    let sent = if need_fd {
        send_frame_with_fds(&session.conn, &frame, &[dma_fd])
    } else {
        send_msg(&session.conn, proto::MSG_FRAME, proto::as_bytes(&frame))
    };
    if sent.is_err() {
        let removed = {
            let mut st = session
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if need_fd && buffer_id != 0 {
                st.known_buffers.remove(&buffer_id);
            }
            st.in_flight
                .iter()
                .position(|f| f.seq == seq)
                .and_then(|idx| st.in_flight.remove(idx))
        };
        if let Some(item) = removed {
            unsafe { (media.delete_image)(item.image.0) };
        }
    }
}

unsafe fn handle_shm_image(
    session_id: i32,
    session: &Arc<NativeSession>,
    reader_ptr: *mut c_void,
    media: &MediaNdkApi,
    ahb_api: &AhbApi,
    image: *mut c_void,
    acquire_fence: Option<OwnedFd>,
) {
    let (Some(lock_fn), Some(unlock_fn)) = (ahb_api.lock, ahb_api.unlock) else {
        log::warn!("android-apps: AHardwareBuffer_lock/unlock unavailable for wl_shm fallback");
        drop(acquire_fence);
        unsafe { (media.delete_image)(image) };
        return;
    };
    if let Some(fence) = acquire_fence {
        if sys::wait_fence(&fence, 100).is_err() {
            log::debug!("android-apps: shm fence wait timed out session={session_id}");
        }
        drop(fence);
    }
    let mut ahb: *mut c_void = ptr::null_mut();
    if unsafe { (media.get_hardware_buffer)(image, &raw mut ahb) } != 0 || ahb.is_null() {
        unsafe { (media.delete_image)(image) };
        return;
    }
    let mut desc = AHardwareBufferDesc::default();
    unsafe { (ahb_api.describe)(ahb, &raw mut desc) };
    let w = desc.width;
    let h = desc.height;
    if w == 0 || h == 0 {
        unsafe { (media.delete_image)(image) };
        return;
    }
    let src_stride_px = if desc.stride > 0 { desc.stride } else { w };
    let dst_stride = w.saturating_mul(4);

    let mut src_raw: *mut c_void = ptr::null_mut();
    let lock_rc = unsafe { lock_fn(ahb, USAGE_CPU_READ_OFTEN, -1, ptr::null(), &raw mut src_raw) };
    if lock_rc != 0 || src_raw.is_null() {
        log::warn!(
            "android-apps: AHardwareBuffer_lock failed rc={lock_rc} session={session_id} {w}x{h} usage=0x{:x}",
            desc.usage
        );
        unsafe { (media.delete_image)(image) };
        return;
    }

    let reserved = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if st.active_reader.is_none_or(|r| r.0 != reader_ptr) {
            None
        } else {
            st.shm_slots.retain(|entry| {
                entry.slot.width == w
                    && entry.slot.height == h
                    && entry.slot.stride_bytes == dst_stride
            });
            let free_idx = st.shm_slots.iter().position(|e| e.in_use_seq.is_none());
            let slot_idx = match free_idx {
                Some(idx) => Some(idx),
                None if st.shm_slots.len() < SHM_POOL_SLOTS => {
                    let buf_id = st.next_shm_buf_id.saturating_add(1);
                    st.next_shm_buf_id = buf_id;
                    match ShmSlot::new(buf_id, w, h, dst_stride) {
                        Ok(slot) => {
                            st.shm_slots.push(ShmSlotEntry {
                                slot: Arc::new(slot),
                                in_use_seq: None,
                                sent_to_guest: false,
                            });
                            Some(st.shm_slots.len() - 1)
                        }
                        Err(error) => {
                            log::warn!(
                                "android-apps: shm slot alloc failed session={session_id}: {error}"
                            );
                            None
                        }
                    }
                }
                None => None,
            };
            slot_idx.and_then(|idx| {
                st.next_seq += 1;
                let seq = st.next_seq;
                let entry = &mut st.shm_slots[idx];
                let need_fd = !entry.sent_to_guest;
                let send_fd = if need_fd {
                    entry.slot.fd.try_clone().ok()
                } else {
                    None
                };
                if need_fd && send_fd.is_none() {
                    return None;
                }
                entry.in_use_seq = Some(seq);
                entry.sent_to_guest = true;
                let slot = Arc::clone(&entry.slot);
                let buffer_id = slot.buffer_id;
                record_frame_sent(&mut st, session_id, need_fd, false, false, || {
                    format!(
                        "android-apps: session={session_id} first shm frame {w}x{h} src_stride={src_stride_px} dst_stride={dst_stride} buf_id=0x{buffer_id:x}"
                    )
                });
                Some((slot, seq, buffer_id, need_fd, send_fd))
            })
        }
    };

    let Some((slot, seq, buffer_id, need_fd, send_fd)) = reserved else {
        unsafe {
            let _ = unlock_fn(ahb, ptr::null_mut());
            (media.delete_image)(image);
        }
        return;
    };

    let src_base = src_raw.cast::<u8>();
    let dst_base = slot.ptr;
    let src_stride_bytes = src_stride_px as usize * 4;
    let dst_stride_bytes = dst_stride as usize;
    let width_px = w as usize;
    unsafe {
        for y in 0..h as usize {
            let src_row = src_base.add(y * src_stride_bytes);
            let dst_row = dst_base.add(y * dst_stride_bytes);
            for x in 0..width_px {
                let s = src_row.add(x * 4);
                let d = dst_row.add(x * 4);
                // RGBA_8888 [R, G, B, A] -> little-endian XRGB8888 [B, G, R, 0xff]
                *d = *s.add(2);
                *d.add(1) = *s.add(1);
                *d.add(2) = *s;
                *d.add(3) = 0xff;
            }
        }
    }
    drop(slot);
    unsafe {
        let _ = unlock_fn(ahb, ptr::null_mut());
        (media.delete_image)(image);
    }

    let frame = proto::FrameMsg {
        width: w,
        height: h,
        stride_bytes: dst_stride,
        drm_format: proto::DRM_FORMAT_XRGB8888,
        modifier: 0,
        seq,
        buffer_id,
        flags: proto::FRAME_FLAG_SHM | if need_fd { proto::FRAME_FLAG_HAS_FD } else { 0 },
    };
    let sent = if let Some(fd) = send_fd {
        let res = send_frame_with_fds(&session.conn, &frame, &[fd.as_raw_fd()]);
        drop(fd);
        res
    } else {
        send_msg(&session.conn, proto::MSG_FRAME, proto::as_bytes(&frame))
    };
    if sent.is_err() {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        for entry in &mut st.shm_slots {
            if entry.slot.buffer_id == buffer_id && entry.in_use_seq == Some(seq) {
                entry.in_use_seq = None;
                if need_fd {
                    entry.sent_to_guest = false;
                }
                break;
            }
        }
    }
}

fn drain_retired_readers(media: &MediaNdkApi, session: &NativeSession) {
    let ready: Vec<ReaderHandle> = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let mut keep = Vec::new();
        let mut ready = Vec::new();
        let retired_readers = std::mem::take(&mut st.retired_readers);
        for retired in retired_readers {
            let busy = st
                .in_flight
                .iter()
                .any(|item| item.reader_gen == retired.reader_gen);
            if retired.surface_detached && !busy {
                ready.push(retired.handle);
            } else {
                keep.push(retired);
            }
        }
        st.retired_readers = keep;
        ready
    };
    for reader in ready {
        detach_listener(media, reader);
        unsafe { (media.delete_reader)(reader.0) };
    }
}

fn handle_frame_release(session_id: i32, seq: u64) {
    let Some(session) = native_sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .get(&session_id)
        .cloned()
    else {
        return;
    };
    let released = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        for entry in &mut st.shm_slots {
            if entry.in_use_seq == Some(seq) {
                entry.in_use_seq = None;
            }
        }
        st.in_flight
            .iter()
            .position(|item| item.seq == seq)
            .and_then(|idx| st.in_flight.remove(idx))
    };
    let Ok(media) = load_mediandk_api() else {
        return;
    };
    if let Some(item) = released {
        let rel_fd = load_ahb_api()
            .ok()
            .and_then(|ahb| image_dmabuf_fd(media, ahb, item.image.0))
            .map_or(-1, |(dma_fd, _)| export_sync_file(dma_fd));
        // SAFETY: `AImage_deleteAsync` consumes `rel_fd` when >= 0.
        unsafe { (media.delete_image_async)(item.image.0, rel_fd) };
    }
    drain_retired_readers(media, &session);
}

fn open_native_session(
    app: &AndroidApp,
    session_id: i32,
    conn: Arc<ClientConn>,
    (w, h): (u32, u32),
    dpi: u32,
    pkg: &str,
    shm_mode: bool,
) -> i32 {
    let (Ok(media), Ok(ahb)) = (load_mediandk_api(), load_ahb_api()) else {
        return -102;
    };
    let Some(reader) = create_reader(media, w, h, shm_mode) else {
        return -102;
    };
    let mut window: *mut c_void = ptr::null_mut();
    if unsafe { (media.get_window)(reader.0, &raw mut window) } != 0 || window.is_null() {
        unsafe { (media.delete_reader)(reader.0) };
        return -102;
    }
    let session = Arc::new(NativeSession {
        conn,
        state: Mutex::new(SessionFrameState {
            reader_gen: 1,
            active_reader: Some(reader),
            retired_readers: Vec::new(),
            known_buffers: HashSet::new(),
            in_flight: VecDeque::new(),
            shm_mode,
            shm_slots: Vec::new(),
            next_shm_buf_id: 0,
            next_seq: 0,
            stats: SessionStats::new(),
        }),
    });
    native_sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .insert(session_id, session);
    attach_listener(media, session_id, reader);

    let pkg = pkg.to_owned();
    let window_addr = window as usize;
    let display_id = ndk::run_in_jvm(
        |env, app| {
            let Some(cls) = bridge_class(env, app) else {
                return -1;
            };
            let Ok(jpkg) = env.new_string(&pkg) else {
                return -2;
            };
            // SAFETY: `window_addr` comes from the live `AImageReader` owned by `session`.
            let surface_raw =
                unsafe { (ahb.to_surface)(env.get_raw(), window_addr as *mut c_void) };
            if surface_raw.is_null() {
                return -3;
            }
            let surface = unsafe { JObject::from_raw(surface_raw) };
            let res = env.call_static_method(
                cls,
                "openSessionWithSurface",
                "(IIIILjava/lang/String;Landroid/view/Surface;)I",
                &[
                    JValue::Int(session_id),
                    JValue::Int(w as i32),
                    JValue::Int(h as i32),
                    JValue::Int(dpi as i32),
                    JValue::Object(&jpkg),
                    JValue::Object(&surface),
                ],
            );
            match res {
                Ok(v) => v.i().unwrap_or(-3),
                Err(_) => -3,
            }
        },
        app.clone(),
    );
    if display_id < 0 {
        teardown_native_session(app, session_id, false);
    }
    display_id
}

fn resize_native_session(app: &AndroidApp, session_id: i32, w: u32, h: u32, dpi: u32) {
    let Some(session) = native_sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .get(&session_id)
        .cloned()
    else {
        return;
    };
    let (Ok(media), Ok(ahb)) = (load_mediandk_api(), load_ahb_api()) else {
        return;
    };
    let shm_mode = session
        .state
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .shm_mode;
    let Some(new_reader) = create_reader(media, w, h, shm_mode) else {
        return;
    };
    let mut window: *mut c_void = ptr::null_mut();
    if unsafe { (media.get_window)(new_reader.0, &raw mut window) } != 0 || window.is_null() {
        unsafe { (media.delete_reader)(new_reader.0) };
        return;
    }

    let old_pair = {
        let mut st = session
            .state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let old_gen = st.reader_gen;
        let old_reader = st.active_reader.replace(new_reader);
        st.reader_gen += 1;
        st.known_buffers.clear();
        st.shm_slots.clear();
        if let Some(old) = old_reader {
            st.retired_readers.push(RetiredReader {
                reader_gen: old_gen,
                handle: old,
                surface_detached: false,
            });
        }
        old_reader.map(|r| (old_gen, r))
    };
    if let Some((_, old)) = old_pair {
        detach_listener(media, old);
    }
    attach_listener(media, session_id, new_reader);

    let window_addr = window as usize;
    let ok = ndk::run_in_jvm(
        |env, app| {
            let Some(cls) = bridge_class(env, app) else {
                return false;
            };
            let surface_raw =
                unsafe { (ahb.to_surface)(env.get_raw(), window_addr as *mut c_void) };
            if surface_raw.is_null() {
                return false;
            }
            let surface = unsafe { JObject::from_raw(surface_raw) };
            env.call_static_method(
                cls,
                "resizeSessionWithSurface",
                "(IIIILandroid/view/Surface;)Z",
                &[
                    JValue::Int(session_id),
                    JValue::Int(w as i32),
                    JValue::Int(h as i32),
                    JValue::Int(dpi as i32),
                    JValue::Object(&surface),
                ],
            )
            .ok()
            .and_then(|v| v.z().ok())
            .unwrap_or(false)
        },
        app.clone(),
    );

    if ok {
        if let Some((old_gen, _)) = old_pair {
            let mut st = session
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            for retired in &mut st.retired_readers {
                if retired.reader_gen == old_gen {
                    retired.surface_detached = true;
                }
            }
        }
    } else if let Some((old_gen, old)) = old_pair {
        detach_listener(media, new_reader);
        {
            let mut st = session
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            let failed_gen = st.reader_gen;
            st.retired_readers.retain(|r| r.reader_gen != old_gen);
            st.active_reader = Some(old);
            st.reader_gen += 1;
            st.known_buffers.clear();
            st.retired_readers.push(RetiredReader {
                reader_gen: failed_gen,
                handle: new_reader,
                surface_detached: true,
            });
        }
        attach_listener(media, session_id, old);
    }
    drain_retired_readers(media, &session);
}

fn teardown_native_session(app: &AndroidApp, session_id: i32, notify_kotlin: bool) {
    let removed = native_sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .remove(&session_id);
    if let (Some(session), Ok(media)) = (removed.as_ref(), load_mediandk_api()) {
        let active = {
            let st = session
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            st.active_reader
        };
        if let Some(reader) = active {
            detach_listener(media, reader);
        }
    }
    if notify_kotlin {
        call_close_session(app, session_id);
    }
    if let (Some(session), Ok(media)) = (removed, load_mediandk_api()) {
        let (images, readers) = {
            let mut st = session
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            let images: Vec<ImageHandle> = st.in_flight.drain(..).map(|f| f.image).collect();
            let mut readers: Vec<ReaderHandle> =
                st.retired_readers.drain(..).map(|r| r.handle).collect();
            if let Some(active) = st.active_reader.take() {
                readers.push(active);
            }
            (images, readers)
        };
        for img in images {
            unsafe { (media.delete_image)(img.0) };
        }
        for reader in readers {
            detach_listener(media, reader);
            unsafe { (media.delete_reader)(reader.0) };
        }
    }
}

fn handle_client(session_id: i32, stream: UnixStream, app: AndroidApp) {
    let Ok(read_stream) = stream.try_clone() else {
        return;
    };
    let write_fd = OwnedFd::from(stream);
    let read_fd = OwnedFd::from(read_stream);
    let conn = Arc::new(ClientConn {
        writer: Mutex::new(write_fd),
    });
    sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .insert(session_id, conn.clone());

    let mut opened = false;
    let mut prefer_shm = !crate::android::anland::is_anland_requested();
    let mut hdr_buf = [0u8; 8];
    loop {
        if sys::recv_all(&read_fd, &mut hdr_buf).is_err() {
            break;
        }
        let hdr = proto::decode_header(&hdr_buf);
        let (kind, bytes) = (hdr.kind, hdr.bytes as usize);
        if bytes > 16 * 1024 * 1024 {
            let _ = send_msg(&conn, proto::MSG_ERROR, b"message too large");
            break;
        }
        let mut payload = vec![0u8; bytes];
        if bytes > 0 && sys::recv_all(&read_fd, &mut payload).is_err() {
            break;
        }
        match kind {
            proto::MSG_LIST_APPS => {
                let json = call_list_apps(&app);
                if send_msg(&conn, proto::MSG_APPS_JSON, json.as_bytes()).is_err() {
                    break;
                }
            }
            proto::MSG_OPEN if payload.len() >= 16 => {
                let w = proto::round_up_4(read_u32(&payload, 0));
                let h = proto::round_up_4(read_u32(&payload, 4));
                let dpi = read_u32(&payload, 8).clamp(120, 640);
                let pkg_len = read_u32(&payload, 12) as usize;
                if 16 + pkg_len > payload.len() {
                    let _ = send_msg(&conn, proto::MSG_ERROR, b"invalid open payload");
                    continue;
                }
                let Ok(pkg) = std::str::from_utf8(&payload[16..16 + pkg_len]) else {
                    let _ = send_msg(&conn, proto::MSG_ERROR, b"invalid package utf8");
                    continue;
                };
                let display_id = open_native_session(
                    &app,
                    session_id,
                    conn.clone(),
                    (w, h),
                    dpi,
                    pkg,
                    prefer_shm,
                );
                if display_id >= 0 {
                    opened = true;
                }
                let reply = proto::OpenedMsg {
                    status: if display_id >= 0 { 0 } else { display_id },
                    display_id,
                };
                if send_msg(&conn, proto::MSG_OPENED, proto::as_bytes(&reply)).is_err() {
                    break;
                }
            }
            proto::MSG_RESIZE if payload.len() >= 12 => {
                let w = proto::round_up_4(read_u32(&payload, 0));
                let h = proto::round_up_4(read_u32(&payload, 4));
                let dpi = read_u32(&payload, 8).clamp(120, 640);
                resize_native_session(&app, session_id, w, h, dpi);
            }
            proto::MSG_POINTER if payload.len() >= 20 => {
                call_pointer_event(
                    &app,
                    session_id,
                    read_u32(&payload, 0) as i32,
                    read_f32(&payload, 4),
                    read_f32(&payload, 8),
                    read_u32(&payload, 12) as i32,
                    read_u32(&payload, 16) as i32,
                );
            }
            proto::MSG_SCROLL if payload.len() >= 16 => {
                call_scroll_event(
                    &app,
                    session_id,
                    read_f32(&payload, 0),
                    read_f32(&payload, 4),
                    read_f32(&payload, 8),
                    read_f32(&payload, 12),
                );
            }
            proto::MSG_TOUCH if payload.len() >= 16 => {
                call_touch_event(
                    &app,
                    session_id,
                    read_u32(&payload, 0) as i32,
                    read_i32(&payload, 4),
                    read_f32(&payload, 8),
                    read_f32(&payload, 12),
                );
            }
            proto::MSG_KEY if payload.len() >= 12 => {
                call_key_event(
                    &app,
                    session_id,
                    read_u32(&payload, 0) as i32,
                    read_u32(&payload, 4) != 0,
                    read_u32(&payload, 8) as i32,
                );
            }
            proto::MSG_FRAME_RELEASE if payload.len() >= 8 => {
                handle_frame_release(session_id, read_u64(&payload, 0));
            }
            proto::MSG_NAV_BACK => {
                call_nav_back(&app, session_id);
            }
            proto::MSG_FINGER_SCROLL if payload.len() >= 20 => {
                call_finger_scroll_event(
                    &app,
                    session_id,
                    read_u32(&payload, 0) as i32,
                    read_f32(&payload, 4),
                    read_f32(&payload, 8),
                    read_f32(&payload, 12),
                    read_f32(&payload, 16),
                );
            }
            proto::MSG_PINCH if payload.len() >= 16 => {
                call_pinch_event(
                    &app,
                    session_id,
                    read_u32(&payload, 0) as i32,
                    read_f32(&payload, 4),
                    read_f32(&payload, 8),
                    read_f32(&payload, 12),
                );
            }
            proto::MSG_TEXT if !payload.is_empty() && payload.len() <= 256 => {
                if let Ok(text) = std::str::from_utf8(&payload) {
                    call_text_event(&app, session_id, text);
                }
            }
            proto::MSG_FOCUS if payload.len() >= 4 => {
                call_focus_event(&app, session_id, read_u32(&payload, 0) != 0);
            }
            proto::MSG_PREFER_SHM => {
                prefer_shm = true;
            }
            proto::MSG_SYNC_ICONS => {
                let _ = ensure_dirs();
                let icons_dir = host_dir().join("icons");
                let json = call_sync_apps_and_icons(&app, &icons_dir);
                if send_msg(&conn, proto::MSG_APPS_JSON, json.as_bytes()).is_err() {
                    break;
                }
            }
            _ => {}
        }
    }

    sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .remove(&session_id);
    teardown_native_session(&app, session_id, opened);
}

fn record_frame_sent(
    st: &mut SessionFrameState,
    session_id: i32,
    need_fd: bool,
    used_gpu_sync: bool,
    used_cpu_fallback: bool,
    first_log: impl FnOnce() -> String,
) {
    st.stats.frames_sent += 1;
    if need_fd {
        st.stats.fd_imports += 1;
    } else {
        st.stats.cached_hits += 1;
    }
    if used_gpu_sync {
        st.stats.gpu_sync_ok += 1;
    }
    if used_cpu_fallback {
        st.stats.cpu_sync_fallback += 1;
    }
    if !st.stats.logged_first {
        st.stats.logged_first = true;
        log::info!("{}", first_log());
    }
    st.stats.maybe_log(session_id);
}

fn with_bridge_class<T>(
    app: &AndroidApp,
    default: T,
    f: impl FnOnce(&mut JNIEnv<'_>, JClass<'_>) -> Option<T>,
) -> T {
    ndk::run_in_jvm(
        |env, app| {
            bridge_class(env, app)
                .and_then(|cls| f(env, cls))
                .unwrap_or(default)
        },
        app.clone(),
    )
}

fn call_bridge_void(app: &AndroidApp, method: &str, sig: &str, args: &[JValue<'_, '_>]) {
    with_bridge_class(app, (), |env, cls| {
        let _ = env.call_static_method(cls, method, sig, args);
        Some(())
    });
}

fn call_bridge_json(app: &AndroidApp, method: &str, sig: &str, arg: Option<&str>) -> String {
    with_bridge_class(app, "[]".into(), |env, cls| {
        let jarg = match arg {
            Some(s) => Some(env.new_string(s).ok()?),
            None => None,
        };
        let args: Vec<JValue<'_, '_>> = jarg.iter().map(|s| JValue::Object(s)).collect();
        let obj = env
            .call_static_method(cls, method, sig, &args)
            .ok()?
            .l()
            .ok()?;
        if obj.is_null() {
            return None;
        }
        env.get_string(&JString::from(obj)).ok().map(Into::into)
    })
}

fn call_list_apps(app: &AndroidApp) -> String {
    call_bridge_json(app, "listAppsJson", "()Ljava/lang/String;", None)
}

fn call_pointer_event(
    app: &AndroidApp,
    session_id: i32,
    action: i32,
    x: f32,
    y: f32,
    button: i32,
    buttons: i32,
) {
    call_bridge_void(
        app,
        "pointerEvent",
        "(IIFFII)V",
        &[
            JValue::Int(session_id),
            JValue::Int(action),
            JValue::Float(x),
            JValue::Float(y),
            JValue::Int(button),
            JValue::Int(buttons),
        ],
    );
}

fn call_scroll_event(
    app: &AndroidApp,
    session_id: i32,
    x: f32,
    y: f32,
    hscroll: f32,
    vscroll: f32,
) {
    call_bridge_void(
        app,
        "scrollEvent",
        "(IFFFF)V",
        &[
            JValue::Int(session_id),
            JValue::Float(x),
            JValue::Float(y),
            JValue::Float(hscroll),
            JValue::Float(vscroll),
        ],
    );
}

fn call_touch_event(
    app: &AndroidApp,
    session_id: i32,
    action: i32,
    pointer_id: i32,
    x: f32,
    y: f32,
) {
    call_bridge_void(
        app,
        "touchEvent",
        "(IIIFF)V",
        &[
            JValue::Int(session_id),
            JValue::Int(action),
            JValue::Int(pointer_id),
            JValue::Float(x),
            JValue::Float(y),
        ],
    );
}

fn call_key_event(
    app: &AndroidApp,
    session_id: i32,
    evdev_code: i32,
    pressed: bool,
    meta_state: i32,
) {
    call_bridge_void(
        app,
        "keyEvent",
        "(IIZI)V",
        &[
            JValue::Int(session_id),
            JValue::Int(evdev_code),
            JValue::Bool(u8::from(pressed)),
            JValue::Int(meta_state),
        ],
    );
}

fn call_nav_back(app: &AndroidApp, session_id: i32) {
    call_bridge_void(app, "navBack", "(I)V", &[JValue::Int(session_id)]);
}

fn call_finger_scroll_event(
    app: &AndroidApp,
    session_id: i32,
    phase: i32,
    x: f32,
    y: f32,
    dx: f32,
    dy: f32,
) {
    call_bridge_void(
        app,
        "fingerScrollEvent",
        "(IIFFFF)V",
        &[
            JValue::Int(session_id),
            JValue::Int(phase),
            JValue::Float(x),
            JValue::Float(y),
            JValue::Float(dx),
            JValue::Float(dy),
        ],
    );
}

fn call_pinch_event(app: &AndroidApp, session_id: i32, phase: i32, x: f32, y: f32, scale: f32) {
    call_bridge_void(
        app,
        "pinchEvent",
        "(IIFFF)V",
        &[
            JValue::Int(session_id),
            JValue::Int(phase),
            JValue::Float(x),
            JValue::Float(y),
            JValue::Float(scale),
        ],
    );
}

fn call_focus_event(app: &AndroidApp, session_id: i32, focused: bool) {
    call_bridge_void(
        app,
        "focusEvent",
        "(IZ)V",
        &[JValue::Int(session_id), JValue::Bool(u8::from(focused))],
    );
}

fn call_text_event(app: &AndroidApp, session_id: i32, text: &str) {
    with_bridge_class(app, (), |env, cls| {
        let jtext = env.new_string(text).ok()?;
        let _ = env.call_static_method(
            cls,
            "textEvent",
            "(ILjava/lang/String;)V",
            &[JValue::Int(session_id), JValue::Object(&jtext)],
        );
        Some(())
    });
}

fn call_sync_apps_and_icons(app: &AndroidApp, icons_dir: &Path) -> String {
    let dir = icons_dir.to_string_lossy();
    call_bridge_json(
        app,
        "syncAppsAndIconsJson",
        "(Ljava/lang/String;)Ljava/lang/String;",
        Some(&dir),
    )
}

fn call_close_session(app: &AndroidApp, session_id: i32) {
    call_bridge_void(app, "closeSession", "(I)V", &[JValue::Int(session_id)]);
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_AndroidAppsBridge_nativeSessionClosed(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    session_id: jint,
) {
    use std::os::fd::AsRawFd;
    let Some(conn) = sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .get(&session_id)
        .cloned()
    else {
        return;
    };
    let reason = 0u32.to_ne_bytes();
    let hdr = proto::encode_header(proto::MSG_CLOSED, reason.len() as u32);
    if let Ok(guard) = conn.writer.lock() {
        let _ = sys::send_all(&guard, &hdr);
        let _ = sys::send_all(&guard, &reason);
        // SAFETY: `guard` owns a live Unix socket fd.
        unsafe {
            libc::shutdown(guard.as_raw_fd(), libc::SHUT_WR);
        }
    };
}

#[no_mangle]
pub extern "system" fn Java_app_polarbear_AndroidAppsBridge_nativeSessionTitle(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    session_id: jint,
    title: JString<'_>,
) {
    let Ok(title) = env.get_string(&title) else {
        return;
    };
    let title = String::from(title);
    if title.is_empty() {
        return;
    }
    let Some(conn) = sessions()
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .get(&session_id)
        .cloned()
    else {
        return;
    };
    let bytes = title.as_bytes();
    let capped = &bytes[..bytes.len().min(255)];
    let _ = send_msg(&conn, proto::MSG_TITLE, capped);
}
