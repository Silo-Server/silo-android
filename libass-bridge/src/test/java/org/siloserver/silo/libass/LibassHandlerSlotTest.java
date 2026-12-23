package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class LibassHandlerSlotTest {
    private static final class FakeHandler {
        final int id;
        boolean retired;

        FakeHandler(int id) {
            this.id = id;
        }

        void retire() {
            retired = true;
        }
    }

    private static LibassBridge.HandlerSlot<FakeHandler> newSlot(List<FakeHandler> created) {
        AtomicInteger nextId = new AtomicInteger(1);
        return new LibassBridge.HandlerSlot<>(
                () -> {
                    FakeHandler handler = new FakeHandler(nextId.getAndIncrement());
                    created.add(handler);
                    return handler;
                },
                FakeHandler::retire
        );
    }

    @Test
    public void overlappingPlayerReplacementKeepsNewRendererHandlerLive() {
        List<FakeHandler> created = new ArrayList<>();
        LibassBridge.HandlerSlot<FakeHandler> slot = newSlot(created);

        FakeHandler firstRenderer = slot.acquireForRenderer();
        FakeHandler firstAdopted = slot.adoptForPlayer();
        assertSame(firstRenderer, firstAdopted);

        // Second player builds renderers before first player is released.
        FakeHandler secondRenderer = slot.acquireForRenderer();
        assertNotSame(firstAdopted, secondRenderer);
        assertSame(firstAdopted, slot.current());
        assertFalse(firstAdopted.retired);
        assertFalse(secondRenderer.retired);

        // Initializing the second player promotes its renderer's handler and retires the first.
        FakeHandler secondAdopted = slot.adoptForPlayer();
        assertSame(secondRenderer, secondAdopted);
        assertSame(secondAdopted, slot.current());
        assertTrue(firstAdopted.retired);
        assertFalse(secondAdopted.retired);
        assertEquals(2, created.size());
    }

    @Test
    public void releasingFirstPlayerAfterSecondBuildPromotesSecondRendererHandler() {
        List<FakeHandler> created = new ArrayList<>();
        LibassBridge.HandlerSlot<FakeHandler> slot = newSlot(created);

        FakeHandler first = slot.adoptForPlayer();
        FakeHandler secondRenderer = slot.acquireForRenderer();

        slot.releaseActivePlayer();
        assertTrue(first.retired);
        assertSame(secondRenderer, slot.current());
        assertFalse(secondRenderer.retired);

        FakeHandler secondAdopted = slot.adoptForPlayer();
        assertSame(secondRenderer, secondAdopted);
        assertFalse(secondAdopted.retired);
        assertEquals(2, created.size());
    }
}
