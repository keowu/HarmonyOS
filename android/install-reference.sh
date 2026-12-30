#!/usr/bin/env bash
# Install a trusted, local v2 fixture into the debug APK. Never package guest data.
set -euo pipefail
if [[ $# != 1 ]]; then
    echo "Usage: $0 REFERENCE_DIRECTORY" >&2
    exit 2
fi
src=$(realpath "$1")
pkg=re.keowu.kurumi.emulator.enginecheck
image=files/images/harmonyos-5.0.5-17-arm64-r1
dest=files/reference-boot/template-v2
run() { adb shell -T run-as "$pkg" "$@"; }
home=$(run pwd)
[[ $home =~ ^/data/(user/[0-9]+|data)/re\.keowu\.kurumi\.emulator\.enginecheck$ ]]
files=(guest.dtb initrd.img sample-vcpus.sh arm-vcpus.sh system.qcow2 vendor.qcow2 data-layer-{0..3}.qcow2)
for file in "${files[@]}"; do
    [[ -s "$src/$file" ]] || { echo "Missing $file" >&2; exit 1; }
done
cmp "$src/guest.dtb" "$(dirname "$0")/app/src/main/assets/reference-1792.dtb"
run test ! -e "$dest" || { echo "Reference already installed" >&2; exit 1; }
check() {
    local hash
    hash=$(run sha256sum "$image/$1")
    [[ ${hash%% *} == "$2" ]] || { echo "Wrong base image: $1" >&2; exit 1; }
}
check system 3e1e5aea3d07a62c32f37a23ad827574c04b8dde6d00138082733f2e1c31613d
check vendor beea717487ad81a025ebb4604f5fed4047c0a00c6e9bd2f97b235fd105a97fd2
run mkdir -p files/reference-boot
stage=$(run mktemp -d files/reference-boot/import.XXXXXX)
[[ $stage =~ ^files/reference-boot/import\.[a-zA-Z0-9]+$ ]]
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"; run rm -rf "$stage" || true' EXIT
for file in "${files[@]}"; do
    local_file=$src/$file
    case "$file" in
        system.qcow2|vendor.qcow2)
            format=raw
            backing=$home/$image/${file%.qcow2} ;;
        data-layer-[123].qcow2)
            format=qcow2
            index=${file:11:1}
            backing=data-layer-$((index-1)).qcow2 ;;
        *) backing= ;;
    esac
    if [[ -n $backing ]]; then
        cp -- "$local_file" "$tmp/$file"
        local_file=$tmp/$file
        qemu-img rebase -u -f qcow2 -F "$format" -b "$backing" "$local_file"
    fi
    adb shell -T "run-as $pkg sh -c 'cat > $stage/$file'" < "$local_file"
    expected=$(sha256sum "$local_file")
    actual=$(run sha256sum "$stage/$file")
    [[ ${expected%% *} == "${actual%% *}" ]] || { echo "Transfer failed: $file" >&2; exit 1; }
    echo "Verified $file"
done
adb shell -T "run-as $pkg sh -c 'printf kurumi-reference-v2 > $stage/apk-active && mv -T $stage $dest'"
