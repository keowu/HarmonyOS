package re.keowu.kurumi.emulator;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;

/**
 * Live touch for the guest: press, every move and release go to QEMU as they
 * happen over one persistent QMP connection (the app's own monitor socket),
 * instead of a whole tap or swipe replayed after the finger lifts.
 *
 * Moves are coalesced: if the guest falls behind, only the newest position
 * is sent. Press and release are never dropped or reordered.
 */
final class GuestTouch implements AutoCloseable {
    private static final int DOWN = 0, MOVE = 1, UP = 2;

    private final ArrayDeque<float[]> queue = new ArrayDeque<>();
    private float[] pendingMove;
    private final Thread thread;
    private volatile Path socketPath;
    private volatile boolean closed;

    GuestTouch() {
        thread = new Thread(this::loop, "kurumi-guest-touch");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void setSocket(Path path) {
        socketPath = path;
    }

    void down(float x, float y) { post(DOWN, x, y); }
    void move(float x, float y) { post(MOVE, x, y); }
    void up(float x, float y) { post(UP, x, y); }

    private synchronized void post(int kind, float x, float y) {
        float[] event = {kind, clamp(x), clamp(y)};
        if (kind == MOVE) {
            pendingMove = event;
        } else {
            if (pendingMove != null) {
                queue.add(pendingMove);
                pendingMove = null;
            }
            queue.add(event);
        }
        notifyAll();
    }

    private synchronized float[] next() throws InterruptedException {
        while (!closed && queue.isEmpty() && pendingMove == null) wait();
        if (closed) return null;
        float[] event = queue.poll();
        if (event == null) {
            event = pendingMove;
            pendingMove = null;
        }
        return event;
    }

    private void loop() {
        Connection connection = null;
        try {
            while (!closed) {
                float[] event = next();
                if (event == null) break;
                Path path = socketPath;
                if (path == null) {
                    android.util.Log.w("KurumiTouch", "no guest touch socket yet");
                    continue;
                }
                try {
                    if (connection == null || !connection.path.equals(path)) {
                        if (connection != null) connection.close();
                        connection = new Connection(path);
                    }
                    connection.send(event);
                } catch (IOException | org.json.JSONException failure) {
                    android.util.Log.w("KurumiTouch", "touch event not delivered: " + failure);
                    if (connection != null) connection.close();
                    connection = null;
                }
            }
        } catch (InterruptedException ignored) {
            // closing
        } finally {
            if (connection != null) connection.close();
        }
    }

    private static float clamp(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    @Override public void close() {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        thread.interrupt();
    }

    private static final class Connection {
        final Path path;
        final LocalSocket socket = new LocalSocket();
        final BufferedReader in;
        final BufferedWriter out;

        Connection(Path path) throws IOException, org.json.JSONException {
            this.path = path;
            socket.connect(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(3000);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            String greeting = in.readLine();
            if (greeting == null || !new JSONObject(greeting).has("QMP")) throw new IOException("no QMP greeting");
            request(new JSONObject().put("execute", "qmp_capabilities"));
        }

        void send(float[] event) throws IOException, org.json.JSONException {
            JSONArray events = new JSONArray();
            events.put(axis("x", event[1])).put(axis("y", event[2]));
            if (event[0] == DOWN) events.put(button(true));
            if (event[0] == UP) events.put(button(false));
            request(new JSONObject().put("execute", "input-send-event")
                .put("arguments", new JSONObject().put("events", events)));
        }

        private static JSONObject axis(String axis, float fraction) throws org.json.JSONException {
            return new JSONObject().put("type", "abs").put("data",
                new JSONObject().put("axis", axis).put("value", Math.round(fraction * 0x7fff)));
        }

        private static JSONObject button(boolean down) throws org.json.JSONException {
            return new JSONObject().put("type", "btn").put("data",
                new JSONObject().put("button", "left").put("down", down));
        }

        private void request(JSONObject request) throws IOException, org.json.JSONException {
            out.write(request.toString());
            out.newLine();
            out.flush();
            for (String line; (line = in.readLine()) != null;) {
                JSONObject response = new JSONObject(line);
                if (response.has("return")) return;
                if (response.has("error")) throw new IOException(response.getJSONObject("error").optString("desc"));
            }
            throw new IOException("QMP disconnected");
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
