#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
    printf 'Usage: %s NDK_DIRECTORY WORK_DIRECTORY\n' "$0" >&2
    exit 2
fi
toolchain="$(realpath "$1")/toolchains/llvm/prebuilt/linux-x86_64"
work="$(realpath -m "$2")"
prefix="$work/prefix"
cc="$toolchain/bin/aarch64-linux-android28-clang"
[[ -x "$cc" ]] || { printf 'Android NDK ARM64 compiler not found\n' >&2; exit 1; }
mkdir -p "$work"
cd "$work"

fetch() {
    local url=$1 hash=$2 archive=${1##*/}
    if [[ ! -f "$archive" ]]; then
        curl -fL --retry 2 --output "$archive.partial" "$url"
        mv "$archive.partial" "$archive"
    fi
    printf '%s  %s\n' "$hash" "$archive" | sha256sum -c
    tar -xf "$archive"
}

fetch https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz \
    b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e
fetch https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.44/pcre2-10.44.tar.bz2 \
    d34f02e113cf7193a1ebf2770d3ac527088d485d4e047ed10e5d217c6ef5de96
fetch https://download.gnome.org/sources/glib/2.80/glib-2.80.5.tar.xz \
    9f23a9de803c695bbfde7e37d6626b18b9a83869689dd79019bf3ae66c3e6771
fetch https://www.cairographics.org/releases/pixman-0.44.2.tar.gz \
    6349061ce1a338ab6952b92194d1b0377472244208d47ff25bef86fc71973466
fetch https://codeload.github.com/frida/proxy-libintl/tar.gz/0.4 \
    13ef3eea0a3bc0df55293be368dfbcff5a8dd5f4759280f28e030d1494a5dffb
fetch https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v4.7.0/libslirp-v4.7.0.tar.gz \
    9398f0ec5a581d4e1cd6856b88ae83927e458d643788c3391a39e61b75db3d3b
mkdir -p glib-2.80.5/subprojects/proxy-libintl
cp -R proxy-libintl-0.4/. glib-2.80.5/subprojects/proxy-libintl/

build_autotools() (
    local source=$1
    shift
    mkdir -p "$work/build-$source"
    cd "$work/build-$source"
    CC="$cc" AR="$toolchain/bin/llvm-ar" RANLIB="$toolchain/bin/llvm-ranlib" \
        CFLAGS="-O2 -fPIC" "$work/$source/configure" --host=aarch64-linux-android \
        --prefix="$prefix" --libdir="$prefix/lib" --disable-shared --enable-static "$@"
    make -j"${KURUMI_BUILD_JOBS:-4}"
    make install
)
build_autotools libffi-3.4.6 --disable-docs
build_autotools pcre2-10.44 --disable-pcre2grep --disable-tests

cross="$work/android-arm64.ini"
printf "%s\n" \
    '[binaries]' "c = '$cc'" "ar = '$toolchain/bin/llvm-ar'" "strip = '$toolchain/bin/llvm-strip'" \
    "pkg-config = 'pkg-config'" '[properties]' "pkg_config_libdir = '$prefix/lib/pkgconfig'" \
    'needs_exe_wrapper = true' '[host_machine]' "system = 'android'" "cpu_family = 'aarch64'" \
    "cpu = 'aarch64'" "endian = 'little'" > "$cross"

build_meson() {
    local source=$1
    shift
    meson setup --cross-file "$cross" --prefix "$prefix" --libdir lib --default-library static \
        --wrap-mode nodownload "$work/build-$source" "$work/$source" "$@"
    meson compile -C "$work/build-$source" -j "${KURUMI_BUILD_JOBS:-4}"
    meson install -C "$work/build-$source"
}

build_meson glib-2.80.5 -Dtests=false -Dnls=disabled -Dlibmount=disabled -Dselinux=disabled \
    -Dintrospection=disabled -Dlibelf=disabled
build_meson pixman-0.44.2 -Dtests=disabled -Ddemos=disabled
build_meson libslirp-v4.7.0
printf 'Android ARM64 dependencies installed in %s\n' "$prefix"
