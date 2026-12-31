package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand-overs between threads that only go wrong in a moment too short to stage.
 * The rest is tested through the bridge in {@link LibassBridgeFilmTest}.
 */
public final class AssNativeObjectsTest {
    private final AtomicInteger done = new AtomicInteger();

    @Test
    public void anEndedFilmIsHandedOverOnce() {
        AssNativeObjects objects = new AssNativeObjects();
        ownTracks(objects, 1);

        objects.endFilm(() -> { });
        objects.endFilm(() -> { });
        objects.afterFreeing(() -> true);

        assertEquals(1, done.get());
    }

    @Test
    public void anEventThatFailsDoesNotLoseTheOnesBehindIt() {
        AssNativeObjects objects = new AssNativeObjects();
        IllegalStateException failure = new IllegalStateException();
        List<String> handled = new ArrayList<>();
        try {
            objects.create(() -> true, () -> {
                objects.handleEvent(() -> handled.add("first"));
                objects.handleEvent(() -> {
                    throw failure;
                });
                objects.handleEvent(() -> handled.add("last"));
                return null;
            });
            fail();
        } catch (IllegalStateException thrown) {
            assertSame(failure, thrown);
        }
        assertEquals(Arrays.asList("first", "last"), handled);
    }

    @Test
    public void anEventAtTheEndOfACreationIsHandledOnce() throws Exception {
        int rounds = 100_000;
        AssNativeObjects[] objects = new AssNativeObjects[rounds];
        for (int round = 0; round < rounds; round++) objects[round] = new AssNativeObjects();

        together(
                round -> objects[round].create(() -> true, () -> null),
                round -> objects[round].handleEvent(done::incrementAndGet),
                rounds
        );

        assertEquals(rounds, done.get());
    }

    @Test
    public void nothingIsLostWhenAFilmEndsWhileTheLastOneIsFreed() throws Exception {
        int rounds = 2_000;
        int tracks = 40;
        AssNativeObjects[] objects = new AssNativeObjects[rounds];
        for (int round = 0; round < rounds; round++) {
            objects[round] = new AssNativeObjects();
            ownTracks(objects[round], tracks);
        }

        together(
                round -> objects[round].handleEvent(() -> objects[round].endFilm(() -> { })),
                round -> {
                    for (int turn = 0; turn < 20; turn++) objects[round].afterFreeing(() -> true);
                },
                rounds
        );
        for (AssNativeObjects each : objects) each.afterFreeing(() -> true);

        assertEquals(rounds * tracks, done.get());
    }

    private interface Step {
        void run(int round);
    }

    private void ownTracks(AssNativeObjects objects, int count) {
        objects.create(() -> true, () -> {
            for (int track = 0; track < count; track++) {
                objects.own(track, new Object(), done::incrementAndGet);
            }
            return null;
        });
    }

    /** Runs both steps of a round at the same time, on two threads. */
    private static void together(Step loader, Step main, int rounds) throws Exception {
        AtomicInteger arrived = new AtomicInteger();
        Thread other = new Thread(() -> run(loader, rounds, arrived), "loader");
        Throwable[] failure = new Throwable[1];
        other.setUncaughtExceptionHandler((thread, error) -> {
            failure[0] = error;
            arrived.set(Integer.MAX_VALUE / 2);
        });
        other.start();
        run(main, rounds, arrived);
        other.join();
        assertEquals(null, failure[0]);
    }

    private static void run(Step step, int rounds, AtomicInteger arrived) {
        for (int round = 0; round < rounds; round++) {
            arrived.incrementAndGet();
            while (arrived.get() < 2 * (round + 1)) Thread.onSpinWait();
            step.run(round);
        }
    }
}
