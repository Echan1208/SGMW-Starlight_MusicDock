package com.sgmwstarlight.musicdock;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs a shell command through the head unit's own debugging service (adbd). On the 2025 Starlight adbd
 * asks for no key (ro.adb.secure=0) and runs as root, so an app can grant itself everything without a
 * computer. Speaks the plain adb wire protocol; a unit that does ask for a key is reported as such.
 *
 * Wireless ADB is closed when these head units leave the factory. If no port answers, this makes adbd
 * listen on a local socket for the few seconds the command takes. Deliberately not on a network port:
 * without a key, anyone on the same Wi-Fi would get root. The setting isn't persistent, so a reboot
 * clears it too, and a port that is already open is never touched.
 */
final class LocalAdb {
    private static final int CNXN = 0x4e584e43, OPEN = 0x4e45504f, OKAY = 0x59414b4f, CLSE = 0x45534c43,
            WRTE = 0x45545257, AUTH = 0x48545541;

    private static final String TAG = DockOverlayService.TAG;
    private static final String LISTEN = "service.adb.listen_addrs";
    private static final String ABSTRACT = "localabstract:";
    private static final String SOCKET = "musicdock-adb";
    /** adbd reads {@link #LISTEN} from Android 12 on. */
    private static final int MIN_SDK_LISTEN = 31;
    private static final long START_TIMEOUT_MS = 10_000;

    /** START_REFUSED: nothing was listening and the system doesn't let the app change that. */
    enum Outcome { OK, START_REFUSED, NEEDS_AUTH, FAILED }

    static final class Result {
        final Outcome outcome;
        /** "127.0.0.1:port" or the local socket's name. */
        final String via;
        final int code;
        final String out;

        Result(Outcome outcome, String via, int code, String out) {
            this.outcome = outcome;
            this.via = via;
            this.code = code;
            this.out = out;
        }
    }

    /** An open connection to adbd, over TCP or a local socket. */
    private static final class Link implements Closeable {
        final String name;
        final InputStream in;
        final OutputStream out;
        private final Closeable socket;

        Link(String name, Closeable socket, InputStream in, OutputStream out) {
            this.name = name;
            this.socket = socket;
            this.in = in;
            this.out = out;
        }

        @Override
        public void close() {
            closeQuietly(socket);
        }
    }

    private LocalAdb() {
    }

    /** Ports to try: the configured adb TCP port first, then the usual ones. */
    static Set<Integer> candidatePorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        for (String key : new String[]{"service.adb.tcp.port", "persist.adb.tcp.port"}) {
            try {
                int p = Integer.parseInt(sysProp(key).trim());
                if (p > 0 && p < 65536) {
                    ports.add(p);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        ports.add(5557);
        ports.add(5555);
        return ports;
    }

    /**
     * Runs {@code command}, first making adbd listen if nothing answers (takes about a second), and undoes
     * that before returning. Must be called off the main thread.
     */
    static synchronized Result run(String command, int timeoutSec) {
        try {
            Result r = runOnce(command, timeoutSec);
            if (r.outcome == Outcome.FAILED) {
                // Another app on the unit (e.g. StarDash) may have restarted adbd in between.
                Log.w(TAG, "adb: " + r.via + " failed (" + r.out + "), trying once more");
                SystemClock.sleep(1000);
                r = runOnce(command, timeoutSec);
            }
            return r;
        } finally {
            stopListening();
        }
    }

    private static Result runOnce(String command, int timeoutSec) {
        int timeoutMs = timeoutSec * 1000;
        Link link = connect(timeoutMs);
        if (link == null) {
            Result problem = startListening();
            if (problem != null) {
                return problem;
            }
            link = connect(timeoutMs);
        }
        if (link == null) {
            return new Result(Outcome.FAILED, SOCKET, -1, "no answer");
        }
        try (Link l = link) {
            return runOn(l, command);
        } catch (IOException e) {
            return new Result(Outcome.FAILED, link.name, -1, String.valueOf(e.getMessage()));
        }
    }

    /** Uses whatever adbd listens on already: a TCP port, or a local socket opened by us or another app. */
    private static Link connect(int timeoutMs) {
        for (int port : candidatePorts()) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                s.setSoTimeout(timeoutMs);
                return new Link("127.0.0.1:" + port, s, s.getInputStream(), s.getOutputStream());
            } catch (IOException e) {
                closeQuietly(s);
            }
        }
        for (String addr : sysProp(LISTEN).split(",")) {
            if (addr.startsWith(ABSTRACT)) {
                Link l = connectLocal(addr.substring(ABSTRACT.length()), timeoutMs);
                if (l != null) {
                    return l;
                }
            }
        }
        return null;
    }

    private static Link connectLocal(String name, int timeoutMs) {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(name));
            s.setSoTimeout(timeoutMs);
            return new Link(name, s, s.getInputStream(), s.getOutputStream());
        } catch (IOException e) {
            closeQuietly(s);
            return null;
        }
    }

    /** Makes adbd listen on our local socket. Returns null once it answers, else what went wrong. */
    private static Result startListening() {
        if (Build.VERSION.SDK_INT < MIN_SDK_LISTEN) {
            return new Result(Outcome.START_REFUSED, SOCKET, -1, "Android " + Build.VERSION.RELEASE);
        }
        long t0 = SystemClock.elapsedRealtime();
        if (!setprop(LISTEN, ABSTRACT + SOCKET) || !setprop("ctl.restart", "adbd")) {
            Log.w(TAG, "adb: the system does not let the app open it");
            return new Result(Outcome.START_REFUSED, SOCKET, -1, "setprop refused");
        }
        while (SystemClock.elapsedRealtime() - t0 < START_TIMEOUT_MS) {
            SystemClock.sleep(200);
            Link probe = connectLocal(SOCKET, 1000);
            if (probe != null) {
                probe.close();
                Log.i(TAG, "adb: local socket ready after " + (SystemClock.elapsedRealtime() - t0) + " ms");
                return null;
            }
        }
        Log.w(TAG, "adb: no answer on the local socket");
        return new Result(Outcome.START_REFUSED, SOCKET, -1, "no answer after restart");
    }

    /**
     * Undoes {@link #startListening}; does nothing if the listen setting isn't ours. Also called when the
     * app starts, in case it was killed halfway through an activation.
     */
    static synchronized void stopListening() {
        if ((ABSTRACT + SOCKET).equals(sysProp(LISTEN))) {
            boolean ok = setprop(LISTEN, "") && setprop("ctl.restart", "adbd");
            Log.i(TAG, "adb: local socket closed again: " + ok);
        }
    }

    private static boolean setprop(String key, String value) {
        Process p = null;
        try {
            p = new ProcessBuilder("setprop", key, value).redirectErrorStream(true).start();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            Log.w(TAG, "setprop " + key + " failed: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
        return false;
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }

    private static Result runOn(Link link, String command) throws IOException {
        OutputStream out = link.out;
        DataInputStream in = new DataInputStream(link.in);
        send(out, CNXN, 0x01000000, 4096, "host::\0".getBytes(StandardCharsets.UTF_8));
        int[] h = new int[6];
        byte[] data = read(in, h);
        if (h[0] == AUTH) {
            return new Result(Outcome.NEEDS_AUTH, link.name, -1, "");
        }
        if (h[0] != CNXN) {
            return new Result(Outcome.FAILED, link.name, -1, "adb handshake failed");
        }
        String full = command + " 2>&1; echo \"__RC=$?\"";
        send(out, OPEN, 1, 0, ("shell:" + full + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        int remote = 0;
        while (true) {
            data = read(in, h);
            if (h[0] == OKAY) {
                remote = h[1];
            } else if (h[0] == WRTE) {
                remote = h[1];
                text.write(data);
                send(out, OKAY, 1, remote, new byte[0]);
            } else if (h[0] == CLSE) {
                send(out, CLSE, 1, remote, new byte[0]);
                break;
            }
        }
        String all = text.toString("UTF-8");
        int at = all.lastIndexOf("__RC=");
        if (at < 0) {
            return new Result(Outcome.FAILED, link.name, -1, all.trim());
        }
        int code;
        try {
            code = Integer.parseInt(all.substring(at + 5).trim());
        } catch (NumberFormatException e) {
            code = -1;
        }
        return new Result(Outcome.OK, link.name, code, all.substring(0, at).trim());
    }

    static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Method get = c.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, "");
            return v != null ? v.toString() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static void send(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte x : data) {
            sum += x & 0xff;
        }
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd);
        b.put(data);
        out.write(b.array());
        out.flush();
    }

    private static byte[] read(DataInputStream in, int[] h) throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 6; i++) {
            h[i] = b.getInt();
        }
        int len = h[3];
        if (len < 0 || len > (1 << 20)) {
            throw new IOException("bad adb packet");
        }
        byte[] data = new byte[len];
        in.readFully(data);
        return data;
    }
}
