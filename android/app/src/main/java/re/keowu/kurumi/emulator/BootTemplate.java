package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

final class BootTemplate {
    static final String IMAGE = "harmonyos-5.0.5-17-arm64-r1";
    private static final String[] FILES = {"initrd.img", "system.qcow2", "vendor.qcow2",
        "data-layer-3.qcow2", "guest.dtb", "sample-vcpus.sh", "arm-vcpus.sh"};

    private BootTemplate() {}

    static synchronized Path prepare(Context app, Path image, Consumer<String> progress) throws Exception {
        if (!IMAGE.equals(image.getFileName().toString()) || !Files.isDirectory(image)) {
            throw new IOException("Download HarmonyOS 5.0.5 ARM64 first");
        }
        Path root = Files.createDirectories(app.getFilesDir().toPath().resolve("reference-boot"));
        Path template = root.resolve("template-v2");
        if (Files.isRegularFile(template.resolve("apk-active"))) return template;
        progress.accept("Preparing HarmonyOS for its first boot...");
        Path temp = Files.createTempDirectory(root, ".preparing-");
        try {
            byte[] buffer = new byte[256 * 1024];
            for (String name : FILES) {
                try (InputStream in = app.getAssets().open("boot-v2/" + name);
                     OutputStream out = Files.newOutputStream(temp.resolve(name))) {
                    int size;
                    while ((size = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        out.write(buffer, 0, size);
                    }
                }
            }
            for (String disk : new String[]{"system", "vendor"}) {
                ArmUserdata.bindImage(app, image.resolve(disk), temp.resolve(disk + ".qcow2"), temp);
            }
            Files.deleteIfExists(temp.resolve("qemu-img.log"));
            Files.write(temp.resolve("apk-active"), "kurumi-reference-v2".getBytes(StandardCharsets.US_ASCII));
            Files.move(temp, template, StandardCopyOption.ATOMIC_MOVE);
            return template;
        } finally {
            if (Files.isDirectory(temp)) {
                try (var entries = Files.newDirectoryStream(temp)) {
                    for (Path entry : entries) Files.deleteIfExists(entry);
                }
                Files.deleteIfExists(temp);
            }
        }
    }
}
