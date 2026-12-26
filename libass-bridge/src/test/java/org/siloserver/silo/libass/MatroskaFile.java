package org.siloserver.silo.libass;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Writes a Matroska file with a video track, whose fonts come before its tracks. */
final class MatroskaFile {
    private final ByteArrayOutputStream fonts = new ByteArrayOutputStream();
    private final ByteArrayOutputStream tracks = new ByteArrayOutputStream();
    private final ByteArrayOutputStream blocks = new ByteArrayOutputStream();
    private int width = 1280;
    private int height = 720;
    private int nextTrack = 2;

    MatroskaFile size(int width, int height) {
        this.width = width;
        this.height = height;
        return this;
    }

    MatroskaFile font(String name) {
        fonts.writeBytes(element(0x61A7,
                element(0x466E, text(name)), element(0x4660, text("font/ttf")), element(0x465C, text(name))));
        return this;
    }

    /** The ids are the track numbers: "2", "3" and so on. */
    MatroskaFile styledTracks(int count) {
        for (int added = 0; added < count; added++) styledTrack();
        return this;
    }

    MatroskaFile styledTrack(String... lines) {
        for (String line : lines) {
            blocks.writeBytes(block(nextTrack, "0,0,Default,,0,0,0,," + line));
        }
        subtitleTrack("S_TEXT/ASS", "[Script Info]\nScriptType: v4.00+\n\n[Events]\n"
                + "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
        return this;
    }

    MatroskaFile plainTrack() {
        subtitleTrack("S_TEXT/UTF8", "");
        return this;
    }

    private void subtitleTrack(String codec, String header) {
        tracks.writeBytes(element(0xAE, number(0xD7, nextTrack), number(0x83, 17),
                element(0x86, text(codec)), element(0x63A2, text(header))));
        nextTrack += 1;
    }

    byte[] bytes() {
        byte[] video = element(0xAE, number(0xD7, 1), number(0x83, 1), element(0x86, text("V_VP9")),
                element(0xE0, number(0xB0, width), number(0xBA, height)));
        return join(
                element(0x1A45DFA3, element(0x4282, text("matroska"))),
                element(0x18538067,
                        element(0x1549A966, number(0x2AD7B1, 1_000_000)),
                        element(0x1941A469, fonts.toByteArray()),
                        element(0x1654AE6B, video, tracks.toByteArray()),
                        element(0x1F43B675, number(0xE7, 0), block(1, "picture"), blocks.toByteArray()))
        );
    }

    private static byte[] block(int track, String content) {
        byte[] header = {(byte) (0x80 | track), 0, 0, 0};
        return element(0xA0, element(0xA1, header, text(content)), number(0x9B, 1_000));
    }

    private static byte[] number(int id, int value) {
        return element(id, ByteBuffer.allocate(4).putInt(value).array());
    }

    private static byte[] text(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] element(int id, byte[]... content) {
        byte[] body = join(content);
        ByteBuffer size = ByteBuffer.allocate(8).putLong(0x0100000000000000L | body.length);
        byte[] paddedId = ByteBuffer.allocate(4).putInt(id).array();
        int start = 0;
        while (paddedId[start] == 0) start += 1;
        return join(Arrays.copyOfRange(paddedId, start, 4), size.array(), body);
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (byte[] part : parts) joined.writeBytes(part);
        return joined.toByteArray();
    }
}
