package re.keowu.kurumi.emulator;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;

/** One fixed shell operation on the reference guest's loopback HDC forward. */
final class BrowserInstaller {
    static final int PORT = 18767;
    private static final String COMMAND = "sh /system/etc/kurumi-browser.sh && echo KURUMI_READY || echo KURUMI_FAILED";
    private static final int HANDSHAKE = 1;
    private static final int EXECUTE = 1001;

    static void start(Process guest, Path session) {
        Thread task = new Thread(() -> {
            try {
                if (!guest.isAlive()) return;
                install(PORT);
                Files.write(session.resolve("browser-install.log"), "Installed\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException failure) {
                try {
                    Files.write(session.resolve("browser-install.log"), failure.toString().getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The session may already have been removed on stop.
                }
            }
        }, "kurumi-browser-install");
        task.setDaemon(true);
        task.start();
    }

    static void install(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setSoTimeout(15000);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            // SessionHandShake: banner, AUTH_NONE, session ID, key, features, client version.
            String hello = "\012\010OHOS HDC\020\000\030" + (char) ThreadLocalRandom.current().nextInt(1, 128)
                + "\042\000\052\000\062\013Ver: 3.1.0e";
            send(out, 0, HANDSHAKE, hello);
            if (!receive(in).startsWith("\012\010OHOS HDC\020\004")) {
                throw new IOException("Guest HDC did not acknowledge the session");
            }
            socket.setSoTimeout(300000);
            send(out, 1, EXECUTE, COMMAND);
            StringBuilder reply = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                reply.append(receive(in));
                if (reply.indexOf("KURUMI_READY") >= 0) return;
                if (reply.indexOf("KURUMI_FAILED") >= 0) break;
            }
            throw new IOException("Browser setup failed; check /data/local/tmp/kurumi-browser.log");
        }
    }

    // HDC v1 header and protobuf PayloadProtect for the two fixed commands.
    private static void send(DataOutputStream out, int channel, int command, String payload) throws IOException {
        byte[] data = payload.getBytes(StandardCharsets.US_ASCII);
        out.writeInt(0x48570000);
        out.writeByte(1);
        out.writeShort(command < 128 ? 8 : 9);
        out.writeInt(data.length);
        out.writeByte(8);
        out.writeByte(channel);
        out.writeByte(16);
        if (command < 128) {
            out.writeByte(command);
        } else {
            out.writeByte(0x80 | (command & 127));
            out.writeByte(command >> 7);
        }
        out.writeInt(0x18002009);
        out.write(data);
        out.flush();
    }

    private static String receive(DataInputStream in) throws IOException {
        if (in.readInt() != 0x48570000 || in.readUnsignedByte() != 1) {
            throw new IOException("Unexpected HDC header");
        }
        int header = in.readUnsignedShort();
        int length = in.readInt();
        if (header > 64 || length < 0 || length > 4096) throw new IOException("Invalid HDC packet size");
        in.readFully(new byte[header]);
        byte[] data = new byte[length];
        in.readFully(data);
        return new String(data, StandardCharsets.US_ASCII);
    }
}
