package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AssFontSessionTest {

    private static final class RecordingSink implements AssFontSession.NativeSink {
        boolean nativeAssInitialized = false;
        int clearNativeFontCalls = 0;
        int releaseCalls = 0;

        @Override
        public void addFont(String name, byte[] data) {
        }

        @Override
        public boolean isNativeAssInitialized() {
            return nativeAssInitialized;
        }

        @Override
        public void clearNativeFonts() {
            clearNativeFontCalls += 1;
        }

        @Override
        public void release() {
            releaseCalls += 1;
        }
    }

    @Test
    public void playlistReplaceAdvancesGenerationAndClearsNativeFontsLazily() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        long gen0 = session.currentMediaGeneration();

        // Non-ASS MKV: fonts buffered while native Ass was never initialized.
        sink.nativeAssInitialized = false;
        assertTrue(session.addFontIfCurrent(gen0, "unused.ttf", new byte[] {1, 2, 3}));
        session.onPlaylistReplaced();
        assertEquals(0, sink.clearNativeFontCalls);

        // Stale gen0 callback is rejected after playlist replacement.
        assertFalse(session.addFontIfCurrent(gen0, "late.ttf", new byte[] {4, 5, 6}));

        // ASS MKV: native Ass initialized -> next playlist replacement clears native fonts.
        long gen1 = session.currentMediaGeneration();
        assertTrue(gen1 > gen0);
        sink.nativeAssInitialized = true;
        assertTrue(session.addFontIfCurrent(gen1, "anime.ttf", new byte[] {1, 2, 3}));
        session.onPlaylistReplaced();
        assertEquals(1, sink.clearNativeFontCalls);

        // Another playlist replacement with no fonts added does not call clearFont() again.
        session.onPlaylistReplaced();
        assertEquals(1, sink.clearNativeFontCalls);
    }

    @Test
    public void retireReleasesOnceAndBlocksSubsequentCallbacks() {
        RecordingSink sink = new RecordingSink();
        sink.nativeAssInitialized = true;
        AssFontSession session = new AssFontSession(sink);
        long gen = session.currentMediaGeneration();

        assertTrue(session.addFontIfCurrent(gen, "a.ttf", new byte[] {1, 2}));
        session.retire();
        session.retire();

        assertTrue(session.isRetired());
        assertEquals(1, sink.releaseCalls);
        assertEquals(0L, session.remainingFontBudgetBytes());
        assertFalse(session.addFontIfCurrent(gen, "b.ttf", new byte[] {3, 4}));
        assertFalse(session.addFontIfCurrent(session.currentMediaGeneration(), "c.ttf", new byte[] {5, 6}));

        session.onPlaylistReplaced();
        assertEquals(0, sink.clearNativeFontCalls);
    }
}
