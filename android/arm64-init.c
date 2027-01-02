#include <asm/unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/loop.h>
#include <sys/mount.h>

static long call(long number, long a, long b, long c, long d, long e)
{
    register long x8 __asm__("x8") = number;
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4)
                     : "memory", "cc");
    return x0;
}

static void report(const char *message)
{
    long length = 0;
    while (message[length]) {
        length++;
    }
    call(__NR_write, 2, (long)message, length, 0, 0);
}

static void require(long result, const char *operation)
{
    if (result < 0) {
        char digits[24];
        char *text = digits + sizeof(digits) - 1;
        unsigned long error = -result;

        *text = '\0';
        do {
            *--text = '0' + error % 10;
            error /= 10;
        } while (error);
        report("[kurumi-arm64] Failed: ");
        report(operation);
        report(" (errno ");
        report(text);
        report(")");
        report("\n");
        call(__NR_exit_group, 1, 0, 0, 0, 0);
        __builtin_unreachable();
    }
}

static void mount_volume(const char *source, const char *target, const char *type,
                         unsigned long flags, const char *options)
{
    require(call(__NR_mount, (long)source, (long)target, (long)type, flags,
                 (long)options), target);
}

static void prepare_storage_directory(const char *path)
{
    long result = call(__NR_mkdirat, AT_FDCWD, (long)path, 0711, 0, 0);
    if (result == -EEXIST) {
        long fd = call(__NR_openat, AT_FDCWD, (long)path,
                       O_RDONLY | O_DIRECTORY | O_NOFOLLOW, 0, 0);
        require(fd, path);
        require(call(__NR_close, fd, 0, 0, 0, 0), path);
        return;
    }
    require(result, path);
    require(call(__NR_fchownat, AT_FDCWD, (long)path, 1000, 1000,
                 AT_SYMLINK_NOFOLLOW), path);
}

/*
 * Optional guest tuning requested by the app through files it adds to the
 * initramfs. /kurumi-hilog-level holds one letter (D, I, W, E or F): the
 * default HiLog level of the guest. HarmonyOS ships "I", and in emulation
 * every process formatting and sending its info logs to hilogd costs a large
 * share of the CPU. The system image stays untouched: a copy of hilog.para
 * with the new level (same size, same SELinux label) is bind-mounted over the
 * original. Any failure leaves the original in place.
 */
static long read_small(const char *path, char *buf, long size)
{
    long fd = call(__NR_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0, 0);
    long total = 0;

    if (fd < 0) {
        return fd;
    }
    while (total < size) {
        long n = call(__NR_read, fd, (long)(buf + total), size - total, 0, 0);
        if (n <= 0) {
            break;
        }
        total += n;
    }
    call(__NR_close, fd, 0, 0, 0, 0);
    return total;
}

static void tune_hilog_level(void)
{
    static const char key[] = "hilog.loggable.global=";
    static const char target[] = "/newroot/system/etc/param/hilog.para";
    static const char copy[] = "/kurumi-hilog.para";
    static char text[16384];
    char level[2], label[256];
    long size, fd, labelled, written;

    if (read_small("/kurumi-hilog-level", level, 1) != 1) {
        return;
    }
    if (level[0] != 'D' && level[0] != 'I' && level[0] != 'W' && level[0] != 'E' && level[0] != 'F') {
        return;
    }
    size = read_small(target, text, sizeof(text));
    if (size <= 0 || size == (long)sizeof(text)) {
        return;
    }
    for (long i = 0; i + (long)sizeof(key) <= size; i++) {
        long k = 0;
        while (k < (long)sizeof(key) - 1 && text[i + k] == key[k]) {
            k++;
        }
        if (k == (long)sizeof(key) - 1) {
            if (text[i + k] == level[0]) {
                return;
            }
            text[i + k] = level[0];
            labelled = call(__NR_getxattr, (long)target, (long)"security.selinux",
                            (long)label, sizeof(label), 0);
            fd = call(__NR_openat, AT_FDCWD, (long)copy,
                      O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644, 0);
            if (fd < 0) {
                return;
            }
            written = call(__NR_write, fd, (long)text, size, 0, 0);
            call(__NR_close, fd, 0, 0, 0, 0);
            if (written != size) {
                return;
            }
            if (labelled > 0) {
                call(__NR_setxattr, (long)copy, (long)"security.selinux", (long)label, labelled, 0);
            }
            if (call(__NR_mount, (long)copy, (long)target, 0, MS_BIND, 0) == 0) {
                report("[kurumi-arm64] Guest log level set\n");
            }
            return;
        }
    }
}

/*
 * Whole-file replacements requested by the app. Line i of
 * /kurumi-overlay.list is an absolute guest path; /kurumi-ov<i> is put over
 * it with a bind mount, after taking the SELinux label of the original. A
 * path that is missing in the image, or anything malformed, is skipped.
 */
static void apply_overlays(void)
{
    static char list[4096];
    long size = read_small("/kurumi-overlay.list", list, sizeof(list) - 1);
    long start = 0;
    int index = 0;

    if (size <= 0 || size == (long)sizeof(list) - 1) {
        return;
    }
    list[size] = '\n';
    for (long end = 0; end <= size && index < 32; end++) {
        static char source[16], target[272], label[256];
        static const char prefix[] = "/newroot", name[] = "/kurumi-ov";
        long length = end - start, labelled, bad = 0, n = 0;
        const char *path = list + start;

        if (list[end] != '\n') {
            continue;
        }
        start = end + 1;
        if (length <= 1 || length > 255 || path[0] != '/') {
            index++;
            continue;
        }
        for (long i = 0; i < (long)sizeof(prefix) - 1; i++) {
            target[i] = prefix[i];
        }
        for (long i = 0; i < length; i++) {
            if (path[i] == '\0' || (path[i] == '.' && path[i - 1] == '/')) {
                bad = 1;
            }
            target[sizeof(prefix) - 1 + i] = path[i];
        }
        target[sizeof(prefix) - 1 + length] = '\0';
        for (long i = 0; i < (long)sizeof(name) - 1; i++) {
            source[n++] = name[i];
        }
        if (index >= 10) {
            source[n++] = '0' + index / 10;
        }
        source[n++] = '0' + index % 10;
        source[n] = '\0';
        index++;
        if (bad) {
            continue;
        }
        labelled = call(__NR_getxattr, (long)target, (long)"security.selinux",
                        (long)label, sizeof(label), 0);
        if (labelled <= 0) {
            continue;
        }
        if (call(__NR_setxattr, (long)source, (long)"security.selinux", (long)label,
                 labelled, 0) != 0) {
            continue;
        }
        if (call(__NR_mount, (long)source, (long)target, 0, MS_BIND, 0) == 0) {
            report("[kurumi-arm64] Overlay ");
            report(target + sizeof("/newroot") - 1);
            report("\n");
        }
    }
}

/* Only publish complete files with the label of an existing file of the same kind. */
static int stage_file(const char *source, const char *target, const char *reference)
{
    static const char tmp[] = "/newroot/system/etc/.kurumi-stage.tmp";
    int installed = 0;
    static unsigned char buf[65536];
    char label[256];
    long len = call(__NR_getxattr, (long)reference, (long)"security.selinux",
                    (long)label, sizeof(label), 0);
    if (len <= 0) return 0;
    long in = call(__NR_openat, AT_FDCWD, (long)source, O_RDONLY | O_NOFOLLOW, 0, 0);
    if (in < 0) return 0;
    long out = call(__NR_openat, AT_FDCWD, (long)tmp, O_CREAT | O_EXCL | O_WRONLY, 0644, 0);
    if (out >= 0) {
        long total = 0, n;
        while ((n = call(__NR_read, in, (long)buf, sizeof(buf), 0, 0)) > 0) {
            if (call(__NR_write, out, (long)buf, n, 0, 0) != n) break;
            total += n;
        }
        long closed = call(__NR_close, out, 0, 0, 0, 0);
        if (n == 0 && total > 0 && closed == 0 &&
            call(__NR_setxattr, (long)tmp, (long)"security.selinux", (long)label, len, 0) == 0 &&
            call(__NR_renameat, AT_FDCWD, (long)tmp, AT_FDCWD, (long)target, 0) == 0) {
            installed = 1;
            report("[kurumi-arm64] Installed ");
            report(target);
            report("\n");
        } else {
            call(__NR_unlinkat, AT_FDCWD, (long)tmp, 0, 0, 0);
            report("[kurumi-arm64] Skipping incomplete guest file\n");
        }
    }
    call(__NR_close, in, 0, 0, 0, 0);
    return installed;
}

/* The loop backing file becomes inaccessible after switching roots. Copy
 * the HAP to the disposable system disk while the module is still readable. */
static void stage_arkweb(void)
{
    static const char module[] = "/newroot/system/module_update/ArkWebCore/module.img";
    static const char target[] = "/kurumi-arkweb";
    static const char device[] = "/dev/loop0";
    long image = call(__NR_openat, AT_FDCWD, (long)module, O_RDONLY | O_NOFOLLOW, 0, 0);
    if (image < 0) return;
    long loop = call(__NR_openat, AT_FDCWD, (long)device, O_RDONLY, 0, 0);
    if (loop >= 0) {
        if (call(__NR_mkdirat, AT_FDCWD, (long)target, 0755, 0, 0) == 0 &&
            call(__NR_ioctl, loop, LOOP_SET_FD, image, 0, 0) == 0) {
            if (call(__NR_mount, (long)device, (long)target, (long)"ext4",
                     MS_RDONLY | MS_NOSUID | MS_NODEV | MS_NOEXEC, (long)"noload") < 0) {
                report("[kurumi-arm64] ArkWeb module mount unavailable\n");
            } else {
                stage_file("/kurumi-arkweb/app/com.huawei.hmos.arkwebcore/ArkWebCore.hap",
                           "/newroot/system/etc/ArkWebCore.hap",
                           "/newroot/system/etc/wallpaperdefault.jpeg");
                call(__NR_umount2, (long)target, 0, 0, 0, 0);
            }
            call(__NR_ioctl, loop, LOOP_CLR_FD, 0, 0, 0);
        }
        call(__NR_close, loop, 0, 0, 0, 0);
    }
    call(__NR_close, image, 0, 0, 0, 0);
}

static void stage_browser(void)
{
    static const char label[] = "/newroot/system/etc/wallpaperdefault.jpeg";
    if (stage_file("/KurumiBrowser.hap", "/newroot/system/etc/KurumiBrowser.hap", label) &&
        stage_file("/kurumi-browser.sh", "/newroot/system/etc/kurumi-browser.sh", label)) {
        stage_arkweb();
    }
}

__attribute__((noreturn)) void _start(void)
{
    char *argv[] = {"/system/bin/init", 0};
    char *env[] = {"PATH=/system/bin:/bin:/vendor/bin", 0};

    report("[kurumi-arm64] Mounting guest volumes with separate userdata\n");
    mount_volume("devtmpfs", "/dev", "devtmpfs", 0, 0);
    require(call(__NR_mkdirat, AT_FDCWD, (long)"/newroot", 0755, 0, 0), "mkdir /newroot");
    if (call(__NR_faccessat, AT_FDCWD, (long)"/kurumi-home.jpeg", 0, 0, 0) == 0 &&
        call(__NR_mount, (long)"/dev/vda", (long)"/newroot", (long)"ext4", 0, 0) == 0) {
        static const char home[] = "/newroot/system/etc/wallpaperdefault.jpeg";
        static const char lock[] = "/newroot/system/etc/wallpaperlockdefault.jpeg";
        stage_file("/kurumi-home.jpeg", home, home);
        stage_file("/kurumi-lock.jpeg", lock, lock);
        stage_browser();
        mount_volume(0, "/newroot", 0, MS_REMOUNT | MS_RDONLY, 0);
    } else {
        mount_volume("/dev/vda", "/newroot", "ext4", MS_RDONLY, "noload");
    }
    mount_volume("/dev/vdb", "/newroot/vendor", "ext4", MS_RDONLY, "noload");
    mount_volume("/dev/vdc", "/newroot/sys_prod", "ext4", MS_RDONLY, "noload");
    mount_volume("/dev/vdd", "/newroot/data", "ext4",
                 MS_NOSUID | MS_NODEV | MS_NOATIME,
                 "user_xattr,acl,barrier=1,data=ordered,noauto_da_alloc");
    prepare_storage_directory("/newroot/data/storage");
    prepare_storage_directory("/newroot/data/storage/el1");
    prepare_storage_directory("/newroot/data/storage/el2");
    prepare_storage_directory("/newroot/data/storage/el1/bundle");
    prepare_storage_directory("/newroot/data/storage/el2/base");
    prepare_storage_directory("/newroot/data/storage/el2/database");
    tune_hilog_level();
    apply_overlays();
    /* Switch the mount tree, not just PID 1's lookup root. */
    mount_volume(0, "/", 0, MS_REC | MS_PRIVATE, 0);
    require(call(__NR_chdir, (long)"/newroot", 0, 0, 0, 0), "chdir /newroot");
    mount_volume(".", "/", 0, MS_MOVE, 0);
    /* The original init sets up and labels /dev, /proc and /sys itself. */
    require(call(__NR_chroot, (long)".", 0, 0, 0, 0), "chroot");
    require(call(__NR_chdir, (long)"/", 0, 0, 0, 0), "chdir /");
    report("[kurumi-arm64] Starting system init\n");
    require(call(__NR_execve, (long)argv[0], (long)argv, (long)env, 0, 0), argv[0]);
    __builtin_unreachable();
}
