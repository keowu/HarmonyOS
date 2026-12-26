#include <asm/unistd.h>
#include <errno.h>
#include <fcntl.h>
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

__attribute__((noreturn)) void _start(void)
{
    char *argv[] = {"/system/bin/init", 0};
    char *env[] = {"PATH=/system/bin:/bin:/vendor/bin", 0};

    report("[kurumi-arm64] Mounting guest volumes with separate userdata\n");
    mount_volume("devtmpfs", "/dev", "devtmpfs", 0, 0);
    require(call(__NR_mkdirat, AT_FDCWD, (long)"/newroot", 0755, 0, 0), "mkdir /newroot");
    mount_volume("/dev/vda", "/newroot", "ext4", MS_RDONLY, "noload");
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
