package com.alexsoft.smarthouse.intercom.internal;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Pure-Java remuxer that extracts raw Opus packets from a WebM/Matroska container
 * (as produced by Chrome's MediaRecorder audio/webm;codecs=opus) and wraps them
 * into a spec-compliant OGG/Opus (RFC 7845) container so Telegram sendVoice displays
 * a native voice note with waveform without requiring ffmpeg.
 */
public final class WebmToOggOpusRemuxer {

    private static final int[] OGG_CRC_TABLE = buildOggCrcTable();
    private static final byte[] DEFAULT_OPUS_HEAD = new byte[]{
            'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
            1,       // version
            1,       // channel count (mono)
            0x38, 0x01, // pre-skip = 312 samples (little-endian)
            (byte) 0x80, (byte) 0xBB, 0x00, 0x00, // input sample rate = 48000 Hz
            0x00, 0x00, // output gain = 0
            0        // channel mapping family = 0
    };

    private static final long ID_EBML = 0x1A45DFA3L;
    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_TRACKS = 0x1654AE6BL;
    private static final long ID_TRACK_ENTRY = 0xAEL;
    private static final long ID_CODEC_PRIVATE = 0x63A2L;
    private static final long ID_CLUSTER = 0x1F43B675L;
    private static final long ID_BLOCK_GROUP = 0xA0L;
    private static final long ID_BLOCK = 0xA1L;
    private static final long ID_SIMPLE_BLOCK = 0xA3L;

    private static final int PACKETS_PER_OGG_PAGE = 25;

    private WebmToOggOpusRemuxer() {
    }

    public static Optional<byte[]> remux(byte[] webmBytes) {
        if (webmBytes == null || webmBytes.length < 16) {
            return Optional.empty();
        }
        // Check EBML header magic 0x1A 0x45 0xDF 0xA3
        if ((webmBytes[0] & 0xFF) != 0x1A || (webmBytes[1] & 0xFF) != 0x45
                || (webmBytes[2] & 0xFF) != 0xDF || (webmBytes[3] & 0xFF) != 0xA3) {
            return Optional.empty();
        }

        byte[][] opusHeadHolder = new byte[1][];
        List<byte[]> opusPackets = new ArrayList<>();
        try {
            parseEbml(webmBytes, 0, webmBytes.length, opusHeadHolder, opusPackets);
        } catch (Exception e) {
            return Optional.empty();
        }

        if (opusPackets.isEmpty()) {
            return Optional.empty();
        }

        byte[] opusHead = opusHeadHolder[0];
        if (opusHead == null || opusHead.length < 19 || !startsWithAscii(opusHead, "OpusHead")) {
            opusHead = DEFAULT_OPUS_HEAD;
        }

        return Optional.of(writeOggOpus(opusHead, opusPackets));
    }

    private static void parseEbml(byte[] data, int start, int end, byte[][] opusHeadHolder, List<byte[]> packets) {
        int pos = start;
        while (pos < end) {
            Vint id = readElementId(data, pos, end);
            if (id == null) {
                return;
            }
            pos = id.nextPos;
            Vint size = readElementSize(data, pos, end);
            if (size == null) {
                return;
            }
            pos = size.nextPos;

            int elemEnd = size.unknown ? end : (int) Math.min((long) end, (long) pos + size.value);
            if (elemEnd < pos) {
                return;
            }

            long eid = id.value;
            if (eid == ID_SEGMENT || eid == ID_TRACKS || eid == ID_TRACK_ENTRY
                    || eid == ID_CLUSTER || eid == ID_BLOCK_GROUP) {
                parseEbml(data, pos, elemEnd, opusHeadHolder, packets);
            } else if (eid == ID_CODEC_PRIVATE) {
                if (elemEnd - pos >= 19) {
                    byte[] priv = Arrays.copyOfRange(data, pos, elemEnd);
                    if (startsWithAscii(priv, "OpusHead")) {
                        opusHeadHolder[0] = priv;
                    }
                }
            } else if (eid == ID_SIMPLE_BLOCK || eid == ID_BLOCK) {
                extractBlockPackets(data, pos, elemEnd, packets);
            } else if (eid == ID_EBML) {
                // Skip EBML header body
            }

            pos = elemEnd;
        }
    }

    private static void extractBlockPackets(byte[] data, int start, int end, List<byte[]> packets) {
        Vint trackNum = readElementSize(data, start, end);
        if (trackNum == null) {
            return;
        }
        int pos = trackNum.nextPos;
        // 2 bytes relative timecode + 1 byte flags
        if (pos + 3 > end) {
            return;
        }
        int flags = data[pos + 2] & 0xFF;
        int lacing = (flags & 0x06) >> 1;
        pos += 3;

        if (lacing == 0) {
            if (pos < end) {
                packets.add(Arrays.copyOfRange(data, pos, end));
            }
        } else if (lacing == 2) {
            // Fixed-size lacing
            if (pos >= end) return;
            int frameCount = (data[pos++] & 0xFF) + 1;
            int rem = end - pos;
            if (frameCount <= 0 || rem <= 0 || rem % frameCount != 0) return;
            int frameSize = rem / frameCount;
            for (int i = 0; i < frameCount; i++) {
                packets.add(Arrays.copyOfRange(data, pos, pos + frameSize));
                pos += frameSize;
            }
        } else if (lacing == 1) {
            // Xiph lacing
            if (pos >= end) return;
            int frameCount = (data[pos++] & 0xFF) + 1;
            int[] sizes = new int[frameCount];
            int totalKnown = 0;
            for (int i = 0; i < frameCount - 1; i++) {
                int s = 0;
                while (pos < end) {
                    int b = data[pos++] & 0xFF;
                    s += b;
                    if (b < 255) break;
                }
                sizes[i] = s;
                totalKnown += s;
            }
            sizes[frameCount - 1] = Math.max(0, (end - pos) - totalKnown);
            for (int s : sizes) {
                if (s > 0 && pos + s <= end) {
                    packets.add(Arrays.copyOfRange(data, pos, pos + s));
                    pos += s;
                }
            }
        }
    }

    private static byte[] writeOggOpus(byte[] opusHead, List<byte[]> opusPackets) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int serial = 0x5348564D; // "SHVM"
        int pageSeq = 0;

        // Page 0: OpusHead (BOS)
        writeOggPage(out, 0x02, 0L, serial, pageSeq++, List.of(opusHead));

        // Page 1: OpusTags
        byte[] opusTags = buildOpusTags("SmartHouse");
        writeOggPage(out, 0x00, 0L, serial, pageSeq++, List.of(opusTags));

        int preSkip = (opusHead[10] & 0xFF) | ((opusHead[11] & 0xFF) << 8);
        long granulePos = preSkip;

        for (int i = 0; i < opusPackets.size(); i += PACKETS_PER_OGG_PAGE) {
            int batchEnd = Math.min(opusPackets.size(), i + PACKETS_PER_OGG_PAGE);
            List<byte[]> batch = opusPackets.subList(i, batchEnd);
            for (byte[] pkt : batch) {
                granulePos += opusPacketSamples48k(pkt);
            }
            int headerType = (batchEnd == opusPackets.size()) ? 0x04 : 0x00; // EOS on final page
            writeOggPage(out, headerType, granulePos, serial, pageSeq++, batch);
        }

        return out.toByteArray();
    }

    private static byte[] buildOpusTags(String vendor) {
        byte[] vendorBytes = vendor.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.writeBytes("OpusTags".getBytes(StandardCharsets.US_ASCII));
        writeIntLE(bos, vendorBytes.length);
        bos.writeBytes(vendorBytes);
        writeIntLE(bos, 0); // user comment list length = 0
        return bos.toByteArray();
    }

    private static void writeOggPage(
            ByteArrayOutputStream out,
            int headerType,
            long granulePos,
            int serial,
            int pageSeq,
            List<byte[]> packets
    ) {
        ByteArrayOutputStream lacing = new ByteArrayOutputStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] pkt : packets) {
            int rem = pkt.length;
            while (rem >= 255) {
                lacing.write(255);
                rem -= 255;
            }
            lacing.write(rem);
            body.writeBytes(pkt);
        }

        byte[] segTable = lacing.toByteArray();
        byte[] bodyBytes = body.toByteArray();

        // If a batch ever exceeds 255 segments (very unlikely for 25 small voice packets), split recursively
        if (segTable.length > 255 && packets.size() > 1) {
            int mid = packets.size() / 2;
            writeOggPage(out, headerType & ~0x04, granulePos, serial, pageSeq, packets.subList(0, mid));
            writeOggPage(out, headerType & ~0x02, granulePos, serial, pageSeq + 1, packets.subList(mid, packets.size()));
            return;
        }

        byte[] page = new byte[27 + segTable.length + bodyBytes.length];
        page[0] = 'O';
        page[1] = 'g';
        page[2] = 'g';
        page[3] = 'S';
        page[4] = 0; // version
        page[5] = (byte) headerType;
        putLongLE(page, 6, granulePos);
        putIntLE(page, 14, serial);
        putIntLE(page, 18, pageSeq);
        // CRC placeholder at 22..25 = 0
        page[26] = (byte) segTable.length;
        System.arraycopy(segTable, 0, page, 27, segTable.length);
        System.arraycopy(bodyBytes, 0, page, 27 + segTable.length, bodyBytes.length);

        int crc = computeOggCrc(page);
        putIntLE(page, 22, crc);
        out.writeBytes(page);
    }

    static int opusPacketSamples48k(byte[] pkt) {
        if (pkt == null || pkt.length == 0) {
            return 960; // default 20ms at 48kHz
        }
        int toc = pkt[0] & 0xFF;
        int config = (toc >> 3) & 0x1F;
        int frameSamples;
        if (config < 12) {
            // SILK-only: 10, 20, 40, 60 ms
            int[] silk = {480, 960, 1920, 2880};
            frameSamples = silk[config & 0x03];
        } else if (config < 16) {
            // Hybrid: 10, 20 ms
            frameSamples = (config & 0x01) == 0 ? 480 : 960;
        } else {
            // CELT-only: 2.5, 5, 10, 20 ms
            int[] celt = {120, 240, 480, 960};
            frameSamples = celt[config & 0x03];
        }

        int code = toc & 0x03;
        int frames = switch (code) {
            case 0 -> 1;
            case 1, 2 -> 2;
            case 3 -> pkt.length > 1 ? Math.max(1, pkt[1] & 0x3F) : 1;
            default -> 1;
        };
        return frameSamples * frames;
    }

    private static Vint readElementId(byte[] data, int pos, int end) {
        if (pos >= end) return null;
        int first = data[pos] & 0xFF;
        if (first == 0) return null;
        int len = Integer.numberOfLeadingZeros(first) - 24 + 1;
        if (len < 1 || len > 4 || pos + len > end) return null;
        long val = 0;
        for (int i = 0; i < len; i++) {
            val = (val << 8) | (data[pos + i] & 0xFF);
        }
        return new Vint(val, pos + len, false);
    }

    private static Vint readElementSize(byte[] data, int pos, int end) {
        if (pos >= end) return null;
        int first = data[pos] & 0xFF;
        if (first == 0) return null;
        int len = Integer.numberOfLeadingZeros(first) - 24 + 1;
        if (len < 1 || len > 8 || pos + len > end) return null;
        int mask = (1 << (8 - len)) - 1;
        long val = first & mask;
        long allOnes = mask;
        for (int i = 1; i < len; i++) {
            val = (val << 8) | (data[pos + i] & 0xFF);
            allOnes = (allOnes << 8) | 0xFFL;
        }
        return new Vint(val, pos + len, val == allOnes);
    }

    private static boolean startsWithAscii(byte[] bytes, String prefix) {
        if (bytes.length < prefix.length()) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if (bytes[i] != (byte) prefix.charAt(i)) return false;
        }
        return true;
    }

    private static void writeIntLE(ByteArrayOutputStream bos, int v) {
        bos.write(v & 0xFF);
        bos.write((v >>> 8) & 0xFF);
        bos.write((v >>> 16) & 0xFF);
        bos.write((v >>> 24) & 0xFF);
    }

    private static void putIntLE(byte[] buf, int off, int v) {
        buf[off] = (byte) (v & 0xFF);
        buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putLongLE(byte[] buf, int off, long v) {
        for (int i = 0; i < 8; i++) {
            buf[off + i] = (byte) ((v >>> (8 * i)) & 0xFF);
        }
    }

    private static int[] buildOggCrcTable() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int j = 0; j < 8; j++) {
                r = (r & 0x80000000) != 0 ? ((r << 1) ^ 0x04C11DB7) : (r << 1);
            }
            table[i] = r;
        }
        return table;
    }

    static int computeOggCrc(byte[] page) {
        int crc = 0;
        for (byte b : page) {
            crc = (crc << 8) ^ OGG_CRC_TABLE[((crc >>> 24) ^ (b & 0xFF)) & 0xFF];
        }
        return crc;
    }

    private record Vint(long value, int nextPos, boolean unknown) {
    }
}
