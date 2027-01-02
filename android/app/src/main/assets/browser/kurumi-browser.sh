#!/system/bin/sh
# Run as the guest shell, after Bundle Manager and the launcher are available.
PATH=/system/bin:/bin
export PATH
bundle=io.github.keowu.kurumibrowser
browser=/system/etc/KurumiBrowser.hap
marker=/data/local/tmp/kurumi-browser.sha256
work=$(mktemp -d /data/local/tmp/kurumi-browser.XXXXXX) || exit 1
trap 'rm -f "$work/Browser.hap" "$work/ArkWebCore.hap" "$work/digest"; rmdir "$work"' EXIT
exec > /data/local/tmp/kurumi-browser.log 2>&1
chmod 755 "$work" || exit 1

installed() {
    bm dump -n "$1" | grep -Fq -e "$1:" -e "\"bundleName\": \"$1\""
}

# kurumi-init extracts the guest's own module before the system starts.
if ! installed com.huawei.hmos.arkwebcore; then
    core=/system/etc/ArkWebCore.hap
    cp "$core" "$work/ArkWebCore.hap" && chmod 644 "$work/ArkWebCore.hap" &&
        bm install -p "$work/ArkWebCore.hap"
    installed com.huawei.hmos.arkwebcore || { echo "ArkWebCore unavailable"; exit 1; }
fi

sha256sum "$browser" > "$work/digest" || exit 1
read -r digest rest < "$work/digest" || exit 1
if [ -s "$marker" ] && [ "$(cat "$marker")" = "$digest" ] && installed "$bundle"; then
    echo "Kurumi Browser already installed"
    exit 0
fi

cp "$browser" "$work/Browser.hap" || exit 1
chmod 644 "$work/Browser.hap" || exit 1
result=$(bm install -r -p "$work/Browser.hap" 2>&1)
echo "$result"
case "$result" in
    *"install bundle successfully"*) ;;
    *) exit 1 ;;
esac
installed "$bundle" || exit 1
printf '%s' "$digest" > "$work/digest" && mv -f "$work/digest" "$marker"
