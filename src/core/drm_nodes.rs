//! Fake DRM render-node tree for guest clients.
//!
//! Android's app sandbox denies `/dev/dri` (`SELinux`), so libdrm inside the
//! guest finds no devices. Mesa's own clients cope (the kgsl winsys talks to
//! `/dev/kgsl-3d0` directly), but anything that enumerates DRM nodes through
//! libdrm does not: Chromium/Electron statically bundle libdrm, ask it for a
//! render node with `drmGetDevices2`, and fall back to software compositing
//! when none exists. `KWin` also advertises the kgsl node's device number as
//! its dmabuf main device, which those clients then look up through
//! `/sys/dev/char/<major>:<minor>/device/drm`.
//!
//! The tree built here is bound into the guest by tawcroot so those lookups
//! succeed without any per-application flag:
//!
//! ```text
//! <base>/dri/renderD128 -> /dev/kgsl-3d0        bound over /dev/dri
//! <base>/sysfs/uevent                            bound over /sys/dev/char/M:m/device/uevent
//! <base>/sysfs/drm/renderD128 -> /sys/class/drm/renderD128
//!                                                bound over /sys/dev/char/M:m/device/drm
//! <base>/sysfs/class-drm/renderD128/             bound over /sys/class/drm
//! ```
//!
//! `uevent` and `drm/` are also bound in the device's canonical directory
//! (`/sys/devices/platform/soc/<addr>.qcom,kgsl-3d0`), where
//! `/sys/dev/char/M:m/device` really leads. `realpath()` follows those real
//! sysfs links, so sd-device (which wants the canonical syspath) and
//! bubblewrap (which canonicalizes bind sources) reach the fake entries too.
//!
//! `/sys/class/drm/renderD128` is the node's sysfs device for udev: systemd's
//! sd-device enumerates the `drm` subsystem by listing `/sys/class` and
//! reads the node's name and number from its `uevent`. `GStreamer`'s VA
//! plugin finds VA devices only that way. Android's own entries there (the
//! display's card0 and renderD128) are unreadable to apps, as is the
//! `/sys/class` listing itself; tawcroot lists binds beneath an unreadable
//! sysfs directory and reports them as sysfs, which sd-device checks.
//!
//! A `--bind=host:guest` splits on the FIRST colon only, so the guest
//! half may contain colons (`/sys/dev/char/456:0/...`) unescaped; escaping
//! them as `\:` yields a literal backslash and a bind that never matches.
//!
//! `renderD128` is a symlink so `stat` reports the kgsl character device's
//! real major:minor, which is exactly the device number `KWin` advertises. The
//! sysfs `subsystem` link already exists on the host (`platform`) and is left
//! alone. Opening the node still needs the `drmshim.so` preload, which
//! answers the DRM version query Mesa uses to pick its kgsl winsys.

use std::path::{Path, PathBuf};

/// Host path of the kgsl device whose number the fake node reports.
pub const KGSL_DEVICE: &str = "/dev/kgsl-3d0";

/// Name of the render node inside the fake `/dev/dri`.
pub const RENDER_NODE_NAME: &str = "renderD128";

/// Relative path under `<base>/sysfs/class-drm` for the standard Linux DRM
/// GPU utilization sysfs attribute (`0..=100`). Keeping it under `card0/device`
/// without a `/dev/dri/card0` node or udev `uevent`/`dev` files lets monitors
/// (Caelestia, btop, Plasma System Monitor) read GPU load while leaving libdrm
/// and sd-device focused solely on `renderD128`.
pub const GPU_BUSY_PERCENT_REL: &str = "card0/device/gpu_busy_percent";

/// Host path of the live `gpu_busy_percent` file under a fake-drm base dir.
pub fn gpu_busy_percent_path(base: &Path) -> PathBuf {
    base.join("sysfs/class-drm").join(GPU_BUSY_PERCENT_REL)
}

/// Split a Linux `dev_t` into `(major, minor)` (glibc/bionic `major`/`minor`).
pub fn dev_major_minor(rdev: u64) -> (u32, u32) {
    let major = (((rdev >> 8) & 0xfff) | ((rdev >> 32) & !0xfff)) as u32;
    let minor = ((rdev & 0xff) | ((rdev >> 12) & !0xff)) as u32;
    (major, minor)
}

/// Guest sysfs directory libdrm consults for a character device number.
pub fn guest_sysfs_device_dir(major: u32, minor: u32) -> String {
    format!("/sys/dev/char/{major}:{minor}/device")
}

/// Contents of the fake `uevent`. libdrm's platform-bus parser needs
/// `OF_FULLNAME` for the bus id and `OF_COMPATIBLE_*` for the device info.
pub fn fake_uevent() -> &'static str {
    "DRIVER=kgsl\n\
     OF_NAME=qcom,kgsl-3d0\n\
     OF_FULLNAME=/soc/qcom,kgsl-3d0@3d00000\n\
     OF_COMPATIBLE_0=qcom,kgsl-3d0\n\
     OF_COMPATIBLE_N=1\n"
}

/// `uevent` of the render node's own sysfs device, as udev reads it.
pub fn class_uevent(major: u32, minor: u32) -> String {
    format!("MAJOR={major}\nMINOR={minor}\nDEVNAME=dri/{RENDER_NODE_NAME}\nDEVTYPE=drm_minor\n")
}

/// The bind mounts (`host`, `guest`) that expose the tree.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FakeDrmBinds {
    pub dri_dir: PathBuf,
    pub uevent_file: PathBuf,
    pub drm_dir: PathBuf,
    pub class_dir: PathBuf,
    /// Guest path `/sys/dev/char/M:m/device` resolves to, when readable.
    pub canonical_device_dir: Option<PathBuf>,
    /// Optional `(host_dir, guest_target)` overlay replacing a char-device
    /// sysfs node when the host's `/sys/dev/char/M:m/device` symlink (or its
    /// `subsystem`) is SELinux-denied. When `Some`, `pairs()` omits the
    /// `/sys/dev/char/M:m/device/{uevent,drm}` child binds so tawcroot follows
    /// the real `/sys/dev/char/M:m` symlink into `guest_target` (or routes
    /// `/sys/dev/char/M:m` directly when even that link is unreadable).
    pub char_node_bind: Option<(PathBuf, PathBuf)>,
    pub major: u32,
    pub minor: u32,
}

impl FakeDrmBinds {
    /// `(host path, guest path)` pairs in bind order.
    pub fn pairs(&self) -> Vec<(PathBuf, PathBuf)> {
        let mut pairs = if let Some((host_char, guest_char)) = &self.char_node_bind {
            vec![
                (self.dri_dir.clone(), PathBuf::from("/dev/dri")),
                (self.class_dir.clone(), PathBuf::from("/sys/class/drm")),
                (host_char.clone(), guest_char.clone()),
            ]
        } else {
            let device_dir = guest_sysfs_device_dir(self.major, self.minor);
            vec![
                (self.dri_dir.clone(), PathBuf::from("/dev/dri")),
                (
                    self.uevent_file.clone(),
                    PathBuf::from(format!("{device_dir}/uevent")),
                ),
                (
                    self.drm_dir.clone(),
                    PathBuf::from(format!("{device_dir}/drm")),
                ),
                (self.class_dir.clone(), PathBuf::from("/sys/class/drm")),
            ]
        };
        if let Some(canonical) = &self.canonical_device_dir {
            pairs.push((self.uevent_file.clone(), canonical.join("uevent")));
            pairs.push((self.drm_dir.clone(), canonical.join("drm")));
        }
        pairs
    }
}

/// Lexically resolve the `/sys/dev/char/M:m` symlink target without touching
/// the target directory (which may be SELinux-denied on newer Android builds).
#[cfg(unix)]
pub fn char_device_target(sys: &Path, major: u32, minor: u32) -> Option<PathBuf> {
    use std::ffi::OsStr;
    use std::path::Component;

    let link = std::fs::read_link(sys.join(format!("dev/char/{major}:{minor}"))).ok()?;
    let mut parts: Vec<&OsStr> = if link.is_absolute() {
        Vec::new()
    } else {
        vec![OsStr::new("sys"), OsStr::new("dev"), OsStr::new("char")]
    };
    for component in link.components() {
        match component {
            Component::RootDir => parts.clear(),
            Component::CurDir => {}
            Component::ParentDir => {
                parts.pop()?;
            }
            Component::Normal(name) => parts.push(name),
            Component::Prefix(_) => return None,
        }
    }
    if parts.len() < 2 || parts[0] != OsStr::new("sys") {
        return None;
    }
    let mut resolved = PathBuf::from("/");
    for part in parts {
        resolved.push(part);
    }
    Some(resolved)
}

#[cfg(unix)]
fn has_readable_platform_subsystem(sys: &Path, guest_dir: &Path) -> bool {
    let Ok(rel) = guest_dir.strip_prefix("/sys") else {
        return false;
    };
    std::fs::read_link(sys.join(rel).join("subsystem"))
        .is_ok_and(|target| target.ends_with(Path::new("bus/platform")))
}

/// Where `/sys/dev/char/M:m/device` leads under the sysfs mounted at
/// `sys` (`/sys` on the device), as a `/sys/...` path; `None` when it cannot
/// be resolved or is the same directory.
#[cfg(unix)]
pub fn canonical_device_dir(sys: &Path, major: u32, minor: u32) -> Option<PathBuf> {
    let link = sys.join(format!("dev/char/{major}:{minor}/device"));
    if let (Ok(real), Ok(sys_real)) = (std::fs::canonicalize(&link), std::fs::canonicalize(sys)) {
        if let Ok(rel) = real.strip_prefix(&sys_real) {
            let canonical = Path::new("/sys").join(rel);
            if canonical != Path::new(&guest_sysfs_device_dir(major, minor)) {
                return Some(canonical);
            }
            return None;
        }
    }

    // Fallback when `/sys/dev/char/M:m/device` is unreadable (e.g. Android 17
    // `vendor_sysfs_kgsl` SELinux policy): walk strict ancestors of the
    // readable `/sys/dev/char/M:m` symlink target to find the platform device.
    let target = char_device_target(sys, major, minor)?;
    let mut cur = target.parent();
    for _ in 0..6 {
        let Some(anc) = cur else {
            break;
        };
        if !anc.starts_with("/sys/devices") || anc == Path::new("/sys/devices") {
            break;
        }
        if has_readable_platform_subsystem(sys, anc) {
            return Some(anc.to_path_buf());
        }
        cur = anc.parent();
    }
    None
}

/// Build (or refresh) the fake tree under `base` for a kgsl node with the
/// given `dev_t`. Idempotent; only writes what differs.
#[cfg(unix)]
pub fn build_fake_drm_tree(base: &Path, kgsl_rdev: u64) -> std::io::Result<FakeDrmBinds> {
    build_fake_drm_tree_with_sys(base, Path::new("/sys"), kgsl_rdev)
}

/// Build (or refresh) the fake tree under `base`, probing sysfs mounted at
/// `sys`. Separated from [`build_fake_drm_tree`] so tests can simulate
/// SELinux-blocked sysfs layouts.
#[cfg(unix)]
pub fn build_fake_drm_tree_with_sys(
    base: &Path,
    sys: &Path,
    kgsl_rdev: u64,
) -> std::io::Result<FakeDrmBinds> {
    use std::fs;
    use std::os::unix::fs::symlink;

    let (major, minor) = dev_major_minor(kgsl_rdev);
    let dri_dir = base.join("dri");
    let sysfs_dir = base.join("sysfs");
    let drm_dir = sysfs_dir.join("drm");
    let uevent_file = sysfs_dir.join("uevent");
    let class_dir = sysfs_dir.join("class-drm");
    let class_node = class_dir.join(RENDER_NODE_NAME);
    let busy_file = class_dir.join(GPU_BUSY_PERCENT_REL);
    fs::create_dir_all(&dri_dir)?;
    fs::create_dir_all(&drm_dir)?;
    fs::create_dir_all(&class_node)?;
    if let Some(parent) = busy_file.parent() {
        fs::create_dir_all(parent)?;
    }

    let ensure_link = |target: &Path, link: &Path| -> std::io::Result<()> {
        if fs::read_link(link).ok().as_deref() != Some(target) {
            let _ = fs::remove_file(link);
            symlink(target, link)?;
        }
        Ok(())
    };
    let ensure_file = |path: &Path, contents: &str| -> std::io::Result<()> {
        if fs::read_to_string(path).ok().as_deref() != Some(contents) {
            fs::write(path, contents)?;
        }
        Ok(())
    };

    let dev_num_text = format!("{major}:{minor}\n");
    let node_uevent = class_uevent(major, minor);
    ensure_link(Path::new(KGSL_DEVICE), &dri_dir.join(RENDER_NODE_NAME))?;
    ensure_file(&uevent_file, fake_uevent())?;
    let class_path = format!("/sys/class/drm/{RENDER_NODE_NAME}");
    ensure_link(Path::new(&class_path), &drm_dir.join(RENDER_NODE_NAME))?;
    ensure_file(&class_dir.join("version"), "drm 1.1.0 20060810\n")?;
    ensure_file(&class_node.join("uevent"), &node_uevent)?;
    ensure_file(&class_node.join("dev"), &dev_num_text)?;
    ensure_link(Path::new("/sys/class/drm"), &class_node.join("subsystem"))?;
    ensure_link(
        Path::new(&guest_sysfs_device_dir(major, minor)),
        &class_node.join("device"),
    )?;
    if !busy_file.is_file() {
        fs::write(&busy_file, "0\n")?;
    }

    let direct_device_dir = sys.join(format!("dev/char/{major}:{minor}/device"));
    let direct_device_ok = fs::canonicalize(&direct_device_dir).is_ok()
        && fs::read_link(direct_device_dir.join("subsystem")).is_ok();
    let canonical = canonical_device_dir(sys, major, minor);

    let char_node_bind = if direct_device_ok {
        None
    } else {
        let char_target = char_device_target(sys, major, minor);
        match (char_target.as_ref(), canonical.as_ref()) {
            (Some(target), Some(canon)) if has_readable_platform_subsystem(sys, canon) => {
                let char_node_dir = sysfs_dir.join("char-node");
                fs::create_dir_all(&char_node_dir)?;
                ensure_file(&char_node_dir.join("dev"), &dev_num_text)?;
                ensure_file(&char_node_dir.join("uevent"), &node_uevent)?;
                ensure_link(
                    Path::new("/sys/class/drm"),
                    &char_node_dir.join("subsystem"),
                )?;
                ensure_link(canon, &char_node_dir.join("device"))?;
                Some((char_node_dir, target.clone()))
            }
            _ => {
                let fallback_dir = sysfs_dir.join("char-node-fallback");
                let fallback_dev = fallback_dir.join("device");
                let fallback_drm = fallback_dev.join("drm");
                fs::create_dir_all(&fallback_drm)?;
                ensure_file(&fallback_dir.join("dev"), &dev_num_text)?;
                ensure_file(&fallback_dir.join("uevent"), &node_uevent)?;
                ensure_link(Path::new("/sys/class/drm"), &fallback_dir.join("subsystem"))?;
                ensure_file(&fallback_dev.join("uevent"), fake_uevent())?;
                ensure_link(
                    Path::new("/sys/bus/platform"),
                    &fallback_dev.join("subsystem"),
                )?;
                ensure_link(Path::new(&class_path), &fallback_drm.join(RENDER_NODE_NAME))?;
                let guest_target = char_target
                    .unwrap_or_else(|| PathBuf::from(format!("/sys/dev/char/{major}:{minor}")));
                Some((fallback_dir, guest_target))
            }
        }
    };

    Ok(FakeDrmBinds {
        dri_dir,
        uevent_file,
        drm_dir,
        class_dir,
        canonical_device_dir: canonical,
        char_node_bind,
        major,
        minor,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_device_numbers_like_libc() {
        // makedev(456, 0) on 64-bit glibc/bionic.
        let rdev = 456u64 << 8;
        assert_eq!(dev_major_minor(rdev), (456, 0));
        // makedev(226, 128), the conventional DRM render node.
        let rdev = (226u64 << 8) | 0x80;
        assert_eq!(dev_major_minor(rdev), (226, 128));
        // A minor above 255 uses the high bits.
        let rdev = 10u64 << 8 | 0x2f | (0x3u64 << 20);
        assert_eq!(dev_major_minor(rdev), (10, 0x2f | (0x3 << 8)));
    }

    #[test]
    fn guest_paths_follow_the_device_number() {
        assert_eq!(guest_sysfs_device_dir(456, 0), "/sys/dev/char/456:0/device");
    }

    #[test]
    fn uevent_carries_what_libdrm_platform_parsing_reads() {
        let text = fake_uevent();
        assert!(text.lines().any(|l| l.starts_with("OF_FULLNAME=")));
        assert!(text.lines().any(|l| l == "OF_COMPATIBLE_N=1"));
        assert!(text.lines().any(|l| l.starts_with("OF_COMPATIBLE_0=")));
        assert!(text.ends_with('\n'));
    }

    #[test]
    fn bind_pairs_cover_dev_dri_and_the_sysfs_entries() {
        let binds = FakeDrmBinds {
            dri_dir: PathBuf::from("/h/dri"),
            uevent_file: PathBuf::from("/h/sysfs/uevent"),
            drm_dir: PathBuf::from("/h/sysfs/drm"),
            class_dir: PathBuf::from("/h/sysfs/class-drm"),
            canonical_device_dir: None,
            char_node_bind: None,
            major: 456,
            minor: 0,
        };
        let pairs = binds.pairs();
        assert_eq!(pairs.len(), 4);
        assert_eq!(pairs[0].1, PathBuf::from("/dev/dri"));
        assert_eq!(
            pairs[1].1,
            PathBuf::from("/sys/dev/char/456:0/device/uevent")
        );
        assert_eq!(pairs[2].1, PathBuf::from("/sys/dev/char/456:0/device/drm"));
        assert_eq!(pairs[3].1, PathBuf::from("/sys/class/drm"));
    }

    #[test]
    fn canonical_device_dir_gets_the_sysfs_entries_too() {
        let binds = FakeDrmBinds {
            dri_dir: PathBuf::from("/h/dri"),
            uevent_file: PathBuf::from("/h/sysfs/uevent"),
            drm_dir: PathBuf::from("/h/sysfs/drm"),
            class_dir: PathBuf::from("/h/sysfs/class-drm"),
            canonical_device_dir: Some(PathBuf::from("/sys/devices/platform/soc/gpu")),
            char_node_bind: None,
            major: 456,
            minor: 0,
        };
        let pairs = binds.pairs();
        assert_eq!(pairs.len(), 6);
        assert_eq!(
            pairs[4],
            (
                PathBuf::from("/h/sysfs/uevent"),
                PathBuf::from("/sys/devices/platform/soc/gpu/uevent")
            )
        );
        assert_eq!(
            pairs[5],
            (
                PathBuf::from("/h/sysfs/drm"),
                PathBuf::from("/sys/devices/platform/soc/gpu/drm")
            )
        );
    }

    #[cfg(unix)]
    #[test]
    fn canonical_device_dir_follows_the_sysfs_links() {
        use std::os::unix::fs::symlink;
        let temp = tempfile::tempdir().unwrap();
        let sys = temp.path();
        std::fs::create_dir_all(sys.join("devices/platform/soc/gpu/kgsl/kgsl-3d0")).unwrap();
        std::fs::create_dir_all(sys.join("dev/char")).unwrap();
        symlink(
            "../../devices/platform/soc/gpu/kgsl/kgsl-3d0",
            sys.join("dev/char/456:0"),
        )
        .unwrap();
        symlink(
            "../../../gpu",
            sys.join("devices/platform/soc/gpu/kgsl/kgsl-3d0/device"),
        )
        .unwrap();
        assert_eq!(
            canonical_device_dir(sys, 456, 0),
            Some(PathBuf::from("/sys/devices/platform/soc/gpu"))
        );
        assert_eq!(canonical_device_dir(sys, 456, 1), None);
    }

    #[test]
    fn class_uevent_names_the_render_node_for_udev() {
        let text = class_uevent(456, 0);
        assert!(text.lines().any(|l| l == "MAJOR=456"));
        assert!(text.lines().any(|l| l == "MINOR=0"));
        assert!(text.lines().any(|l| l == "DEVNAME=dri/renderD128"));
    }

    #[cfg(unix)]
    #[test]
    fn tree_is_built_idempotently_with_a_kgsl_symlink() {
        let temp = tempfile::tempdir().unwrap();
        let rdev = 456u64 << 8;
        let first = build_fake_drm_tree(temp.path(), rdev).unwrap();
        let second = build_fake_drm_tree(temp.path(), rdev).unwrap();
        assert_eq!(first, second);
        assert_eq!((first.major, first.minor), (456, 0));

        let node = first.dri_dir.join(RENDER_NODE_NAME);
        assert_eq!(
            std::fs::read_link(&node).unwrap(),
            PathBuf::from(KGSL_DEVICE)
        );
        assert_eq!(
            std::fs::read_to_string(&first.uevent_file).unwrap(),
            fake_uevent()
        );
        assert!(first.drm_dir.is_dir());
        assert_eq!(
            std::fs::read_link(first.drm_dir.join(RENDER_NODE_NAME)).unwrap(),
            PathBuf::from("/sys/class/drm/renderD128")
        );
        let class_node = first.class_dir.join(RENDER_NODE_NAME);
        assert_eq!(
            std::fs::read_to_string(class_node.join("uevent")).unwrap(),
            class_uevent(456, 0)
        );
        assert_eq!(
            std::fs::read_to_string(class_node.join("dev")).unwrap(),
            "456:0\n"
        );
        assert_eq!(
            std::fs::read_link(class_node.join("subsystem")).unwrap(),
            PathBuf::from("/sys/class/drm")
        );
        assert_eq!(
            std::fs::read_link(class_node.join("device")).unwrap(),
            PathBuf::from("/sys/dev/char/456:0/device")
        );
    }

    #[cfg(unix)]
    #[test]
    fn accessible_host_sysfs_keeps_legacy_bind_layout() {
        use std::os::unix::fs::symlink;

        let sys_temp = tempfile::tempdir().unwrap();
        let base_temp = tempfile::tempdir().unwrap();
        let sys = sys_temp.path();
        let gpu_dir = sys.join("devices/platform/soc/gpu");
        let kgsl_dir = gpu_dir.join("kgsl/kgsl-3d0");
        std::fs::create_dir_all(&kgsl_dir).unwrap();
        std::fs::create_dir_all(sys.join("dev/char")).unwrap();
        std::fs::create_dir_all(sys.join("bus/platform")).unwrap();
        symlink(
            "../../devices/platform/soc/gpu/kgsl/kgsl-3d0",
            sys.join("dev/char/456:0"),
        )
        .unwrap();
        symlink("../../../gpu", kgsl_dir.join("device")).unwrap();
        symlink("../../../../bus/platform", gpu_dir.join("subsystem")).unwrap();

        let tree = build_fake_drm_tree_with_sys(base_temp.path(), sys, 456u64 << 8).unwrap();
        assert_eq!(tree.char_node_bind, None);
        assert_eq!(
            tree.canonical_device_dir,
            Some(PathBuf::from("/sys/devices/platform/soc/gpu"))
        );
        let pairs = tree.pairs();
        assert_eq!(pairs.len(), 6);
        assert_eq!(pairs[0].1, PathBuf::from("/dev/dri"));
        assert_eq!(
            pairs[1].1,
            PathBuf::from("/sys/dev/char/456:0/device/uevent")
        );
        assert_eq!(pairs[2].1, PathBuf::from("/sys/dev/char/456:0/device/drm"));
        assert_eq!(pairs[3].1, PathBuf::from("/sys/class/drm"));
        assert_eq!(
            pairs[4].1,
            PathBuf::from("/sys/devices/platform/soc/gpu/uevent")
        );
        assert_eq!(
            pairs[5].1,
            PathBuf::from("/sys/devices/platform/soc/gpu/drm")
        );
    }

    #[cfg(unix)]
    #[test]
    fn blocked_kgsl_device_link_uses_char_node_overlay_and_discovers_canonical_dir() {
        use std::os::unix::fs::{symlink, PermissionsExt};

        struct RestoreMode(PathBuf);
        impl Drop for RestoreMode {
            fn drop(&mut self) {
                let _ = std::fs::set_permissions(&self.0, std::fs::Permissions::from_mode(0o755));
            }
        }

        let sys_temp = tempfile::tempdir().unwrap();
        let base_temp = tempfile::tempdir().unwrap();
        let sys = sys_temp.path();
        let gpu_dir = sys.join("devices/platform/soc/3d00000.qcom,kgsl-3d0");
        let kgsl_dir = gpu_dir.join("kgsl/kgsl-3d0");
        std::fs::create_dir_all(&kgsl_dir).unwrap();
        std::fs::create_dir_all(sys.join("dev/char")).unwrap();
        std::fs::create_dir_all(sys.join("bus/platform")).unwrap();
        symlink(
            "../../devices/platform/soc/3d00000.qcom,kgsl-3d0/kgsl/kgsl-3d0",
            sys.join("dev/char/478:0"),
        )
        .unwrap();
        symlink("../../..", kgsl_dir.join("device")).unwrap();
        symlink("../../../../bus/platform", gpu_dir.join("subsystem")).unwrap();

        let _restore = RestoreMode(kgsl_dir.clone());
        std::fs::set_permissions(&kgsl_dir, std::fs::Permissions::from_mode(0o000)).unwrap();

        let expected_canon = PathBuf::from("/sys/devices/platform/soc/3d00000.qcom,kgsl-3d0");
        let expected_char_target = expected_canon.join("kgsl/kgsl-3d0");
        assert_eq!(
            canonical_device_dir(sys, 478, 0),
            Some(expected_canon.clone())
        );

        let rdev = 478u64 << 8;
        let first = build_fake_drm_tree_with_sys(base_temp.path(), sys, rdev).unwrap();
        let second = build_fake_drm_tree_with_sys(base_temp.path(), sys, rdev).unwrap();
        assert_eq!(first, second);
        assert_eq!(first.canonical_device_dir, Some(expected_canon.clone()));
        let expected_char_host = base_temp.path().join("sysfs/char-node");
        assert_eq!(
            first.char_node_bind,
            Some((expected_char_host.clone(), expected_char_target.clone()))
        );
        assert_eq!(
            std::fs::read_link(expected_char_host.join("device")).unwrap(),
            expected_canon
        );
        assert_eq!(
            std::fs::read_link(expected_char_host.join("subsystem")).unwrap(),
            PathBuf::from("/sys/class/drm")
        );
        assert_eq!(
            std::fs::read_to_string(expected_char_host.join("dev")).unwrap(),
            "478:0\n"
        );
        assert_eq!(
            std::fs::read_to_string(expected_char_host.join("uevent")).unwrap(),
            class_uevent(478, 0)
        );

        let pairs = first.pairs();
        assert_eq!(pairs.len(), 5);
        assert!(pairs
            .iter()
            .all(|(_, guest)| !guest.starts_with("/sys/dev/char/478:0")));
        assert_eq!(pairs[0].1, PathBuf::from("/dev/dri"));
        assert_eq!(pairs[1].1, PathBuf::from("/sys/class/drm"));
        assert_eq!(pairs[2], (expected_char_host, expected_char_target));
        assert_eq!(pairs[3].1, expected_canon.join("uevent"));
        assert_eq!(pairs[4].1, expected_canon.join("drm"));
    }

    #[cfg(unix)]
    #[test]
    fn unreadable_char_node_falls_back_to_self_contained_overlay() {
        let sys_temp = tempfile::tempdir().unwrap();
        let base_temp = tempfile::tempdir().unwrap();
        let rdev = 478u64 << 8;

        let tree = build_fake_drm_tree_with_sys(base_temp.path(), sys_temp.path(), rdev).unwrap();
        let expected_host = base_temp.path().join("sysfs/char-node-fallback");
        assert_eq!(tree.canonical_device_dir, None);
        assert_eq!(
            tree.char_node_bind,
            Some((expected_host.clone(), PathBuf::from("/sys/dev/char/478:0")))
        );
        assert_eq!(
            std::fs::read_link(expected_host.join("device/subsystem")).unwrap(),
            PathBuf::from("/sys/bus/platform")
        );
        assert_eq!(
            std::fs::read_to_string(expected_host.join("device/uevent")).unwrap(),
            fake_uevent()
        );
        assert_eq!(
            std::fs::read_link(expected_host.join("device/drm/renderD128")).unwrap(),
            PathBuf::from("/sys/class/drm/renderD128")
        );
        let pairs = tree.pairs();
        assert_eq!(pairs.len(), 3);
        assert_eq!(
            pairs[2],
            (expected_host, PathBuf::from("/sys/dev/char/478:0"))
        );
    }

    #[cfg(unix)]
    #[test]
    fn a_wrong_symlink_or_stale_uevent_is_repaired() {
        let temp = tempfile::tempdir().unwrap();
        let first = build_fake_drm_tree(temp.path(), 456u64 << 8).unwrap();
        let node = first.dri_dir.join(RENDER_NODE_NAME);
        std::fs::remove_file(&node).unwrap();
        std::os::unix::fs::symlink("/dev/null", &node).unwrap();
        std::fs::write(&first.uevent_file, "stale\n").unwrap();

        build_fake_drm_tree(temp.path(), 456u64 << 8).unwrap();
        assert_eq!(
            std::fs::read_link(&node).unwrap(),
            PathBuf::from(KGSL_DEVICE)
        );
        assert_eq!(
            std::fs::read_to_string(&first.uevent_file).unwrap(),
            fake_uevent()
        );
    }
}
