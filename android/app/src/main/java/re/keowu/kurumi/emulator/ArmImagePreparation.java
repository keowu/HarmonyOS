package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

final class ArmImagePreparation {
    static Path prepare(Context context, Path image) throws Exception {
        for (String name : new String[]{"kernel", "source_ramdisk", "system", "vendor", "sys_prod", "userdata"}) {
            if (!Files.isRegularFile(image.resolve(name)) || Files.size(image.resolve(name)) == 0) {
                throw new IOException("Missing image file: " + name);
            }
        }
        Path instances = Files.createDirectories(context.getFilesDir().toPath().resolve("instances"));
        Path prepared = instances.resolve(image.getFileName());
        Path staging = Files.createTempDirectory(instances, ".prepare-");
        try {
            if (Files.isDirectory(prepared)) {
                if (!Files.isRegularFile(prepared.resolve("ramdisk.img"))
                    || !Files.isRegularFile(prepared.resolve("userdata.qcow2"))) {
                    throw new IOException("Existing instance files are incomplete");
                }
                ArmUserdata.validate(context, image.resolve("userdata"), prepared.resolve("userdata.qcow2"), staging);
                return prepared;
            }
            ArmRamdisk.prepare(context, image.resolve("source_ramdisk"), staging.resolve("ramdisk.img"));
            ArmUserdata.prepare(context, image.resolve("userdata"), staging, staging);
            Files.deleteIfExists(staging.resolve("qemu-img.log"));
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            Files.move(staging, prepared, StandardCopyOption.ATOMIC_MOVE);
            return prepared;
        } finally {
            if (Files.isDirectory(staging)) {
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(staging)) {
                    for (Path entry : entries) Files.deleteIfExists(entry);
                }
                Files.deleteIfExists(staging);
            }
        }
    }
}
