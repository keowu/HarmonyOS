package re.keowu.kurumi.emulator;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class ImageDownload {
    private static final String[] KEYS = {
        "kernel", "source_ramdisk", "system", "vendor", "sys_prod", "userdata"
    };

    static Path destination(Path directory, JSONObject image) throws Exception {
        String id = image.getString("id");
        if (!id.matches("[a-z0-9][a-z0-9.-]*")) throw new IOException("Invalid image ID");
        return directory.resolve(id + "-r" + image.getInt("revision"));
    }

    static void install(Path directory, JSONObject image, Consumer<String> progress) throws Exception {
        Path installed = destination(directory, image);
        if (Files.isDirectory(installed)) return;
        JSONObject archive = image.getJSONObject("package");
        long unpacked = archive.getLong("unpacked_size");
        long compressed = archive.getLong("size");
        Files.createDirectories(directory);
        if (unpacked <= 0 || compressed <= 0 ||
            directory.toFile().getUsableSpace() < Math.addExact(unpacked, compressed)) {
            throw new IOException("Not enough free space for the image");
        }
        Path staging = Files.createTempDirectory(directory, ".download-");
        try {
            Path zip = staging.resolve("image.zip");
            download(image.getJSONArray("parts"), archive, zip, progress);
            Path prepared = Files.createDirectory(staging.resolve("verified"));
            extract(zip, image.getJSONObject("layout"), prepared, unpacked, progress);
            checkpoint();
            Files.move(prepared, installed, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try (Stream<Path> entries = Files.walk(staging)) {
                for (Path path : (Iterable<Path>) entries.sorted(Comparator.reverseOrder())::iterator) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void download(JSONArray parts, JSONObject archive, Path zip,
                                 Consumer<String> progress) throws Exception {
        ArrayList<JSONObject> ordered = new ArrayList<>();
        for (int i = 0; i < parts.length(); i++) ordered.add(parts.getJSONObject(i));
        ordered.sort(Comparator.comparingInt(part -> part.optInt("order")));
        long total = 0;
        long expected = archive.getLong("size");
        MessageDigest fullHash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[256 * 1024];
        try (OutputStream output = Files.newOutputStream(zip)) {
            for (int i = 0; i < ordered.size(); i++) {
                JSONObject part = ordered.get(i);
                long size = part.getLong("size");
                if (part.getInt("order") != i + 1 || size <= 0 || size > expected - total) {
                    throw new IOException("Invalid image part metadata");
                }
                checkpoint();
                URL url = new URL(part.getString("url"));
                if (!"https".equals(url.getProtocol()) || !"github.com".equals(url.getHost())) {
                    throw new IOException("Expected a GitHub release URL");
                }
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(15000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                long received = 0;
                int lastPercent = -1;
                try {
                    int status = connection.getResponseCode();
                    if (status != 200) throw new IOException("GitHub returned HTTP " + status);
                    try (InputStream input = connection.getInputStream()) {
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            checkpoint();
                            received += count;
                            if (received > size) throw new IOException("Image part exceeds its expected size");
                            output.write(buffer, 0, count);
                            hash.update(buffer, 0, count);
                            fullHash.update(buffer, 0, count);
                            int percent = (int) ((total + received) * 100 / expected);
                            if (percent != lastPercent) progress.accept("Downloading: " + percent + "%");
                            lastPercent = percent;
                        }
                    }
                } finally {
                    connection.disconnect();
                }
                if (received != size || !matches(hash, part.getString("sha256"))) {
                    throw new IOException("Image part " + (i + 1) + " failed verification");
                }
                total += size;
            }
        }
        if (total != expected || !matches(fullHash, archive.getString("sha256"))) {
            throw new IOException("Image archive failed verification");
        }
    }

    private static void extract(Path archive, JSONObject layout, Path prepared, long maximum,
                                Consumer<String> progress) throws Exception {
        Map<String, String> required = new HashMap<>();
        for (String key : KEYS) required.put(layout.getString(key), key);
        if (required.size() != KEYS.length) throw new IOException("Invalid image layout");
        Set<String> extracted = new HashSet<>();
        long written = 0;
        byte[] buffer = new byte[256 * 1024];
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String key = required.get(entry.getName());
                if (key == null) continue;
                if (!extracted.add(key) || entry.isDirectory() || entry.getSize() <= 0 ||
                    entry.getSize() > maximum - written) {
                    throw new IOException("Invalid image entry: " + key);
                }
                progress.accept("Extracting: " + key);
                long size = 0;
                try (InputStream input = zip.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(prepared.resolve(key))) {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        checkpoint();
                        size += count;
                        if (size > entry.getSize()) throw new IOException("Oversized image entry: " + key);
                        output.write(buffer, 0, count);
                    }
                }
                if (size != entry.getSize()) throw new IOException("Incomplete image entry: " + key);
                written += size;
            }
        }
        if (extracted.size() != KEYS.length) throw new IOException("Image archive is missing required files");
    }

    private static boolean matches(MessageDigest hash, String expected) {
        StringBuilder hex = new StringBuilder(64);
        for (byte value : hash.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString().equalsIgnoreCase(expected);
    }

    private static void checkpoint() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
