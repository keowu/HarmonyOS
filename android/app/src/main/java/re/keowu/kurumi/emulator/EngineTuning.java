package re.keowu.kurumi.emulator;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Engine tuning applied to every QEMU launch.
 *
 * DEFAULTS holds the validated performance settings. Debuggable builds may
 * override them per boot through files/reference-boot/engine.env, one KEY=VALUE
 * per line, so A/B runs need no reinstall. An empty value removes a setting.
 */
final class EngineTuning {
    private static final Pattern KEY = Pattern.compile("(KURUMI|TELEPORT)_[A-Z0-9_]{1,40}");
    private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_.,:=+-]{0,240}");
    private static final Pattern CPU = Pattern.compile("[a-z0-9-]{2,24}(,[a-z0-9-]{1,24}=[a-z0-9]{1,16})*");

    /**
     * Validated defaults (perf/runs in android-optimized). Keys follow the
     * override-file format; see OPTIMIZATION.md for each engine option.
     */
    static final Map<String, String> DEFAULTS = new LinkedHashMap<>();
    static {
        // idlewarp, pcinval, jmpelide, jmp2way and pcshare need the QEMU 7.2
        // engine (engine/out-7.2); the 7.1 engine ignores names it lacks.
        DEFAULTS.put("KURUMI_OPT", "stats,fasttlbi,tlbiasid,cntnolock,condwait,affinity,"
            + "idlewarp,pcinval,jmpelide,jmp2way,pcshare,kernkeep,asidjmp,kchain");
        DEFAULTS.put("KURUMI_TIMESCALE", "auto");
        // After boot the guest clock stays between 1/2 of real time (CPU saturated) and
        // real time (idle CPU); the old floor of 1/8 turned every touch into slow motion.
        DEFAULTS.put("KURUMI_TIMESCALE_MIN_HZ", "31250000");
        DEFAULTS.put("KURUMI_TIMESCALE_MAX_HZ", "62500000");
        DEFAULTS.put("KURUMI_PREVIEW_MS", "30");
        // Frames for the app at half the guest resolution (672x1386) instead of a third.
        DEFAULTS.put("KURUMI_PREVIEW_DIV", "2");
        // Guest HiLog level applied by kurumi-init (ArmRamdisk). HarmonyOS logs at "I";
        // "W" doubled the frames per second while scrolling Settings.
        DEFAULTS.put("KURUMI_GUEST_LOG_LEVEL", "W");
        // Guest services left out (ArmRamdisk.overlays). Without hiview Settings scrolled
        // at 13.3 instead of 7.3 frames per second and apps opened 25-35% sooner.
        DEFAULTS.put("KURUMI_GUEST_TRIM", "nohiview");
    }

    private EngineTuning() {}

    /**
     * TCG code cache sized to the phone. With pcshare the reference boot fills 768 MiB
     * only 3 times, so 512 MiB costs little and leaves the RAM to the guest.
     */
    private static String codeCacheMib(Context context) {
        android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
        context.getSystemService(android.app.ActivityManager.class).getMemoryInfo(memory);
        long totalMib = memory.totalMem / (1024 * 1024);
        if (totalMib >= 7 * 1024) return "512";
        if (totalMib >= 5 * 1024) return "384";
        return "256";
    }

    /** One setting after debug overrides; null when unset or removed. */
    static String setting(Context context, String key) throws IOException {
        Map<String, String> settings = new LinkedHashMap<>(DEFAULTS);
        settings.putAll(readOverrides(context));
        String value = settings.get(key);
        return value == null || value.isEmpty() ? null : value;
    }

    static void apply(Context context, List<String> command, Map<String, String> environment)
        throws IOException {
        Map<String, String> settings = new LinkedHashMap<>(DEFAULTS);
        settings.put("KURUMI_TB_MIB", codeCacheMib(context));
        settings.putAll(readOverrides(context));
        for (Map.Entry<String, String> entry : settings.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            switch (key) {
                case "KURUMI_TB_MIB":
                    if (value.isEmpty()) break;
                    int mib = bounded(value, 32, 2048, key);
                    replaceAccelOption(command, "tb-size", Integer.toString(mib));
                    break;
                case "KURUMI_SMP":
                    if (value.isEmpty()) break;
                    replaceArgument(command, "-smp", Integer.toString(bounded(value, 1, 8, key)));
                    break;
                case "KURUMI_COUNTER_HZ":
                    if (value.isEmpty()) break;
                    replaceCpuOption(command, "cntfrq",
                        Integer.toString(bounded(value, 1_000_000, 62_500_000, key)));
                    break;
                case "KURUMI_KERNEL_ARGS":
                    if (value.isEmpty()) break;
                    // Comma-separated guest kernel parameters, e.g. "norandmaps".
                    int append = indexOf(command, "-append");
                    command.set(append, command.get(append) + " " + value.replace(',', ' '));
                    break;
                case "KURUMI_GUEST_LOG_LEVEL":
                case "KURUMI_GUEST_TRIM":
                    break;      // consumed by ArmRamdisk.appendTuning()
                case "KURUMI_CPU":
                    if (value.isEmpty()) break;
                    if (!CPU.matcher(value).matches()) throw new IOException("Invalid " + key);
                    replaceCpuModel(command, value);
                    break;
                default:
                    if (value.isEmpty()) {
                        environment.remove(key);
                    } else {
                        environment.put(key, value);
                    }
            }
        }
    }

    static String describe(List<String> command, Map<String, String> environment) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i + 1 < command.size(); i++) {
            String option = command.get(i);
            if (option.equals("-accel") || option.equals("-cpu") || option.equals("-smp")
                || option.equals("-m") || option.equals("-append")) {
                text.append(option).append(' ').append(command.get(i + 1)).append('\n');
            }
        }
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (KEY.matcher(entry.getKey()).matches()) {
                text.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
        }
        return text.toString();
    }

    private static Map<String, String> readOverrides(Context context) throws IOException {
        Map<String, String> overrides = new LinkedHashMap<>();
        if ((context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return overrides;
        Path file = context.getFilesDir().toPath().resolve("reference-boot/engine.env");
        if (!Files.isRegularFile(file) || Files.size(file) > 8192) return overrides;
        for (String raw : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int split = line.indexOf('=');
            if (split <= 0) throw new IOException("Invalid engine.env line: " + line);
            String key = line.substring(0, split);
            String value = line.substring(split + 1);
            if (!KEY.matcher(key).matches() || !VALUE.matcher(value).matches()) {
                throw new IOException("Invalid engine.env entry: " + key);
            }
            overrides.put(key, value);
        }
        return overrides;
    }

    private static int bounded(String value, int minimum, int maximum, String key) throws IOException {
        try {
            int number = Integer.parseInt(value);
            if (number >= minimum && number <= maximum) return number;
        } catch (NumberFormatException ignored) {
            // Reported below.
        }
        throw new IOException("Invalid " + key + ": " + value);
    }

    private static int indexOf(List<String> command, String option) throws IOException {
        int index = command.indexOf(option);
        if (index < 0 || index + 1 >= command.size()) throw new IOException("Missing QEMU option " + option);
        return index + 1;
    }

    private static void replaceArgument(List<String> command, String option, String value) throws IOException {
        command.set(indexOf(command, option), value);
    }

    private static void replaceAccelOption(List<String> command, String name, String value) throws IOException {
        int index = indexOf(command, "-accel");
        command.set(index, withOption(command.get(index), name, value));
    }

    private static void replaceCpuOption(List<String> command, String name, String value) throws IOException {
        int index = indexOf(command, "-cpu");
        command.set(index, withOption(command.get(index), name, value));
    }

    /** Replaces the CPU model and its explicit properties, keeping the counter frequency. */
    private static void replaceCpuModel(List<String> command, String model) throws IOException {
        int index = indexOf(command, "-cpu");
        String counter = null;
        for (String part : command.get(index).split(",")) {
            if (part.startsWith("cntfrq=")) counter = part;
        }
        command.set(index, counter == null ? model : withOption(model, "cntfrq", counter.substring(7)));
    }

    private static String withOption(String options, String name, String value) {
        StringBuilder result = new StringBuilder();
        boolean replaced = false;
        for (String part : options.split(",")) {
            if (result.length() > 0) result.append(',');
            if (part.startsWith(name + "=")) {
                result.append(name).append('=').append(value);
                replaced = true;
            } else {
                result.append(part);
            }
        }
        if (!replaced) result.append(',').append(name).append('=').append(value);
        return result.toString();
    }
}
