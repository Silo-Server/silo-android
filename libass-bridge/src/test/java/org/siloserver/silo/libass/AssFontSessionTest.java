package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.function.BooleanSupplier;

public final class AssFontSessionTest {

    private static final class RecordingSink implements AssFontSession.NativeSink {
        int releaseCalls = 0;

        @Override
        public void addFont(String name, byte[] data) {
        }

        @Override
        public boolean addAfterClearing(BooleanSupplier add) {
            return add.getAsBoolean();
        }

        @Override
        public void release() {
            releaseCalls += 1;
        }
    }

    @Test
    public void onlyTheShownFilmsFontsAreTakenAndTheOldOnesAreReported() {
        AssFontSession session = new AssFontSession(new RecordingSink());
        assertFalse(session.addFontIfCurrent(1L, "early.ttf", new byte[] {1, 2, 3}));
        assertFalse(session.onFilmChanged(1L));

        assertTrue(session.addFontIfCurrent(1L, "anime.ttf", new byte[] {1, 2, 3}));
        assertTrue(session.onFilmChanged(2L));
        assertFalse(session.addFontIfCurrent(1L, "late.ttf", new byte[] {4, 5, 6}));
        assertFalse(session.onFilmChanged(3L));
    }

    @Test
    public void retireReleasesOnceAndBlocksSubsequentCallbacks() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        session.onFilmChanged(1L);

        assertTrue(session.addFontIfCurrent(1L, "a.ttf", new byte[] {1, 2}));
        session.retire();
        session.retire();

        assertTrue(session.isRetired());
        assertEquals(1, sink.releaseCalls);
        assertEquals(0L, session.remainingFontBudgetBytes());
        assertFalse(session.addFontIfCurrent(1L, "b.ttf", new byte[] {3, 4}));

        assertFalse(session.onFilmChanged(2L));
        assertFalse(session.addFontIfCurrent(2L, "c.ttf", new byte[] {5, 6}));
    }
}
