package com.example.carwithin;

import android.os.SystemClock;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Erya TCP session for Zhangxue ZXMOTO 500RR dashboards.
 * Unlike the PXC displays, the phone actively connects to the meter:
 *   TCP 11113 message channel ('E','Y' framed JSON: timeSync / activate / mirrorControl)
 *   TCP 11111 video channel  (AA BB CC fn LE32 packets: fn4 negotiate, fn0 H.264, fn6 size, fn5 stop)
 * Handshake mirrors the iOS ZxMotoConnection in CarWithin 1.0.7.
 */
final class ZxMotoConnection implements AutoCloseable {
    static final int DEFAULT_VIDEO_PORT = 11111;
    static final int DEFAULT_MESSAGE_PORT = 11113;
    private static final long HANDSHAKE_TIMEOUT_MS = 10000;
    private static final long HEARTBEAT_TIMEOUT_MS = 12000;

    record MediaSize(int width, int height, int fps, int bitrate) {}

    private final P2pController.Route route;
    private final StreamProfile profile;
    private final MirrorSession.Listener listener;
    private final int videoPort;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final List<Closeable> resources = new CopyOnWriteArrayList<>();
    private volatile Socket video, message;
    private volatile boolean closed, heartbeatSeen;
    private volatile long lastHeartbeat;
    private volatile long lastHeartbeatLog;
    private volatile IOException failure;
    private long startedAt;

    ZxMotoConnection(P2pController.Route route, StreamProfile profile, MirrorSession.Listener listener) {
        this(route, profile, listener, DEFAULT_VIDEO_PORT);
    }

    ZxMotoConnection(P2pController.Route route, StreamProfile profile, MirrorSession.Listener listener, int videoPort) {
        this.route = route;
        this.profile = profile;
        this.listener = listener;
        this.videoPort = videoPort;
    }

    private <T extends Closeable> T track(T c) throws IOException {
        resources.add(c);
        if (closed) { c.close(); throw new IOException("ZXMOTO 会话已停止"); }
        return c;
    }

    /** Connects both channels and negotiates the canvas with the meter. Returns the dashboard size. */
    MediaSize start() throws IOException {
        String remote = route.remote().getHostAddress();
        startMessageChannel(remote);
        Socket socket;
        try {
            socket = track(connect(remote, videoPort, 3000));
        } catch (IOException e) {
            fail(e);
            throw new IOException("ZXMOTO 视频通道 " + remote + ":" + videoPort +
                " 连接失败，请确认手机已加入仪表 Wi-Fi 且仪表停留在手机互联页面", e);
        }
        video = socket;
        startedAt = SystemClock.elapsedRealtime();
        lastHeartbeat = startedAt;
        MediaSize negotiated = null;
        long deadline = SystemClock.elapsedRealtime() + HANDSHAKE_TIMEOUT_MS;
        while (negotiated == null && !closed && failure == null && SystemClock.elapsedRealtime() < deadline) {
            write(socket, mirrorStart());
            try {
                byte[] head = readExactly(socket, 2, 500);
                if (head[0] == 'O' && head[1] == 'K') {
                    negotiated = parseOk(readExactly(socket, 11, 2000));
                } else if (head[0] == 'T' && head[1] == 'P') {
                    readExactly(socket, 13, 2000);
                } else if ((head[0] & 255) == 0xAA && (head[1] & 255) == 0xBB) {
                    readPacket(socket);
                } else {
                    listener.log("ZXMOTO 握手忽略数据：" + hex(head));
                }
            } catch (SocketTimeoutException ignored) {
                // Retry mirror start until the deadline.
            }
        }
        check();
        if (negotiated == null) {
            IOException error = new IOException("ZXMOTO 仪表未返回画面参数，请确认仪表停留在手机互联页面");
            fail(error);
            throw error;
        }
        listener.log("ZXMOTO 仪表协商完成：" + negotiated.width() + "\u00d7" + negotiated.height() +
            "@" + negotiated.fps() + "，" + negotiated.bitrate() / 1000 + " kbps");
        sendActivate();
        startReceiveLoop(socket);
        return negotiated;
    }

    private Socket connect(String remote, int port, int timeout) throws IOException {
        Socket s = track(new Socket());
        if (route.network() != null) {
            try { route.network().bindSocket(s); } catch (IOException ignored) { }
        }
        try {
            s.bind(new InetSocketAddress(route.local(), 0));
            s.connect(new InetSocketAddress(remote, port), timeout);
            s.setTcpNoDelay(true);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            resources.remove(s);
            throw e;
        }
    }

    // ---------- Message channel (11113): 'E','Y' + BE32 jsonLen + BE32 extraLen + body ----------

    private void startMessageChannel(String remote) {
        Socket socket;
        try {
            socket = track(connect(remote, DEFAULT_MESSAGE_PORT, 2000));
        } catch (IOException e) {
            listener.log("ZXMOTO 消息通道不可用：" + e.getMessage());
            return;
        }
        message = socket;
        try {
            JSONObject data = new JSONObject();
            data.put("timeZone", String.valueOf(TimeZone.getDefault().getRawOffset() / 3600000));
            data.put("timestamp", String.valueOf(System.currentTimeMillis() / 1000));
            JSONObject body = new JSONObject();
            body.put("fun", "time");
            body.put("data", data);
            write(socket, eyFrame(body.toString()));
            listener.log("ZXMOTO 消息通道已连接 " + remote + ":" + DEFAULT_MESSAGE_PORT);
        } catch (IOException | org.json.JSONException e) {
            listener.log("ZXMOTO 时间同步发送失败：" + e.getMessage());
        }
        threads.execute(() -> messageLoop(socket));
    }

    private void messageLoop(Socket socket) {
        try {
            while (!closed) {
                byte[] head = readExactly(socket, 2, 30000);
                if ((head[0] & 255) != 0x45 || (head[1] & 255) != 0x59) {
                    listener.log("ZXMOTO 消息通道忽略 " + hex(head));
                    continue;
                }
                byte[] lengths = readExactly(socket, 8, 2000);
                int jsonLength = be32(lengths, 0), extraLength = be32(lengths, 4);
                if (jsonLength < 0 || jsonLength > 64 * 1024 || extraLength < 0 || extraLength > 64 * 1024)
                    throw new IOException("ZXMOTO 消息长度异常");
                byte[] body = readExactly(socket, jsonLength + extraLength, 3000);
                String text = new String(body, 0, jsonLength, StandardCharsets.UTF_8);
                if (text.contains("mirrorControl")) listener.log("ZXMOTO 消息 " + text);
            }
        } catch (SocketTimeoutException ignored) {
        } catch (IOException e) {
            if (!closed) listener.log("ZXMOTO 消息通道断开：" + e.getMessage());
        }
    }

    private void sendActivate() {
        Socket socket = message;
        if (socket == null) return;
        try {
            write(socket, eyFrame("{\"type\":\"1\",\"fun\":\"activate\"}"));
        } catch (IOException e) {
            listener.log("ZXMOTO 激活消息发送失败：" + e.getMessage());
        }
    }

    private static byte[] eyFrame(String json) {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[10 + payload.length];
        out[0] = 0x45; out[1] = 0x59;
        out[2] = (byte) (payload.length >>> 24); out[3] = (byte) (payload.length >>> 16);
        out[4] = (byte) (payload.length >>> 8); out[5] = (byte) payload.length;
        out[6] = 0; out[7] = 0; out[8] = 0; out[9] = 0;
        System.arraycopy(payload, 0, out, 10, payload.length);
        return out;
    }

    // ---------- Video channel (11111): AA BB CC fn 0000 LE32 ----------

    private byte[] mirrorStart() {
        int width = Math.max(64, profile.width()), height = Math.max(64, profile.height());
        ByteArrayOutputStream payload = new ByteArrayOutputStream(4);
        int s = Math.min(width, height), l = Math.max(width, height);
        payload.write(s & 255); payload.write(s >>> 8);
        payload.write(l & 255); payload.write(l >>> 8);
        return packet(4, payload.toByteArray());
    }

    void sendWidthHeight(int width, int height) throws IOException {
        check();
        ByteArrayOutputStream payload = new ByteArrayOutputStream(4);
        payload.write(width & 255); payload.write(width >>> 8);
        payload.write(height & 255); payload.write(height >>> 8);
        write(video, packet(6, payload.toByteArray()));
    }

    /** Sends one encoded access unit. Parameter sets go out as standalone packets first (iOS behaviour). */
    void sendAvc(byte[] annexB) throws IOException {
        check();
        Socket socket = video;
        if (socket == null) throw new IOException("ZXMOTO 视频通道未连接");
        int elapsed = (int) (SystemClock.elapsedRealtime() - startedAt);
        List<byte[]> units = units(annexB);
        boolean sent = false;
        ByteArrayOutputStream picture = new ByteArrayOutputStream();
        // Serialize writes so the heartbeat reader never interleaves with a partial packet.
        synchronized (this) {
            for (byte[] unit : units) {
                int type = unit.length > 4 ? unit[4] & 31 : -1;
                if (type == 7 || type == 8) {           // SPS / PPS: own packet each.
                    writeLocked(socket, packet(0, withElapsed(elapsed, unit)));
                    sent = true;
                } else if (type >= 0) {
                    picture.write(unit, 0, unit.length);
                    sent = true;
                }
            }
            byte[] accessUnit = picture.toByteArray();
            if (accessUnit.length > 0)
                writeLocked(socket, packet(0, withElapsed(elapsed, accessUnit)));
        }
        if (!sent) throw new IOException("ZXMOTO 发送帧为空");
    }

    void checkHealth() throws IOException {
        check();
        if (heartbeatSeen && SystemClock.elapsedRealtime() - lastHeartbeat > HEARTBEAT_TIMEOUT_MS)
            throw new IOException("ZXMOTO 心跳超时（" + HEARTBEAT_TIMEOUT_MS / 1000 + " 秒无响应）");
    }

    private void startReceiveLoop(Socket socket) {
        threads.execute(() -> {
            try {
                while (!closed) {
                    byte[] head = readExactly(socket, 2, 12000);
                    if (head[0] == 'O' && head[1] == 'K') {
                        readExactly(socket, 11, 2000);
                    } else if (head[0] == 'T' && head[1] == 'P') {
                        byte[] touch = readExactly(socket, 13, 2000);
                        listener.log("ZXMOTO 触摸 " + hex(touch));
                    } else if ((head[0] & 255) == 0xAA && (head[1] & 255) == 0xBB) {
                        readPacket(socket);
                    } else {
                        listener.log("ZXMOTO 忽略数据：" + hex(head));
                    }
                }
            } catch (SocketTimeoutException ignored) {
            } catch (IOException e) {
                fail(e);
            }
        });
    }

    private void readPacket(Socket socket) throws IOException {
        byte[] tail = readExactly(socket, 2, 2000);           // CC fn
        int funcCode = tail[1] & 255;
        byte[] header = readExactly(socket, 8, 2000);         // 4 pad + LE32 length
        long length = u32le(header, 4);
        if (length > 64 * 1024) throw new IOException("ZXMOTO 包过大");
        byte[] payload = length > 0 ? readExactly(socket, (int) length, 2000) : new byte[0];
        long now = SystemClock.elapsedRealtime();
        if (funcCode == 15) {                                 // Heartbeat.
            lastHeartbeat = now;
            heartbeatSeen = true;
            if (now - lastHeartbeatLog > 30000) {
                lastHeartbeatLog = now;
                String text = new String(payload, StandardCharsets.UTF_8);
                if (text.contains("ver")) listener.log("ZXMOTO 心跳正常");
            }
        } else {
            listener.log("ZXMOTO 忽略功能包 " + funcCode);
        }
    }

    // ---------- Plumbing ----------

    private void check() throws IOException {
        if (failure != null) throw failure;
        if (closed) throw new IOException("ZXMOTO 会话已停止");
    }

    private void fail(IOException error) {
        closed = true;
        if (failure == null) failure = error;
        close();
    }

    private static byte[] withElapsed(int elapsed, byte[] data) {
        byte[] out = new byte[4 + data.length];
        out[0] = (byte) elapsed; out[1] = (byte) (elapsed >>> 8);
        out[2] = (byte) (elapsed >>> 16); out[3] = (byte) (elapsed >>> 24);
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    private static byte[] packet(int funcCode, byte[] payload) {
        byte[] out = new byte[12 + payload.length];
        out[0] = (byte) 0xAA; out[1] = (byte) 0xBB; out[2] = (byte) 0xCC; out[3] = (byte) funcCode;
        out[4] = 0; out[5] = 0; out[6] = 0; out[7] = 0;
        int n = payload.length;
        out[8] = (byte) n; out[9] = (byte) (n >>> 8);
        out[10] = (byte) (n >>> 16); out[11] = (byte) (n >>> 24);
        System.arraycopy(payload, 0, out, 12, n);
        return out;
    }

    private void write(Socket socket, byte[] data) throws IOException {
        synchronized (this) { writeLocked(socket, data); }
    }

    private void writeLocked(Socket socket, byte[] data) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(data);
        out.flush();
    }

    private byte[] readExactly(Socket socket, int count, int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
        InputStream in = socket.getInputStream();
        byte[] out = new byte[count];
        int got = 0;
        while (got < count) {
            int n = in.read(out, got, count - got);
            if (n < 0) throw new IOException("ZXMOTO 连接已关闭");
            got += n;
        }
        return out;
    }

    private static List<byte[]> units(byte[] annexB) {
        List<byte[]> units = new ArrayList<>();
        int at = 0, start = -1;
        while (at < annexB.length) {
            int prefix = startLength(annexB, at);
            if (prefix > 0) {
                if (start >= 0) units.add(java.util.Arrays.copyOfRange(annexB, start, at));
                start = at;
                at += prefix;
            } else {
                at++;
            }
        }
        if (start >= 0) units.add(java.util.Arrays.copyOfRange(annexB, start, annexB.length));
        return units;
    }

    private static int startLength(byte[] b, int i) {
        if (i + 2 < b.length && b[i] == 0 && b[i + 1] == 0) {
            if (b[i + 2] == 1) return 3;
            if (i + 3 < b.length && b[i + 2] == 0 && b[i + 3] == 1) return 4;
        }
        return 0;
    }

    private static MediaSize parseOk(byte[] b) {
        if (b.length < 11) throw new IllegalStateException("ZXMOTO OK 长度不足");
        int width = ((b[4] & 255) | ((b[5] & 255) << 8));
        int height = ((b[6] & 255) | ((b[7] & 255) << 8));
        int fps = b[8] & 255;
        int kbps = (b[9] & 255) | ((b[10] & 255) << 8);
        width += width % 2;
        height += height % 2;
        int safeWidth = (width >= 240 && width <= 1920) ? width : 800;
        int safeHeight = (height >= 240 && height <= 1080) ? height : 400;
        int safeFps = (fps >= 10 && fps <= 60) ? Math.min(fps, 30) : 25;
        int safeBitrate = (kbps >= 200 && kbps <= 20000) ? kbps * 1000 : 2000000;
        return new MediaSize(safeWidth, safeHeight, safeFps, safeBitrate);
    }

    private static int be32(byte[] b, int off) {
        return ((b[off] & 255) << 24) | ((b[off + 1] & 255) << 16) | ((b[off + 2] & 255) << 8) | (b[off + 3] & 255);
    }

    private static long u32le(byte[] b, int off) {
        return ((b[off] & 255L)) | ((b[off + 1] & 255L) << 8) | ((b[off + 2] & 255L) << 16) | ((b[off + 3] & 255L) << 24);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length && i < 16; i++) sb.append(String.format("%02X", b[i]));
        return sb.toString();
    }

    @Override public void close() {
        closed = true;
        Socket v = video, m = message;
        video = null;
        message = null;
        if (v != null) {
            try { write(v, packet(5, new byte[0])); } catch (IOException ignored) { }
        }
        for (Closeable c : resources) try { c.close(); } catch (IOException ignored) { }
        threads.shutdownNow();
    }
}
