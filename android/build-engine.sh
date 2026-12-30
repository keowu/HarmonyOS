#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 4 ]]; then
    printf 'Usage: %s NDK_DIRECTORY QEMU_SOURCE DEPENDENCY_PREFIX BUILD_DIRECTORY\n' "$0" >&2
    exit 2
fi
toolchain="$(realpath "$1")/toolchains/llvm/prebuilt/linux-x86_64"
android_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
source="$(realpath "$2")"
prefix="$(realpath "$3")"
build="$(realpath -m "$4")"
# Bionic exposes memfd_create to QEMU's configure probe from API 30.
cc="$toolchain/bin/aarch64-linux-android30-clang"
[[ -x "$cc" && -x "$source/configure" ]] || {
    printf 'Expected an Android NDK and a QEMU 7.2.20 source tree\n' >&2
    exit 1
}

[[ -f "$source/VERSION" && "$(cat "$source/VERSION")" == 7.2.20 ]] || {
    printf 'Expected QEMU 7.2.20 for the Android engine\n' >&2
    exit 1
}

export CC="$cc" CXX="$cc++"
export AR="$toolchain/bin/llvm-ar" NM="$toolchain/bin/llvm-nm"
export RANLIB="$toolchain/bin/llvm-ranlib" STRIP="$toolchain/bin/llvm-strip"
export OBJCOPY="$toolchain/bin/llvm-objcopy" LD="$toolchain/bin/ld.lld"
export PKG_CONFIG_PATH= PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig"
pkg-config --atleast-version=2.56 glib-2.0
pkg-config --exists pixman-1 slirp

# Accept only a clean source tree or one with the complete Android patch.
patch_file="$android_root/engine/qemu-7.2.20.patch"
if patch --directory="$source" -p1 --batch --forward --fuzz=0 --dry-run -i "$patch_file" >/dev/null; then
    patch --directory="$source" -p1 --batch --forward --fuzz=0 -i "$patch_file"
elif ! patch --directory="$source" -p1 --batch --reverse --fuzz=0 --dry-run -i "$patch_file" >/dev/null; then
    printf 'Cannot apply the Kurumi patch; use a fresh QEMU 7.2.20 source tree\n' >&2
    exit 1
fi

mkdir -p "$build"
cd "$build"
printf '%s\n' '#!/bin/sh' 'exec pkg-config --static "$@"' > "$build/ndk-pkg-config"
chmod +x "$build/ndk-pkg-config"
export PKG_CONFIG="$build/ndk-pkg-config"
"$source/configure" --cross-prefix=aarch64-linux-android- --cpu=aarch64 \
    --target-list=aarch64-softmmu --without-default-features --enable-tcg --enable-fdt=git \
    --disable-werror --disable-plugins --enable-pie --enable-tools --enable-slirp \
    "--extra-ldflags=-Wl,-z,max-page-size=16384 -L$prefix/lib -lEGL -lGLESv3"
ninja -j "${KURUMI_BUILD_JOBS:-4}" qemu-system-aarch64 qemu-img
"$cc" -c "$android_root/smoke-guest.S" -o smoke-guest.o
"$toolchain/bin/ld.lld" --oformat=binary -Ttext=0x40200000 -e _start smoke-guest.o -o smoke-guest.bin
cp "$toolchain/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" .
"$cc" -O2 -ffreestanding -fno-builtin -fno-stack-protector -nostdlib -static -fno-pie \
    -Wl,-e,_start "$android_root/arm64-init.c" -o arm64-init
"$cc" -O2 -fPIE -pie -Wl,-z,max-page-size=16384 \
    "$android_root/egl-probe.c" -lEGL -lGLESv3 -o egl-probe
