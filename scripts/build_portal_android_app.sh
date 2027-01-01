#!/usr/bin/env bash
# Cross-build the guest Wayland client for zero-copy Android app windows.
#
# Usage: scripts/build_portal_android_app.sh
#
# Uses the NDK's clang with a guest aarch64 glibc sysroot snapshot and
# generates Wayland extension protocol sources into a temporary directory via
# wayland-scanner (override with PORTAL_WAYLAND_PROTO_OUT).
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ndk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}/ndk/27.2.12479018"
clang="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"

# The sysroot snapshot (Arch ARM64 headers + libraries) that the bridge was
# developed against. Adjust if you have a fresher one.
sysroot="${PORTAL_AARCH64_SYSROOT:-/tmp/aarch64-sysroot}"
gcc_dir="$sysroot/usr/lib/gcc/aarch64-unknown-linux-gnu"/*

if [ -n "${PORTAL_WAYLAND_PROTO_OUT:-}" ]; then
    proto_dir="$PORTAL_WAYLAND_PROTO_OUT"
    mkdir -p "$proto_dir"
else
    proto_dir="$(mktemp -d)"
    trap 'rm -rf "$proto_dir"' EXIT
fi

if [ ! -x "$clang" ]; then
    echo "error: NDK 27.2.12479018 clang not found at $clang" >&2
    exit 1
fi
if [ ! -d "$sysroot" ]; then
    echo "error: aarch64 sysroot not found at $sysroot (set PORTAL_AARCH64_SYSROOT)" >&2
    exit 1
fi

# Generate any missing protocol pair individually when wayland-scanner is
# available.
gen_proto() {
    local xml="$1"
    local h_out="$proto_dir/$2"
    local c_out="$proto_dir/$3"
    if [ ! -f "$h_out" ] || [ ! -f "$c_out" ]; then
        local scanner
        scanner="$(command -v wayland-scanner || true)"
        [ -n "$scanner" ] || {
            echo "error: missing $h_out or $c_out and no wayland-scanner" >&2
            exit 1
        }
        mkdir -p "$proto_dir"
        "$scanner" client-header "$xml" "$h_out"
        "$scanner" private-code "$xml" "$c_out"
    fi
}

share="$sysroot/usr/share"
gen_proto "$share/wayland-protocols/stable/xdg-shell/xdg-shell.xml" xdg-shell-client-protocol.h xdg-shell-protocol.c
gen_proto "$share/wayland-protocols/stable/linux-dmabuf/linux-dmabuf-v1.xml" linux-dmabuf-client-protocol.h linux-dmabuf-protocol.c
gen_proto "$share/wayland-protocols/stable/viewporter/viewporter.xml" viewporter-client-protocol.h viewporter-protocol.c
gen_proto "$share/wayland-protocols/staging/fractional-scale/fractional-scale-v1.xml" fractional-scale-v1-client-protocol.h fractional-scale-v1-protocol.c
gen_proto "$share/wayland-protocols/unstable/pointer-gestures/pointer-gestures-unstable-v1.xml" pointer-gestures-unstable-v1-client-protocol.h pointer-gestures-unstable-v1-protocol.c
gen_proto "$share/wayland-protocols/unstable/xdg-decoration/xdg-decoration-unstable-v1.xml" xdg-decoration-unstable-v1-client-protocol.h xdg-decoration-unstable-v1-protocol.c

out="${1:-$repo_root/assets/guest-arm64/portal-android-app}"

# shellcheck disable=SC2086
"$clang" \
    --target=aarch64-unknown-linux-gnu \
    --sysroot="$sysroot" \
    -B"$gcc_dir" \
    -fuse-ld=lld \
    -O2 -Wall -Wextra \
    -I"$proto_dir" \
    -o "$out" \
    "$repo_root/assets/guest-arm64/portal-android-app.c" \
    "$proto_dir/xdg-shell-protocol.c" \
    "$proto_dir/linux-dmabuf-protocol.c" \
    "$proto_dir/viewporter-protocol.c" \
    "$proto_dir/fractional-scale-v1-protocol.c" \
    "$proto_dir/pointer-gestures-unstable-v1-protocol.c" \
    "$proto_dir/xdg-decoration-unstable-v1-protocol.c" \
    -lwayland-client \
    -lxkbcommon \
    -Wl,-z,max-page-size=16384

echo "built $out"
