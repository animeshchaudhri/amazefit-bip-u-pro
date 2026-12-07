package app.hermeswatch;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** Wraps the watch's raw Opus frames (16 kHz mono, 20 ms) in an Ogg Opus file that Whisper and players accept. */
final class OggOpus {
    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int k = 0; k < 8; k++) r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04C11DB7 : r << 1;
            CRC[i] = r;
        }
    }

    private OggOpus() {
    }

    /** Samples at 48 kHz in one Opus packet, from its TOC byte (RFC 6716). */
    static int samples48k(byte[] frame) {
        int toc = frame[0] & 0xff, config = toc >> 3;
        double ms;
        if (config < 12) ms = new double[]{10, 20, 40, 60}[config % 4];
        else if (config < 16) ms = new double[]{10, 20}[config % 2];
        else ms = new double[]{2.5, 5, 10, 20}[config % 4];
        int code = toc & 3;
        int n = code == 0 ? 1 : (code == 1 || code == 2) ? 2 : (frame.length > 1 ? frame[1] & 0x3f : 1);
        return (int) (48 * ms * n);
    }

    static double seconds(List<byte[]> frames) {
        long g = 0;
        for (byte[] f : frames) g += samples48k(f);
        return g / 48000.0;
    }

    /** Length of an Ogg Opus file from the granule position of its last page. */
    static double durationOf(byte[] ogg) {
        for (int i = ogg.length - 27; i >= 0; i--) {
            if (ogg[i] == 'O' && ogg[i + 1] == 'g' && ogg[i + 2] == 'g' && ogg[i + 3] == 'S') {
                return ByteBuffer.wrap(ogg, i + 6, 8).order(ByteOrder.LITTLE_ENDIAN).getLong() / 48000.0;
            }
        }
        return 0;
    }

    static byte[] build(List<byte[]> frames) {
        int serial = (int) (System.currentTimeMillis() / 1000) & 0x7fffffff;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer head = le(19).put("OpusHead".getBytes()).put((byte) 1).put((byte) 1)
                .putShort((short) 312).putInt(16000).putShort((short) 0).put((byte) 0);
        byte[] vendor = "hermes-watch".getBytes();
        ByteBuffer tags = le(8 + 4 + vendor.length + 4).put("OpusTags".getBytes()).putInt(vendor.length)
                .put(vendor).putInt(0);
        page(out, head.array(), 0, 0, serial, 0x02);
        page(out, tags.array(), 0, 1, serial, 0);
        long granule = 0;
        for (int i = 0; i < frames.size(); i++) {
            byte[] f = frames.get(i);
            granule += samples48k(f);
            page(out, f, granule, i + 2, serial, i == frames.size() - 1 ? 0x04 : 0);
        }
        return out.toByteArray();
    }

    private static ByteBuffer le(int n) {
        return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void page(ByteArrayOutputStream out, byte[] packet, long granule, int seq, int serial, int flags) {
        int nseg = packet.length / 255 + 1;
        ByteBuffer p = le(27 + nseg + packet.length);
        p.put("OggS".getBytes()).put((byte) 0).put((byte) flags).putLong(granule).putInt(serial).putInt(seq)
                .putInt(0).put((byte) nseg);
        int n = packet.length;
        while (n >= 255) {
            p.put((byte) 255);
            n -= 255;
        }
        p.put((byte) n).put(packet);
        byte[] page = p.array();
        int crc = 0;
        for (byte b : page) crc = (crc << 8) ^ CRC[((crc >>> 24) ^ (b & 0xff)) & 0xff];
        ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc);
        out.write(page, 0, page.length);
    }
}
