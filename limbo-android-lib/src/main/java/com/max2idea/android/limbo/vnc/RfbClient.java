package com.max2idea.android.limbo.vnc;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Minimal RFB 3.8 client for the loopback QEMU VNC server.
 * Supports security types None/VNC-Auth and encodings Raw, CopyRect, Hextile,
 * plus the DesktopSize pseudo encoding. All callbacks run on the reader thread.
 */
public class RfbClient implements Runnable {

    public interface Listener {
        void onConnected(int width, int height);

        void onFrame(int[] pixels, int width, int height);

        void onDisconnected(String reason);
    }

    private static final int ENC_RAW = 0;
    private static final int ENC_COPYRECT = 1;
    private static final int ENC_HEXTILE = 5;
    private static final int ENC_DESKTOP_SIZE = -223;

    private final String host;
    private final int port;
    private final String password;
    private final Listener listener;

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private volatile boolean running;

    private int fbWidth;
    private int fbHeight;
    private int[] fb;
    private byte[] rawBuf = new byte[0];
    private final Object writeLock = new Object();

    public RfbClient(String host, int port, String password, Listener listener) {
        this.host = host;
        this.port = port;
        this.password = password;
        this.listener = listener;
    }

    public void start() {
        running = true;
        Thread thread = new Thread(this, "rfb-client");
        thread.setDaemon(true);
        thread.start();
    }

    public void close() {
        running = false;
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
    }

    @Override
    public void run() {
        String reason = "连接已断开";
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 4000);
            socket.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
            out = socket.getOutputStream();
            handshake();
            reason = "虚拟机已停止或连接断开";
            loop();
        } catch (Exception e) {
            if (running && e.getMessage() != null) {
                reason = e.getMessage();
            }
        } finally {
            close();
            listener.onDisconnected(reason);
        }
    }

    private void handshake() throws IOException {
        byte[] version = new byte[12];
        in.readFully(version);
        out.write("RFB 003.008\n".getBytes("US-ASCII"));
        out.flush();

        int count = in.readUnsignedByte();
        if (count == 0) {
            throw new IOException("VNC 拒绝连接: " + readReason());
        }
        boolean hasNone = false;
        boolean hasVncAuth = false;
        for (int i = 0; i < count; i++) {
            int type = in.readUnsignedByte();
            if (type == 1) {
                hasNone = true;
            } else if (type == 2) {
                hasVncAuth = true;
            }
        }
        int chosen;
        if (hasNone) {
            chosen = 1;
        } else if (hasVncAuth) {
            chosen = 2;
        } else {
            throw new IOException("不支持的 VNC 认证方式");
        }
        out.write(chosen);
        out.flush();
        if (chosen == 2) {
            doVncAuth();
        }

        if (in.readInt() != 0) {
            throw new IOException("VNC 认证失败: " + readReason());
        }

        out.write(1);
        out.flush();

        fbWidth = in.readUnsignedShort();
        fbHeight = in.readUnsignedShort();
        skipFully(16);
        int nameLength = in.readInt();
        if (nameLength > 0) {
            skipFully(nameLength);
        }
        if (fbWidth <= 0 || fbHeight <= 0) {
            throw new IOException("无效的分辨率");
        }
        fb = new int[fbWidth * fbHeight];

        sendSetPixelFormat();
        sendSetEncodings();
        listener.onConnected(fbWidth, fbHeight);
        sendFbUpdate(false);
    }

    private void doVncAuth() throws IOException {
        byte[] challenge = new byte[16];
        in.readFully(challenge);
        byte[] key = new byte[8];
        byte[] pw = (password == null ? "" : password).getBytes("ISO-8859-1");
        for (int i = 0; i < 8; i++) {
            key[i] = i < pw.length ? pw[i] : 0;
        }
        for (int i = 0; i < 8; i++) {
            key[i] = reverseBits(key[i]);
        }
        try {
            Cipher cipher = Cipher.getInstance("DES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
            out.write(cipher.doFinal(challenge));
            out.flush();
        } catch (Exception e) {
            throw new IOException("VNC 密码加密失败", e);
        }
    }

    private static byte reverseBits(byte value) {
        int v = value & 0xFF;
        int r = 0;
        for (int i = 0; i < 8; i++) {
            r = (r << 1) | (v & 1);
            v >>= 1;
        }
        return (byte) r;
    }

    private String readReason() throws IOException {
        int length = in.readInt();
        if (length < 0 || length > (1 << 20)) {
            return "";
        }
        byte[] data = new byte[length];
        in.readFully(data);
        return new String(data, "UTF-8");
    }

    private void loop() throws IOException {
        while (running) {
            int type = in.readUnsignedByte();
            switch (type) {
                case 0:
                    readFramebufferUpdate();
                    break;
                case 1:
                    skipFully(3);
                    skipFully(in.readUnsignedShort() * 6);
                    break;
                case 2:
                    break;
                case 3:
                    skipFully(3);
                    int length = in.readInt();
                    if (length < 0 || length > (1 << 24)) {
                        throw new IOException("CutText 长度异常");
                    }
                    skipFully(length);
                    break;
                default:
                    throw new IOException("未知的 RFB 消息: " + type);
            }
        }
    }

    private void readFramebufferUpdate() throws IOException {
        skipFully(1);
        int rects = in.readUnsignedShort();
        for (int i = 0; i < rects; i++) {
            int x = in.readUnsignedShort();
            int y = in.readUnsignedShort();
            int w = in.readUnsignedShort();
            int h = in.readUnsignedShort();
            int encoding = in.readInt();
            if (encoding == ENC_DESKTOP_SIZE) {
                resize(w, h);
                continue;
            }
            if (w <= 0 || h <= 0 || x + w > fbWidth || y + h > fbHeight) {
                throw new IOException("矩形越界: " + x + "," + y + " " + w + "x" + h);
            }
            switch (encoding) {
                case ENC_RAW:
                    readRaw(x, y, w, h);
                    break;
                case ENC_COPYRECT:
                    readCopyRect(x, y, w, h);
                    break;
                case ENC_HEXTILE:
                    readHextile(x, y, w, h);
                    break;
                default:
                    throw new IOException("不支持的编码: " + encoding);
            }
        }
        listener.onFrame(fb, fbWidth, fbHeight);
        sendFbUpdate(true);
    }

    private void readRaw(int x, int y, int w, int h) throws IOException {
        int size = w * h * 4;
        if (rawBuf.length < size) {
            rawBuf = new byte[size];
        }
        in.readFully(rawBuf, 0, size);
        for (int row = 0; row < h; row++) {
            int dst = (y + row) * fbWidth + x;
            int src = row * w * 4;
            for (int col = 0; col < w; col++) {
                int p = src + col * 4;
                fb[dst + col] = 0xFF000000
                        | (rawBuf[p] & 0xFF)
                        | ((rawBuf[p + 1] & 0xFF) << 8)
                        | ((rawBuf[p + 2] & 0xFF) << 16);
            }
        }
    }

    private void readCopyRect(int x, int y, int w, int h) throws IOException {
        int sx = in.readUnsignedShort();
        int sy = in.readUnsignedShort();
        int step = sy > y ? -1 : 1;
        int start = step == 1 ? 0 : h - 1;
        for (int i = 0; i < h; i++) {
            int row = start + i * step;
            System.arraycopy(fb, (sy + row) * fbWidth + sx, fb, (y + row) * fbWidth + x, w);
        }
    }

    private void readHextile(int x, int y, int w, int h) throws IOException {
        // Hextile 的 background/foreground 是跨 tile 保持的状态，不能每个 tile 重置。
        int background = 0;
        int foreground = 0;
        for (int ty = y; ty < y + h; ty += 16) {
            for (int tx = x; tx < x + w; tx += 16) {
                int tw = Math.min(16, x + w - tx);
                int th = Math.min(16, y + h - ty);
                int sub = in.readUnsignedByte();
                if ((sub & 0x02) != 0) {
                    background = readPixel();
                }
                if ((sub & 0x04) != 0) {
                    foreground = readPixel();
                }
                if ((sub & 0x01) != 0) {
                    for (int row = 0; row < th; row++) {
                        for (int col = 0; col < tw; col++) {
                            fb[(ty + row) * fbWidth + tx + col] = 0xFF000000 | readPixel();
                        }
                    }
                } else {
                    fill(tx, ty, tw, th, background);
                    if ((sub & 0x08) != 0) {
                        int count = in.readUnsignedByte();
                        for (int i = 0; i < count; i++) {
                            int color = (sub & 0x10) != 0 ? readPixel() : foreground;
                            int xy = in.readUnsignedByte();
                            int wh = in.readUnsignedByte();
                            int sx = tx + (xy >> 4);
                            int sy = ty + (xy & 0x0F);
                            int sw = (wh >> 4) + 1;
                            int sh = (wh & 0x0F) + 1;
                            fill(sx, sy, sw, sh, color);
                        }
                    }
                }
            }
        }
    }

    private int readPixel() throws IOException {
        int b0 = in.readUnsignedByte();
        int b1 = in.readUnsignedByte();
        int b2 = in.readUnsignedByte();
        in.readUnsignedByte();
        return b0 | (b1 << 8) | (b2 << 16);
    }

    private void fill(int x, int y, int w, int h, int rgb) {
        int color = 0xFF000000 | rgb;
        for (int row = 0; row < h; row++) {
            int offset = (y + row) * fbWidth + x;
            for (int col = 0; col < w; col++) {
                fb[offset + col] = color;
            }
        }
    }

    private void resize(int w, int h) {
        fbWidth = w;
        fbHeight = h;
        fb = new int[w * h];
        listener.onConnected(w, h);
    }

    private void sendSetPixelFormat() throws IOException {
        synchronized (writeLock) {
            out.write(0);
            out.write(new byte[3]);
            out.write(32);
            out.write(24);
            out.write(0);
            out.write(1);
            writeU16(255);
            writeU16(255);
            writeU16(255);
            out.write(16);
            out.write(8);
            out.write(0);
            out.write(new byte[3]);
            out.flush();
        }
    }

    private void sendSetEncodings() throws IOException {
        synchronized (writeLock) {
            out.write(2);
            out.write(0);
            writeU16(4);
            writeU32(ENC_HEXTILE);
            writeU32(ENC_COPYRECT);
            writeU32(ENC_RAW);
            writeU32(ENC_DESKTOP_SIZE);
            out.flush();
        }
    }

    private void sendFbUpdate(boolean incremental) throws IOException {
        synchronized (writeLock) {
            out.write(3);
            out.write(incremental ? 1 : 0);
            writeU16(0);
            writeU16(0);
            writeU16(fbWidth);
            writeU16(fbHeight);
            out.flush();
        }
    }

    public void sendPointer(int mask, int x, int y) {
        if (!running || fbWidth <= 0 || fbHeight <= 0) {
            return;
        }
        if (x < 0) {
            x = 0;
        }
        if (y < 0) {
            y = 0;
        }
        if (x >= fbWidth) {
            x = fbWidth - 1;
        }
        if (y >= fbHeight) {
            y = fbHeight - 1;
        }
        try {
            synchronized (writeLock) {
                out.write(5);
                out.write(mask);
                writeU16(x);
                writeU16(y);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    public void sendKey(int keysym, boolean down) {
        if (!running) {
            return;
        }
        try {
            synchronized (writeLock) {
                out.write(4);
                out.write(down ? 1 : 0);
                writeU16(0);
                writeU32(keysym);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private void writeU16(int value) throws IOException {
        out.write((value >> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private void writeU32(int value) throws IOException {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private void skipFully(int n) throws IOException {
        while (n > 0) {
            int skipped = in.skipBytes(n);
            if (skipped <= 0) {
                in.readByte();
                skipped = 1;
            }
            n -= skipped;
        }
    }
}
