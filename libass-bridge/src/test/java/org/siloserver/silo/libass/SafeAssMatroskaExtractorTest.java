package org.siloserver.silo.libass;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.media3.common.ParserException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.AssHandlerConfig;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;
import io.github.peerless2012.ass.media.type.AssRenderType;

@UnstableApi
public final class SafeAssMatroskaExtractorTest {

    private static final class RecordingSink implements AssFontSession.NativeSink {
        final List<String> names = new ArrayList<>();
        final List<byte[]> payloads = new ArrayList<>();

        @Override
        public void addFont(String name, byte[] data) {
            names.add(name);
            payloads.add(data);
        }

        @Override
        public boolean isNativeAssInitialized() {
            return false;
        }

        @Override
        public void clearNativeFonts() {
        }

        @Override
        public void release() {
        }
    }

    private static final class FakeExtractorInput implements ExtractorInput {
        private final byte[] bytes;
        private int position = 0;
        int readFullyCalls = 0;
        int skipFullyCalls = 0;
        long totalSkippedBytes = 0L;
        IOException failReadWith = null;
        IOException failSkipWith = null;

        FakeExtractorInput(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean readFully(byte[] target, int offset, int length, boolean allowEndOfInput)
                throws IOException {
            readFully(target, offset, length);
            return true;
        }

        @Override
        public void readFully(byte[] target, int offset, int length) throws IOException {
            readFullyCalls += 1;
            if (failReadWith != null) throw failReadWith;
            if (position + length > bytes.length) throw new EOFException();
            System.arraycopy(bytes, position, target, offset, length);
            position += length;
        }

        @Override
        public int skip(int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
            skipFully(length);
            return true;
        }

        @Override
        public void skipFully(int length) throws IOException {
            skipFullyCalls += 1;
            if (failSkipWith != null) throw failSkipWith;
            if (length < 0) throw new IllegalArgumentException("negative skip: " + length);
            totalSkippedBytes += length;
            position += length;
        }

        @Override
        public int peek(byte[] target, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean peekFully(byte[] target, int offset, int length, boolean allowEndOfInput) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void peekFully(byte[] target, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean advancePeekPosition(int length, boolean allowEndOfInput) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void advancePeekPosition(int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void resetPeekPosition() {
        }

        @Override
        public long getPeekPosition() {
            return position;
        }

        @Override
        public long getPosition() {
            return position;
        }

        @Override
        public long getLength() {
            return bytes.length;
        }

        @Override
        public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
            throw e;
        }
    }

    private SafeAssMatroskaExtractor newExtractor(AssFontSession session, long generation) {
        AssHandler lazyHandler = new AssHandler(
                AssRenderType.OVERLAY_CANVAS,
                new AssHandlerConfig()
        );
        return new SafeAssMatroskaExtractor(
                new DefaultSubtitleParserFactory(),
                lazyHandler,
                session,
                generation,
                0
        );
    }

    @Test
    public void normalOrderFontLoadsImmediately() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());
        byte[] fontBytes = "TTF-PAYLOAD".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput input = new FakeExtractorInput(fontBytes);

        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "OpenSans.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "Application/X-TrueType-Font");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, input);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(1, sink.names.size());
        assertEquals("OpenSans.ttf", sink.names.get(0));
        assertArrayEquals(fontBytes, sink.payloads.get(0));
        assertEquals(1, input.readFullyCalls);
        assertEquals(0, input.skipFullyCalls);
    }

    @Test
    public void reorderedFileDataBeforeMetadataLoadsFontWithoutCrash() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());
        byte[] fontBytes = "OTF-REORDERED".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput input = new FakeExtractorInput(fontBytes);

        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, input);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/otf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "Reordered.otf");
        assertEquals(0, sink.names.size());
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(1, sink.names.size());
        assertEquals("Reordered.otf", sink.names.get(0));
        assertArrayEquals(fontBytes, sink.payloads.get(0));
    }

    @Test
    public void reorderedCoverImageAndMissingMetadataDoNotCrashOrAddFont() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // Case 1: FileData before image/jpeg MIME.
        byte[] coverBytes = "JPEGDATA".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput coverInput = new FakeExtractorInput(coverBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, coverInput);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cover.jpg");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "image/jpeg");
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // Case 2: Missing FileName and FileMimeType entirely.
        FakeExtractorInput incompleteInput = new FakeExtractorInput(coverBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, incompleteInput);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // Case 3: Stray FileData outside AttachedFile.
        FakeExtractorInput strayInput = new FakeExtractorInput(coverBytes);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, strayInput);

        assertEquals(0, sink.names.size());
        assertEquals(0, strayInput.readFullyCalls);
        assertEquals(1, strayInput.skipFullyCalls);
    }

    @Test
    public void knownNonFontMimeSkipsWithoutAllocatingOrReading() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());
        FakeExtractorInput input = new FakeExtractorInput(new byte[0]);

        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 1_000_000L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "poster.png");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "image/png");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 500_000, input);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(0, sink.names.size());
        assertEquals(0, input.readFullyCalls);
        assertEquals(1, input.skipFullyCalls);
        assertEquals(500_000L, input.totalSkippedBytes);
    }

    @Test
    public void oversizedSingleAttachmentAndCumulativeBudgetSkipWithoutAllocating() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink, /* maxSingleFontBytes= */ 10, /* maxTotalFontBytes= */ 16);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // 11-byte attachment exceeds 10-byte single-font cap -> skipped without reading.
        FakeExtractorInput oversized = new FakeExtractorInput(new byte[0]);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "huge.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 11, oversized);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, oversized.readFullyCalls);
        assertEquals(1, oversized.skipFullyCalls);

        // 10-byte font fits (remaining = 6).
        byte[] font1 = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        FakeExtractorInput input1 = new FakeExtractorInput(font1);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "one.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, font1.length, input1);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // 7-byte font exceeds remaining 6-byte cumulative budget -> skipped without reading.
        FakeExtractorInput overBudget = new FakeExtractorInput(new byte[0]);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "two.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 7, overBudget);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, overBudget.readFullyCalls);
        assertEquals(1, overBudget.skipFullyCalls);

        // 6-byte font fits the remaining budget.
        byte[] font3 = new byte[] {11, 12, 13, 14, 15, 16};
        FakeExtractorInput input3 = new FakeExtractorInput(font3);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "three.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, font3.length, input3);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(2, sink.names.size());
        assertEquals("one.ttf", sink.names.get(0));
        assertEquals("three.ttf", sink.names.get(1));
    }

    @Test
    public void negativeContentSizeThrowsUnwrappedParserException() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());
        FakeExtractorInput input = new FakeExtractorInput(new byte[0]);

        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "corrupt.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");

        try {
            extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, -42, input);
            fail("Expected ParserException");
        } catch (Throwable thrown) {
            assertTrue(
                    "Expected unwrapped ParserException, got " + thrown.getClass(),
                    thrown instanceof ParserException
            );
        }
        assertEquals(0, input.readFullyCalls);
        assertEquals(0, input.skipFullyCalls);
    }

    @Test
    public void ioAndEofExceptionsPropagateUnwrappedToMedia3Loader() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // EOFException during readFully propagates unwrapped.
        FakeExtractorInput eofRead = new FakeExtractorInput(new byte[0]);
        eofRead.failReadWith = new EOFException("truncated font");
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cut.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        try {
            extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 8, eofRead);
            fail("Expected EOFException");
        } catch (Throwable thrown) {
            assertTrue(
                    "Expected unwrapped EOFException, got " + thrown.getClass(),
                    thrown instanceof EOFException
            );
        }
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // IOException during skipFully propagates unwrapped.
        FakeExtractorInput ioSkip = new FakeExtractorInput(new byte[0]);
        ioSkip.failSkipWith = new IOException("socket reset");
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cover.jpg");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "image/jpeg");
        try {
            extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 1024, ioSkip);
            fail("Expected IOException");
        } catch (Throwable thrown) {
            assertTrue(
                    "Expected unwrapped IOException, got " + thrown.getClass(),
                    thrown instanceof IOException && !(thrown instanceof EOFException)
            );
        }
    }

    @Test
    public void resetClearsDeferredAttachmentAndRetiredOrStaleSessionSkipsCommit() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        long gen0 = session.currentMediaGeneration();
        SafeAssMatroskaExtractor extractor = newExtractor(session, gen0);

        byte[] fontBytes = "PARTIAL".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput input = new FakeExtractorInput(fontBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, input);
        extractor.resetAttachmentState();
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "after-seek.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, sink.names.size());

        // Playlist replaced -> old extractor's mediaGeneration is stale and rejected.
        session.onPlaylistReplaced();
        FakeExtractorInput staleInput = new FakeExtractorInput(fontBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "stale.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, staleInput);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, sink.names.size());

        // Retired session skips FileData without allocating/reading.
        session.retire();
        FakeExtractorInput retiredInput = new FakeExtractorInput(fontBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "late.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, retiredInput);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(0, sink.names.size());
        assertEquals(0, retiredInput.readFullyCalls);
        assertEquals(1, retiredInput.skipFullyCalls);
    }
}
