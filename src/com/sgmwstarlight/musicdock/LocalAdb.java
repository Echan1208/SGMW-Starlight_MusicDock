package com.sgmwstarlight.musicdock;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Runs a shell command through the head unit's own adbd over loopback TCP. On the 2025 Starlight
 * ro.adb.secure=0 and adbd runs as root, so once wireless ADB is on (persist.adb.tcp.port, 5557 on the
 * units seen so far) an app can grant itself everything without a computer. Speaks the plain adb wire
 * protocol; no key is sent, so a unit that asks for one (AUTH) is reported as such.
 */
final class LocalAdb {
    private static final int CNXN = 0x4e584e43, OPEN = 0x4e45504f, OKAY = 0x59414b4f, CLSE = 0x45534c43,
            WRTE = 0x45545257, AUTH = 0x48545541;

    enum Outcome { OK, NOT_LISTENING, NEEDS_AUTH, FAILED }

    static final class Result {
        final Outcome outcome;
        final int port;
        final int code;
        final String out;

        Result(Outcome outcome, int port, int code, String out) {
            this.outcome = outcome;
            this.port = port;
            this.code = code;
            this.out = out;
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

    /** Runs {@code command} on the first port that answers. Must be called off the main thread. */
    static Result run(String command, int timeoutSec) {
        Result last = new Result(Outcome.NOT_LISTENING, 0, -1, "");
        for (int port : candidatePorts()) {
            Result r = runOn(port, command, timeoutSec);
            if (r.outcome != Outcome.NOT_LISTENING) {
                return r;
            }
            last = r;
        }
        return last;
    }

    private static Result runOn(int port, String command, int timeoutSec) {
        try (Socket s = new Socket()) {
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            } catch (ConnectException e) {
                return new Result(Outcome.NOT_LISTENING, port, -1, e.getMessage());
            }
            s.setSoTimeout(timeoutSec * 1000);
            OutputStream out = s.getOutputStream();
            DataInputStream in = new DataInputStream(s.getInputStream());
            send(out, CNXN, 0x01000000, 4096, "host::\0".getBytes(StandardCharsets.UTF_8));
            int[] h = new int[6];
            byte[] data = read(in, h);
            if (h[0] == AUTH) {
                return new Result(Outcome.NEEDS_AUTH, port, -1, "");
            }
            if (h[0] != CNXN) {
                return new Result(Outcome.FAILED, port, -1, "adb handshake failed");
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
                return new Result(Outcome.FAILED, port, -1, all.trim());
            }
            int code;
            try {
                code = Integer.parseInt(all.substring(at + 5).trim());
            } catch (NumberFormatException e) {
                code = -1;
            }
            return new Result(Outcome.OK, port, code, all.substring(0, at).trim());
        } catch (IOException e) {
            return new Result(Outcome.FAILED, port, -1, String.valueOf(e.getMessage()));
        }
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
