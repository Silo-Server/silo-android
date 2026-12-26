package org.siloserver.silo.libass;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.peerless2012.ass.Ass;
import io.github.peerless2012.ass.AssRender;
import io.github.peerless2012.ass.AssTrack;

/**
 * Stands in for the native side of ass-kt, whose Java classes and lock stay
 * real, and writes down every call that would crash libass.
 */
final class FakeLibass {
    /** Lets a test stop a native call half way. */
    static final class Gate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch opened = new CountDownLatch(1);

        void awaitReached() throws InterruptedException {
            if (!reached.await(10, TimeUnit.SECONDS)) throw new AssertionError("the native call never came");
        }

        void open() {
            opened.countDown();
        }

        void pass() {
            reached.countDown();
            try {
                if (!opened.await(10, TimeUnit.SECONDS)) crash("the test waited for a native call that waits for the test");
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        }
    }

    static final List<String> crashes = Collections.synchronizedList(new ArrayList<>());
    static final List<String> finalized = Collections.synchronizedList(new ArrayList<>());
    static volatile Gate fontScan;
    static volatile Gate trackRelease;
    static volatile boolean tracksFail;

    private static final Map<Long, String> live = new HashMap<>();
    private static final List<String> fonts = new ArrayList<>();
    private static final Map<Long, String> storageSizes = new HashMap<>();
    private static final Map<Long, String> frameSizes = new HashMap<>();
    private static final Map<Long, List<String>> lines = new HashMap<>();
    private static long lastPointer;
    private static int librariesMade;
    private static int renderersMade;
    private static volatile int test;

    static synchronized void reset() {
        crashes.clear();
        finalized.clear();
        fontScan = null;
        trackRelease = null;
        tracksFail = false;
        live.clear();
        fonts.clear();
        storageSizes.clear();
        frameSizes.clear();
        lines.clear();
        librariesMade = 0;
        renderersMade = 0;
        test += 1;
    }

    /** How many native objects of {@code kind} (library, renderer or track) are not freed. */
    static synchronized int live(String kind) {
        return Collections.frequency(live.values(), kind);
    }

    static synchronized int librariesMade() {
        return librariesMade;
    }

    static synchronized int renderersMade() {
        return renderersMade;
    }

    static synchronized List<String> fonts() {
        return new ArrayList<>(fonts);
    }

    /** The video size each renderer that isn't freed was told. */
    static synchronized List<String> storageSizes() {
        return new ArrayList<>(storageSizes.values());
    }

    /** The same for the size of the picture it draws. */
    static synchronized List<String> frameSizes() {
        return new ArrayList<>(frameSizes.values());
    }

    /** The text of each line a track has. */
    static synchronized List<String> lines(AssTrack track) {
        return new ArrayList<>(lines.getOrDefault(track.getNativeAssTrack(), Collections.emptyList()));
    }

    private static synchronized void addLine(long track, String line) {
        use(track);
        lines.computeIfAbsent(track, made -> new ArrayList<>()).add(line.substring(line.lastIndexOf(",,") + 2));
    }

    private static synchronized long make(String kind) {
        lastPointer += 1;
        live.put(lastPointer, kind);
        if (kind.equals("library")) librariesMade += 1;
        if (kind.equals("renderer")) renderersMade += 1;
        return lastPointer;
    }

    private static synchronized void free(long pointer) {
        String kind = live.remove(pointer);
        storageSizes.remove(pointer);
        frameSizes.remove(pointer);
        lines.remove(pointer);
        if (kind == null) crash("freed twice");
        if ("library".equals(kind) && live("renderer") + live("track") > 0) {
            crash("library freed under a renderer or a track");
        }
    }

    private static synchronized void use(long pointer) {
        if (!live.containsKey(pointer)) crash("used after it was freed");
    }

    private static void crash(String what) {
        crashes.add(what);
    }

    private static void pass(Gate gate) {
        if (gate != null) gate.pass();
    }

    @Implements(Ass.class)
    public static final class ShadowAss {
        @Implementation
        protected static long nativeAssInit() {
            return make("library");
        }

        @Implementation
        protected static void nativeAssAddFont(long library, String name, byte[] data) {
            synchronized (FakeLibass.class) {
                use(library);
                fonts.add(name);
            }
        }

        @Implementation
        protected static void nativeAssClearFont(long library) {
            synchronized (FakeLibass.class) {
                use(library);
                if (live("renderer") > 0) crash("fonts cleared under a renderer");
                fonts.clear();
            }
        }

        @Implementation
        protected static void nativeAssDeinit(long library) {
            free(library);
        }

        @Implementation
        protected void finalize() {
            // Not under test, and it would free an earlier test's library.
        }
    }

    @Implements(AssRender.class)
    public static final class ShadowAssRender {
        private final int madeIn = test;

        @Implementation
        protected static long nativeAssRenderInit(long library) {
            pass(fontScan);
            use(library);
            return make("renderer");
        }

        @Implementation
        protected static void nativeAssRenderSetStorageSize(long renderer, int width, int height) {
            synchronized (FakeLibass.class) {
                use(renderer);
                storageSizes.put(renderer, width + "x" + height);
            }
        }

        @Implementation
        protected static void nativeAssRenderSetFrameSize(long renderer, int width, int height) {
            synchronized (FakeLibass.class) {
                use(renderer);
                frameSizes.put(renderer, width + "x" + height);
            }
        }

        @Implementation
        protected static void nativeAssRenderDeinit(long renderer) {
            free(renderer);
        }

        @Implementation
        protected void finalize() {
            if (madeIn == test) finalized.add("renderer");
        }
    }

    @Implements(AssTrack.class)
    public static final class ShadowAssTrack {
        private final int madeIn = test;

        @Implementation
        protected static long nativeAssTrackInit(long library) {
            use(library);
            if (tracksFail) throw new OutOfMemoryError("no track");
            return make("track");
        }

        @Implementation
        protected static void nativeAssTrackReadBuffer(long track, byte[] data, int offset, int length) {
            use(track);
            for (String line : new String(data, offset, length, StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("Dialogue:")) addLine(track, line);
            }
        }

        @Implementation
        protected static void nativeAssTrackReadChunk(
                long track, long start, long duration, byte[] data, int offset, int length) {
            addLine(track, new String(data, offset, length, StandardCharsets.UTF_8));
        }

        @Implementation
        protected static void nativeAssTrackClearEvents(long track) {
            synchronized (FakeLibass.class) {
                use(track);
                lines.remove(track);
            }
        }

        @Implementation
        protected static void nativeAssTrackDeinit(long track) {
            pass(trackRelease);
            free(track);
        }

        @Implementation
        protected void finalize() {
            if (madeIn == test) finalized.add("track");
        }
    }

    private FakeLibass() {
    }
}
