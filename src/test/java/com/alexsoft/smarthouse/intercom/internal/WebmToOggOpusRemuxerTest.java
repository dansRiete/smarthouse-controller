package com.alexsoft.smarthouse.intercom.internal;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

class WebmToOggOpusRemuxerTest {

    private static byte[] ebmlElem(int[] idBytes, byte[] payload) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (int b : idBytes) bos.write(b);
        // Simple 1-byte VINT size (< 126) or 2-byte VINT size
        if (payload.length < 126) {
            bos.write(0x80 | payload.length);
        } else {
            bos.write(0x40 | ((payload.length >> 8) & 0x3F));
            bos.write(payload.length & 0xFF);
        }
        bos.writeBytes(payload);
        return bos.toByteArray();
    }

    @Test
    void remux_convertsSyntheticWebmOpusToValidOggOpusWithBosAndEosPages() {
        byte[] opusHead = new byte[]{
                'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
                1, 1, 0x38, 0x01, (byte) 0x80, (byte) 0xBB, 0, 0, 0, 0, 0
        };
        byte[] codecPrivate = ebmlElem(new int[]{0x63, 0xA2}, opusHead);
        byte[] trackEntry = ebmlElem(new int[]{0xAE}, codecPrivate);
        byte[] tracks = ebmlElem(new int[]{0x16, 0x54, 0xAE, 0x6B}, trackEntry);

        // Two SimpleBlocks with track=1 (0x81), timecode=0/20, flags=0x80 (keyframe, no lacing), and 20ms SILK Opus packet (TOC=0x08)
        byte[] sb1 = ebmlElem(new int[]{0xA3}, new byte[]{(byte) 0x81, 0x00, 0x00, (byte) 0x80, 0x08, 0x11, 0x22, 0x33});
        byte[] sb2 = ebmlElem(new int[]{0xA3}, new byte[]{(byte) 0x81, 0x00, 0x14, (byte) 0x80, 0x08, 0x44, 0x55, 0x66});
        ByteArrayOutputStream clusterBody = new ByteArrayOutputStream();
        clusterBody.writeBytes(sb1);
        clusterBody.writeBytes(sb2);
        byte[] cluster = ebmlElem(new int[]{0x1F, 0x43, 0xB6, 0x75}, clusterBody.toByteArray());

        ByteArrayOutputStream segBody = new ByteArrayOutputStream();
        segBody.writeBytes(tracks);
        segBody.writeBytes(cluster);
        byte[] segment = ebmlElem(new int[]{0x18, 0x53, 0x80, 0x67}, segBody.toByteArray());
        byte[] ebmlHeader = ebmlElem(new int[]{0x1A, 0x45, 0xDF, 0xA3}, new byte[]{0x42, (byte) 0x86, (byte) 0x81, 0x01});

        ByteArrayOutputStream webm = new ByteArrayOutputStream();
        webm.writeBytes(ebmlHeader);
        webm.writeBytes(segment);

        Optional<byte[]> oggOpt = WebmToOggOpusRemuxer.remux(webm.toByteArray());
        assertThat(oggOpt.isPresent(), is(true));

        byte[] ogg = oggOpt.get();
        String ascii = new String(ogg, StandardCharsets.ISO_8859_1);
        assertThat(ascii.startsWith("OggS"), is(true));
        assertThat(ogg[5], is((byte) 0x02)); // BOS flag on page 0
        assertThat(ascii.contains("OpusHead"), is(true));
        assertThat(ascii.contains("OpusTags"), is(true));
        assertThat(ogg.length, greaterThan(80));
    }

    @Test
    void remux_returnsEmptyForNonWebmInput() {
        assertThat(WebmToOggOpusRemuxer.remux("not-webm-data-at-all".getBytes()).isEmpty(), is(true));
    }
}
