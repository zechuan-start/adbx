package adbx;

import android.app.UiAutomation;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Socket side: the accept thread checks the peer and hands the connection to the request thread
 * (the entry thread), or answers busy. One request per connection, no queue.
 */
final class Server {
    static final String SOCKET_NAME = "adbx";
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;
    private static final int READ_TIMEOUT_MS = 10_000;
    private static final int MAX_REQUEST_BYTES = 1 << 20;

    private final UiAutomation automation;
    private final Commands commands;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final BlockingQueue<LocalSocket> handoff = new LinkedBlockingQueue<>();
    private volatile boolean closing;
    /** Set by the accept thread; the request thread exits, so only one thread ever releases. */
    private volatile boolean acceptFailed;
    private LocalServerSocket listener;
    /** elapsedRealtime, which keeps counting in deep sleep: a sleeping phone still times out. */
    private long lastActivity;

    Server(UiAutomation automation, Commands commands) {
        this.automation = automation;
        this.commands = commands;
    }

    /** Never returns: the process exits on shutdown or idle timeout. */
    void run() throws IOException, InterruptedException, JSONException {
        listener = new LocalServerSocket(SOCKET_NAME);
        Thread acceptor = new Thread(this::acceptLoop, "adbx-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        Log.i(Main.TAG, "ready, prefix=" + commands.refs.prefix + " idle=" + commands.idleSeconds() + "s");
        lastActivity = SystemClock.elapsedRealtime();
        while (true) {
            LocalSocket socket = handoff.poll(1, TimeUnit.SECONDS);
            if (acceptFailed) {
                if (socket != null) {
                    closeQuietly(socket);
                }
                exit(1);
            }
            if (socket == null) {
                exitIfIdle();
                continue;
            }
            try {
                serve(socket);
            } finally {
                closeQuietly(socket);
                lastActivity = SystemClock.elapsedRealtime();
                busy.set(false);
            }
        }
    }

    private void acceptLoop() {
        while (!closing) {
            LocalSocket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                if (closing) {
                    return;
                }
                Log.e(Main.TAG, "accept failed, exiting", e);
                acceptFailed = true;
                return;
            }
            if (closing) {
                // Accepted while shutting down: no one will serve it.
                closeQuietly(socket);
                return;
            }
            if (!allowed(socket)) {
                closeQuietly(socket);
                continue;
            }
            if (!busy.compareAndSet(false, true)) {
                try {
                    write(socket, Commands.error("busy", "another request is in progress", null));
                } catch (IOException | JSONException e) {
                    Log.w(Main.TAG, "busy reply failed: " + e);
                }
                closeQuietly(socket);
                continue;
            }
            handoff.add(socket);
        }
    }

    /** Only shell and root may drive the device: any app can connect to an abstract socket. */
    private static boolean allowed(LocalSocket socket) {
        int uid;
        try {
            uid = socket.getPeerCredentials().getUid();
        } catch (IOException e) {
            Log.w(Main.TAG, "rejected connection: no peer credentials: " + e);
            return false;
        }
        if (uid != SHELL_UID && uid != ROOT_UID) {
            Log.w(Main.TAG, "rejected connection from uid " + uid);
            return false;
        }
        return true;
    }

    private void serve(LocalSocket socket) throws JSONException {
        JSONObject req;
        try {
            socket.setSoTimeout(READ_TIMEOUT_MS);
            String line = readLine(socket.getInputStream());
            req = new JSONObject(line);
        } catch (IOException e) {
            Log.w(Main.TAG, "read request failed: " + e);
            return;
        } catch (JSONException | IllegalArgumentException e) {
            reply(socket, Commands.error("bad_request", "invalid request: " + e.getMessage(), null));
            return;
        }
        if ("shutdown".equals(req.optString("cmd"))) {
            shutdown(socket);
            return;
        }
        Commands.Reply resp;
        try {
            resp = commands.handle(req);
        } catch (JSONException e) {
            Log.e(Main.TAG, "building response failed", e);
            resp = new Commands.Reply(Commands.error("internal", "building response failed: " + e.getMessage(), null), null);
        }
        if (reply(socket, resp.json) && resp.onDelivered != null) {
            resp.onDelivered.run();
        }
    }

    private void shutdown(LocalSocket socket) throws JSONException {
        Log.i(Main.TAG, "shutdown requested");
        String failure = release();
        JSONObject json = failure == null ? new JSONObject().put("ok", true)
                : Commands.error("internal", "disconnect failed: " + failure, null);
        reply(socket, json);
        closeQuietly(socket);
        System.exit(failure == null ? 0 : 1);
    }

    private void exitIfIdle() {
        int idle = commands.idleSeconds();
        if (idle <= 0 || SystemClock.elapsedRealtime() - lastActivity < idle * 1000L) {
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        Log.i(Main.TAG, "idle for " + idle + "s, exiting");
        exit(0);
    }

    private void exit(int status) {
        String failure = release();
        System.exit(failure == null ? status : 1);
    }

    /** Stop accepting, then release UiAutomation. Returns the failure, or null. */
    private String release() {
        closing = true;
        closeQuietly(listener);
        try {
            Hidden.disconnect(automation);
            Log.i(Main.TAG, "UiAutomation disconnected");
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.e(Main.TAG, "disconnect failed", e);
            return e.toString();
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new IOException("connection closed before a full request line");
            }
            if (b == '\n') {
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            if (buf.size() >= MAX_REQUEST_BYTES) {
                throw new IllegalArgumentException("request line too long");
            }
            buf.write(b);
        }
    }

    /** True when the whole response was written. */
    private static boolean reply(LocalSocket socket, JSONObject json) {
        try {
            write(socket, json);
            return true;
        } catch (IOException e) {
            Log.w(Main.TAG, "write response failed: " + e);
            return false;
        }
    }

    private static void write(LocalSocket socket, JSONObject json) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write((json.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            Log.w(Main.TAG, "close failed: " + e);
        }
    }
}
