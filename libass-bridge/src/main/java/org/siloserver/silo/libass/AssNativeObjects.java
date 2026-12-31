package org.siloserver.silo.libass;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Owns one player's native subtitle objects and frees them at a known moment,
 * on a thread of its own, instead of leaving them to the finalizer.
 *
 * ass-media drops a film's renderer and tracks without releasing them. ass-kt
 * then frees them in {@code finalize()}, under the one lock that drawing, the
 * system font scan and parsing hold, and Android kills an app whose finalizer
 * waits 10 seconds. {@code finalize()} takes that lock even for an object that
 * was released, so released objects stay referenced here for as long as their
 * library can still draw. They are small once their native part is gone.
 *
 * libass aborts when a renderer draws after its fonts were cleared, and tracks
 * must not outlive their library. So no renderer or track may exist that isn't
 * owned here when either is freed:
 * <ul>
 *   <li>Creating and freeing take turns, and a creation starts by freeing what
 *       is left of the last film.</li>
 *   <li>ass-media drops its objects when it handles a player event. An event
 *       that comes during a creation is handled right after it, by the thread
 *       that created, once the new objects are owned.</li>
 * </ul>
 * The main thread waits neither for a creation nor for anything being freed.
 */
final class AssNativeObjects {
    private static final class Owned {
        final Object object;
        final Runnable release;

        Owned(Object object, Runnable release) {
            this.object = object;
            this.release = release;
        }
    }

    /** Held while objects are created or freed. Taken before this object's own lock. */
    private final Object nativeWork = new Object();
    private final Map<Object, Owned> film = new LinkedHashMap<>();
    private final List<Object> released = new ArrayList<>();
    private final Queue<Runnable> toFree = new ArrayDeque<>();
    private final Queue<Runnable> waitingEvents = new ArrayDeque<>();
    private boolean creating;

    /**
     * Runs {@code creation}, which hands every object it creates to {@link #own},
     * or returns null if it is not {@code wanted} any more when its turn comes.
     */
    <T> T create(BooleanSupplier wanted, Supplier<T> creation) {
        synchronized (nativeWork) {
            synchronized (this) {
                if (!wanted.getAsBoolean()) return null;
                creating = true;
            }
            try {
                free();
                return creation.get();
            } finally {
                handleWaitingEvents();
            }
        }
    }

    /** One that fails doesn't stop the ones behind it. Its error is thrown after them. */
    private synchronized void handleWaitingEvents() {
        creating = false;
        RuntimeException failure = null;
        for (Runnable event = waitingEvents.poll(); event != null; event = waitingEvents.poll()) {
            try {
                event.run();
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    /**
     * Takes over an object during a creation. One that replaces another, as
     * when two files of a film use the same track id, frees the other.
     */
    void own(Object key, Object object, Runnable release) {
        Owned replaced = film.put(key, new Owned(object, release));
        if (replaced != null && replaced.object != object) {
            released.add(replaced.object);
            replaced.release.run();
        }
    }

    /** Runs {@code work} once the last film is freed. Nothing is created or freed meanwhile. */
    boolean afterFreeing(BooleanSupplier work) {
        synchronized (nativeWork) {
            free();
            return work.getAsBoolean();
        }
    }

    /** Handles a player event now, or right after the creation that is going on. */
    synchronized void handleEvent(Runnable event) {
        if (creating) {
            waitingEvents.add(event);
        } else {
            event.run();
        }
    }

    /** For use in an event: frees everything the film owns and then runs {@code last}, on another thread. */
    synchronized void endFilm(Runnable last) {
        for (Owned owned : film.values()) {
            released.add(owned.object);
            toFree.add(owned.release);
        }
        film.clear();
        toFree.add(last);
        new Thread(this::free, "SiloAssRelease").start();
    }

    private void free() {
        synchronized (nativeWork) {
            for (Runnable work = nextToFree(); work != null; work = nextToFree()) {
                work.run();
            }
        }
    }

    private synchronized Runnable nextToFree() {
        return toFree.poll();
    }
}
