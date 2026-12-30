#!/usr/bin/env bash
# Build a private debug asset from trusted local test disks. Never publish this APK.
set -euo pipefail
if [[ $# != 1 ]]; then
    echo "Usage: $0 REFERENCE_DIRECTORY" >&2
    exit 2
fi
src=$(realpath "$1")
root=$(cd "$(dirname "$0")" && pwd)
dest="$root/private-assets/boot-v2"
[[ ! -e "$dest" ]] || { echo "Reference already prepared" >&2; exit 1; }
cmp "$src/guest.dtb" "$root/app/src/main/assets/reference-1792.dtb"
mkdir -p "$root/private-assets"
tmp=$(mktemp -d "$root/.reference.XXXXXX")
trap 'rm -rf -- "$tmp"' EXIT
cp -L "$src"/{initrd.img,guest.dtb,arm-vcpus.sh,sample-vcpus.sh,system.qcow2,vendor.qcow2} "$tmp/"
for disk in system vendor; do
    qemu-img rebase -u -f qcow2 -F raw -b "$disk" "$tmp/$disk.qcow2"
done
seed=data-layer-3.qcow2
qemu-img convert -c -f qcow2 -O qcow2 "$src/$seed" "$tmp/$seed"
qemu-img compare -f qcow2 -F qcow2 "$src/$seed" "$tmp/$seed"
mv -T "$tmp" "$dest"
