package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.os.Looper;
import android.view.ViewGroup;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Size;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.ui.SubtitleView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import io.github.peerless2012.ass.media.AssHandler;

/**
 * What happens to a film's native subtitle objects, from the Matroska bytes and
 * the player's events down to the calls libass gets. The test runs on the main
 * thread, films load on their own.
 */
@UnstableApi
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        instrumentedPackages = "io.github.peerless2012.ass",
        shadows = {
                FakeLibass.ShadowAss.class,
                FakeLibass.ShadowAssRender.class,
                FakeLibass.ShadowAssTrack.class,
                LibassBridgeFilmTest.SlowFilmChange.class
        }
)
public final class LibassBridgeFilmTest {
    /** Lets a test stop a film change after the new film's fonts are welcome, before the old ones are to be cleared. */
    @Implements(AssHandler.class)
    public static final class SlowFilmChange {
        static volatile FakeLibass.Gate gate;

        @RealObject
        private AssHandler handler;

        @Implementation
        protected void setVideoSize(int width, int height) {
            FakeLibass.Gate now = gate;
            if (now != null && width == 0) now.pass();
            Shadow.directlyOn(handler, AssHandler.class, "setVideoSize",
                    ClassParameter.from(int.class, width), ClassParameter.from(int.class, height));
        }
    }

    /** What a player makes for one {@code setMediaItem}. It keeps the source for as long as it plays it. */
    private final class Mount {
        final MediaItem item;
        final MediaSource source;
        LibassBridge.Film film;
        SubtitleParser.Factory parsers;
        volatile boolean canceled;

        Mount(MediaItem item) {
            this.item = item;
            source = bridge.mount(film -> {
                this.film = film;
                parsers = bridge.newParserFactory(film);
                return new ProgressiveMediaSource.Factory(() -> new ByteArrayDataSource(new byte[1]))
                        .createMediaSource(item);
            });
        }

        /** Reads the film's main file the way Media3's loader does, one sample at a time. */
        Thread load(MatroskaFile file) {
            return start(() -> {
                Extractor extractor = extractors(film, parsers).createExtractors()[0];
                byte[] bytes = file.bytes();
                ByteArrayDataSource source = new ByteArrayDataSource(bytes);
                try {
                    source.open(new DataSpec(android.net.Uri.EMPTY));
                    extractor.init(new DiscardingOutput());
                    DefaultExtractorInput input = new DefaultExtractorInput(source, 0, bytes.length);
                    int result = Extractor.RESULT_CONTINUE;
                    while (result == Extractor.RESULT_CONTINUE && !canceled) {
                        result = extractor.read(input, new PositionHolder());
                    }
                } catch (IOException error) {
                    throw new AssertionError(error);
                }
            });
        }

        Sidecar sidecar(String id) {
            return new Sidecar(bridge.newParserFactory(film), id);
        }
    }

    /** One styled sidecar file of a film. */
    private static final class Sidecar {
        private final SubtitleParser.Factory parsers;
        private final String id;

        Sidecar(SubtitleParser.Factory parsers, String id) {
            this.parsers = parsers;
            this.id = id;
        }

        SubtitleParser parser() {
            return parsers.create(styled(id));
        }

        Thread load(String... lines) {
            return start(() -> parse(parser(), lines));
        }

        /** Returns what Media3 gets to show. */
        static List<CuesWithTiming> parse(SubtitleParser parser, String... lines) {
            StringBuilder file = new StringBuilder("[Script Info]\n\n[Events]\n"
                    + "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
            for (String line : lines) {
                file.append("Dialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,").append(line).append('\n');
            }
            byte[] bytes = file.toString().getBytes(StandardCharsets.UTF_8);
            List<CuesWithTiming> cues = new ArrayList<>();
            parser.parse(bytes, 0, bytes.length, SubtitleParser.OutputOptions.allCues(), cues::add);
            return cues;
        }
    }

    private final List<Player.Listener> listeners = new ArrayList<>();
    private LibassBridge bridge;
    private ExoPlayer player;
    private AssHandler assHandler;
    /** The film the player shows. */
    private Mount shown;
    private int itemsMade;

    @Before
    public void setUp() {
        FakeLibass.reset();
        SlowFilmChange.gate = null;
        ShadowBuild.setSupportedAbis(new String[] {"arm64-v8a"});
        bridge = new LibassBridge(true);
        player = newPlayer();
        bridge.initialize(player);
        changeFilm();
    }

    @After
    public void nothingWouldHaveCrashed() throws Exception {
        // What a test leaves is freed on another thread, which must not go on during the next test.
        bridge.releasePlayer(player);
        await(() -> FakeLibass.live("library") == 0);
        assertEquals(Collections.emptyList(), FakeLibass.crashes);
    }

    @Test
    public void aFilmChangeFreesTheOldFilmWithoutTheMainThreadOrTheFinalizer() throws Exception {
        join(shown.load(new MatroskaFile().font("old.ttf").styledTracks(2)));
        assertEquals("1 renderer, 2 tracks", liveObjects());

        FakeLibass.Gate release = new FakeLibass.Gate();
        FakeLibass.trackRelease = release;
        changeFilm();
        release.awaitReached();
        Thread next = shown.load(new MatroskaFile().font("next.ttf").styledTracks(1));
        awaitBlocked(next);
        release.open();
        join(next);

        assertEquals("1 renderer, 1 tracks", liveObjects());
        assertEquals(Collections.singletonList("next.ttf"), FakeLibass.fonts());
        System.gc();
        System.runFinalization();
        assertEquals(Collections.emptyList(), FakeLibass.finalized);
    }

    /** Repeated, as the next film and the thread that frees the old one race for the first turn. */
    @Test
    public void aFilmChangeWhileItsRendererIsMadeLeavesNothingToTheNextFilm() throws Exception {
        for (int round = 0; round < 40; round++) {
            boolean nextHasFont = round % 2 == 0;
            FakeLibass.Gate scan = new FakeLibass.Gate();
            FakeLibass.fontScan = scan;
            Thread old = shown.load(new MatroskaFile().size(640, 360).font("old.ttf").styledTracks(1));
            scan.awaitReached();
            changeFilm();
            MatroskaFile film = new MatroskaFile().size(1920, 1080);
            Thread next = shown.load((nextHasFont ? film.font("next.ttf") : film).styledTracks(1));
            awaitBlocked(next);
            scan.open();
            join(old);
            join(next);

            await(() -> liveObjects().equals("1 renderer, 1 tracks"));
            assertEquals(nextHasFont ? Arrays.asList("next.ttf") : Collections.emptyList(), FakeLibass.fonts());
            if (!nextHasFont) assertEquals(Arrays.asList("1920x1080"), FakeLibass.storageSizes());
            changeFilm();
        }
    }

    @Test
    public void theNextFilmsFontIsNotClearedWithTheOldOnes() throws Exception {
        join(shown.load(new MatroskaFile().font("old.ttf").styledTracks(1)));
        SlowFilmChange.gate = new FakeLibass.Gate();
        Mount film = new Mount(newItem());
        Thread change = start(() -> show(film));
        SlowFilmChange.gate.awaitReached();
        Thread next = film.load(new MatroskaFile().font("next.ttf").styledTracks(1));
        next.join(200);
        SlowFilmChange.gate.open();
        join(change);
        join(next);

        await(() -> liveObjects().equals("1 renderer, 1 tracks"));
        assertEquals(Arrays.asList("next.ttf"), FakeLibass.fonts());
    }

    /** The old film's loaders go on before, during and after its change, next to the new one's. */
    @Test
    public void filmChangesAtAnyMomentNeverCrashLibass() throws Exception {
        Random random = new Random(1);
        for (int round = 0; round < 300; round++) {
            List<Thread> loaders = new ArrayList<>();
            for (String line : new String[] {"old", "next"}) {
                MatroskaFile film = new MatroskaFile().font(line).styledTracks(7);
                loaders.add(shown.load(line.equals("next") ? film.styledTrack(line) : film.styledTracks(1)));
                loaders.add(shown.sidecar("a").load(line));
                loaders.add(shown.sidecar("b").load(line));
                if (line.equals("next")) break;
                long until = System.nanoTime() + random.nextInt(1_500_000);
                while (System.nanoTime() < until) Thread.onSpinWait();
                changeFilm();
            }
            for (Thread loader : loaders) join(loader);
            for (String id : new String[] {"9", "a", "b"}) assertEquals(Arrays.asList("next"), linesOf(id));
            assertEquals("1 renderer, 10 tracks", liveObjects());
            assertEquals(Arrays.asList("next"), FakeLibass.fonts());
            changeFilm();
        }
        await(() -> liveObjects().equals("0 renderer, 0 tracks") && FakeLibass.fonts().isEmpty());
    }

    @Test
    public void closingThePlayerWhileARendererIsMadeFreesTheLibraryLast() throws Exception {
        FakeLibass.fontScan = new FakeLibass.Gate();
        FakeLibass.trackRelease = new FakeLibass.Gate();
        SubtitleParser.Factory parsers = shown.parsers;
        List<SubtitleParser> made = Collections.synchronizedList(new ArrayList<>());
        Thread first = start(() -> made.add(parsers.create(styled("1"))));
        FakeLibass.fontScan.awaitReached();
        Thread second = start(() -> made.add(parsers.create(styled("2"))));
        awaitBlocked(second);
        bridge.releasePlayer(player);
        FakeLibass.fontScan.open();
        join(first);
        FakeLibass.trackRelease.awaitReached();
        // The second loader must not go on while the first one's track is being freed.
        second.join(100);
        FakeLibass.trackRelease.open();
        join(second);

        await(() -> FakeLibass.live("library") == 0);
        assertEquals("0 renderer, 0 tracks", liveObjects());
        for (SubtitleParser parser : made) Sidecar.parse(parser, "late");
    }

    /** A library made after the close would have nobody left to free it. */
    @Test
    public void aLoaderThatWaitsWhileThePlayerIsClosedDoesNotStartLibass() throws Exception {
        Thread fonts;
        Thread styled;
        Thread close;
        synchronized (assHandler) {
            fonts = shown.load(new MatroskaFile().font("film.ttf"));
            awaitBlocked(fonts);
            styled = start(() -> shown.parsers.create(styled("1")));
            awaitBlocked(styled);
            close = start(() -> bridge.releasePlayer(player));
            awaitBlocked(close);
        }
        join(fonts);
        join(styled);
        join(close);
        assertEquals(0, FakeLibass.librariesMade());
    }

    /** The old film's loaders wait for its first renderer, and get their turn before or after the next film's. */
    @Test
    public void loadersOfAnOldFilmLeaveTheNextFilmsSubtitlesAlone() throws Exception {
        for (int round = 0; round < 20; round++) {
            FakeLibass.fontScan = new FakeLibass.Gate();
            List<Thread> loaders = new ArrayList<>();
            loaders.add(shown.load(new MatroskaFile().styledTrack("old").styledTracks(7)));
            FakeLibass.fontScan.awaitReached();
            loaders.add(shown.sidecar("a").load("old"));
            loaders.add(shown.sidecar("b").load("old"));
            for (Thread loader : loaders.subList(1, 3)) awaitBlocked(loader);
            changeFilm();
            loaders.add(shown.load(new MatroskaFile().styledTrack("next").styledTrack("next", "last")));
            loaders.add(shown.sidecar("a").load("next"));
            loaders.add(shown.sidecar("b").load("next", "last"));
            for (Thread loader : loaders.subList(3, 6)) awaitBlocked(loader);
            FakeLibass.fontScan.open();
            for (Thread loader : loaders) join(loader);

            assertEquals(Arrays.asList("next"), linesOf("2"));
            assertEquals(Arrays.asList("next", "last"), linesOf("3"));
            assertEquals(Arrays.asList("next"), linesOf("a"));
            assertEquals(Arrays.asList("next", "last"), linesOf("b"));
            await(() -> liveObjects().equals("1 renderer, 4 tracks"));
            changeFilm();
        }
    }

    /** The player announces the next film before it cancels the old one's loaders. */
    @Test
    public void aLoaderThatAsksAfterItsFilmWasReplacedGetsPlainText() throws Exception {
        Mount old = shown;
        changeFilm();
        join(shown.load(new MatroskaFile().font("next.ttf").styledTrack("next")));
        join(shown.sidecar("a").load("next"));

        old.canceled = false;
        join(old.load(new MatroskaFile().font("old.ttf").styledTrack("old").styledTracks(3)));
        assertEquals(1, Sidecar.parse(old.sidecar("a").parser(), "old").size());

        assertEquals(Arrays.asList("next"), linesOf("2"));
        assertEquals(Arrays.asList("next"), linesOf("a"));
        assertEquals("1 renderer, 2 tracks", liveObjects());
        assertEquals(Arrays.asList("next.ttf"), FakeLibass.fonts());
    }

    @Test
    public void aLoaderFasterThanTheAnnouncementOfItsFilmWaitsForIt() throws Exception {
        join(shown.sidecar("a").load("old"));
        Mount next = new Mount(newItem());
        Thread film = next.load(new MatroskaFile().font("next.ttf").styledTrack("next"));
        Thread sidecar = next.sidecar("a").load("next");
        awaitWaiting(film);
        awaitWaiting(sidecar);
        assertEquals(Arrays.asList("old"), linesOf("a"));

        show(next);
        join(film);
        join(sidecar);

        assertEquals(Arrays.asList("next"), linesOf("a"));
        assertEquals(Arrays.asList("next"), linesOf("2"));
        assertEquals("1 renderer, 2 tracks", liveObjects());
        assertEquals(Arrays.asList("next.ttf"), FakeLibass.fonts());
    }

    /** As the next film of a playlist is. */
    @Test
    public void aPreloadedFilmKeepsPlainTextAndLeavesTheShownOneAlone() throws Exception {
        join(shown.load(new MatroskaFile().font("shown.ttf").styledTrack("shown")));
        join(shown.sidecar("a").load("shown"));
        Mount next = new Mount(newItem());
        Thread film = next.load(new MatroskaFile().font("next.ttf").styledTrack("next"));
        awaitWaiting(film);
        ShadowLooper.idleMainLooper();
        join(film);
        assertEquals(1, Sidecar.parse(next.sidecar("a").parser(), "next").size());

        assertEquals(Arrays.asList("shown"), linesOf("2"));
        assertEquals(Arrays.asList("shown"), linesOf("a"));
        assertEquals("1 renderer, 2 tracks", liveObjects());
        assertEquals(Arrays.asList("shown.ttf"), FakeLibass.fonts());

        show(next);
        assertEquals(1, Sidecar.parse(next.sidecar("a").parser(), "next").size());
        await(() -> liveObjects().equals("0 renderer, 0 tracks"));
    }

    /** As when the viewer goes back in a playlist. */
    @Test
    public void aFilmThatComesBackGetsItsSubtitlesAgain() throws Exception {
        Mount first = shown;
        Sidecar sidecar = first.sidecar("a");
        join(sidecar.load("line"));
        changeFilm();
        show(first);
        join(sidecar.load("line"));
        assertEquals(Arrays.asList("line"), linesOf("a"));
        await(() -> liveObjects().equals("1 renderer, 1 tracks"));
    }

    @Test
    public void closingThePlayerEndsTheWaitForAnAnnouncement() throws Exception {
        Thread loader = new Mount(newItem()).load(new MatroskaFile().styledTracks(1));
        awaitWaiting(loader);
        bridge.releasePlayer(player);
        join(loader);
        assertEquals(0, FakeLibass.librariesMade());
    }

    /** Media3 cancels a loader with an interrupt, which the loader's next read has to see. */
    @Test
    public void cancelingALoaderEndsItsWaitForAnAnnouncement() throws Exception {
        Sidecar sidecar = new Mount(newItem()).sidecar("a");
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread loader = start(() -> {
            sidecar.parser();
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        awaitWaiting(loader);
        loader.interrupt();
        join(loader);
        assertTrue(interrupted.get());
        assertEquals(0, FakeLibass.librariesMade());
    }

    /** Recovering a lost picture stops the player and prepares it again. The canceled loaders go on for a moment. */
    @Test
    public void loadingTheSameFilmAgainGoesOnWithItsTracks() throws Exception {
        MatroskaFile film = new MatroskaFile().styledTracks(3);
        for (int prepared = 0; prepared < 4; prepared++) join(shown.load(film));
        assertEquals("1 renderer, 3 tracks", liveObjects());

        Sidecar sidecar = shown.sidecar("a");
        Sidecar.parse(sidecar.parser(), "first", "last");
        // A canceled loader can get its turn after the new one.
        SubtitleParser canceled = sidecar.parser();
        assertEquals(Arrays.asList("first", "last"), linesOf("a"));
        Sidecar.parse(canceled, "first", "last");
        assertEquals(Arrays.asList("first", "last"), linesOf("a"));
        assertEquals("1 renderer, 4 tracks", liveObjects());
    }

    /** The server's font bundle loads beside a sidecar, on a thread of its own. */
    @Test
    public void bundledFontsGoToTheirOwnFilmOnly() throws Exception {
        join(shown.sidecar("a").load("old"));
        LibassBridge.FontReceiver old = bridge.fontReceiver(shown.film);
        assertTrue(old.addFont("old.ttf", new byte[] {1}));
        assertEquals(Arrays.asList("old.ttf"), FakeLibass.fonts());

        changeFilm();
        join(shown.sidecar("a").load("next"));
        assertFalse(old.addFont("late.ttf", new byte[] {2}));
        assertTrue(bridge.fontReceiver(shown.film).addFont("next.ttf", new byte[] {3}));
        assertEquals(Arrays.asList("next.ttf"), FakeLibass.fonts());
    }

    /** Silo does this to apply a subtitle offset. */
    @Test
    public void theSameItemMountedAgainIsAnotherFilm() throws Exception {
        Mount old = shown;
        join(old.load(new MatroskaFile().font("a.ttf").styledTrack("before")));
        show(new Mount(old.item));
        join(shown.load(new MatroskaFile().font("a.ttf").styledTrack("after")));
        old.canceled = false;
        join(old.load(new MatroskaFile().font("a.ttf").styledTrack("late")));

        assertEquals(Arrays.asList("after"), linesOf("2"));
        assertEquals("1 renderer, 1 tracks", liveObjects());
        assertEquals(Arrays.asList("a.ttf"), FakeLibass.fonts());
    }

    @Test
    public void aRepeatedFilmKeepsItsSubtitles() throws Exception {
        join(shown.load(new MatroskaFile().font("a.ttf").styledTrack("line")));
        announce(shown.item, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT);
        join(shown.sidecar("a").load("line"));

        assertEquals(Arrays.asList("line"), linesOf("2"));
        assertEquals("1 renderer, 2 tracks", liveObjects());
        assertEquals(Arrays.asList("a.ttf"), FakeLibass.fonts());
    }

    @Test
    public void anEmptiedPlayerFreesTheFilm() throws Exception {
        join(shown.load(new MatroskaFile().font("a.ttf").styledTracks(1)));
        announce(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED);
        await(() -> liveObjects().equals("0 renderer, 0 tracks") && FakeLibass.fonts().isEmpty());
    }

    /** Nothing would free its tracks before the next film. */
    @Test
    public void aLoaderThatAsksAfterThePlayerWasEmptiedGetsPlainText() throws Exception {
        announce(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED);
        join(shown.load(new MatroskaFile().font("a.ttf").styledTracks(1)));
        assertEquals(1, Sidecar.parse(shown.sidecar("a").parser(), "late").size());
        assertEquals(0, FakeLibass.librariesMade());
    }

    /** ass-media can show only one of them. */
    @Test
    public void ofTwoFilesWithOneTrackIdTheLaterOneIsShown() throws Exception {
        SubtitleParser first = shown.sidecar("a").parser();
        SubtitleParser second = shown.sidecar("a").parser();
        Sidecar.parse(second, "second");
        Sidecar.parse(first, "first");
        assertEquals(Arrays.asList("second"), linesOf("a"));
        assertEquals("1 renderer, 1 tracks", liveObjects());
    }

    /** ass-media keeps its tracks by id. */
    @Test
    public void aTrackWithoutAnIdGetsPlainText() {
        assertEquals(1, Sidecar.parse(shown.sidecar(null).parser(), "line").size());
        assertEquals(0, FakeLibass.librariesMade());
    }

    @Test
    public void aTrackThatFailsLeavesNoRendererBehind() throws Exception {
        FakeLibass.tracksFail = true;
        assertThrows(OutOfMemoryError.class, () -> shown.sidecar("a").parser());
        assertEquals("1 renderer, 0 tracks", liveObjects());
        changeFilm();
        await(() -> liveObjects().equals("0 renderer, 0 tracks"));
    }

    @Test
    public void playerEventsDuringACreationAreHandledAfterItInOrder() throws Exception {
        for (boolean fails : new boolean[] {false, true}) {
            FakeLibass.tracksFail = fails;
            FakeLibass.fontScan = new FakeLibass.Gate();
            Sidecar sidecar = shown.sidecar("a");
            Thread loader = start(() -> {
                try {
                    sidecar.parser();
                } catch (OutOfMemoryError failed) {
                    assertTrue(fails);
                }
            });
            FakeLibass.fontScan.awaitReached();
            for (Player.Listener listener : listeners) {
                listener.onSurfaceSizeChanged(640, 360);
                listener.onVideoSizeChanged(new VideoSize(720, 576));
                listener.onSurfaceSizeChanged(1280, 720);
                listener.onTracksChanged(selected(new Format.Builder()
                        .setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).setHeight(1080).build()));
            }
            assertEquals(Size.ZERO, assHandler.getSurfaceSize());
            assertEquals(Size.ZERO, assHandler.getVideoSize());
            FakeLibass.fontScan.open();
            join(loader);
            assertEquals(new Size(1280, 720), assHandler.getSurfaceSize());
            assertEquals(new Size(1920, 1080), assHandler.getVideoSize());

            for (Player.Listener listener : listeners) listener.onSurfaceSizeChanged(0, 0);
            changeFilm();
            await(() -> liveObjects().equals("0 renderer, 0 tracks"));
        }
    }

    /** AssHandler sizes the picture to the surface. Silo's subtitle box can be smaller. */
    @Test
    public void choosingATrackSizesThePictureToTheSubtitleBox() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        SubtitleView host = new SubtitleView(activity);
        activity.setContentView(host, new ViewGroup.LayoutParams(640, 360));
        bridge.attachTo(host);
        ShadowLooper.idleMainLooper();
        for (Player.Listener listener : listeners) listener.onSurfaceSizeChanged(1920, 1080);
        join(shown.sidecar("a").load("line"));

        linesOf("a");
        assertEquals(Arrays.asList("1920x1080"), FakeLibass.frameSizes());
        ShadowLooper.idleMainLooper();
        assertEquals(Arrays.asList("640x360"), FakeLibass.frameSizes());
    }

    /** The rest of this class only imitates how the player makes, announces and prepares a film. */
    @Test
    public void aRealPlayersFilmsGetTheirSubtitles() throws Exception {
        LibassBridge bridge = new LibassBridge(true);
        Map<String, MatroskaFile> files = new HashMap<>();
        files.put("film:1", new MatroskaFile().font("1.ttf").styledTracks(2));
        files.put("film:2", new MatroskaFile().font("2.ttf").styledTracks(1));
        ExoPlayer real = new ExoPlayer.Builder(RuntimeEnvironment.getApplication())
                .setMediaSourceFactory(new RealSources(bridge, files))
                .build();
        bridge.initialize(real);

        real.setMediaItem(MediaItem.fromUri("film:1"));
        real.prepare();
        await(() -> liveObjects().equals("1 renderer, 2 tracks"));
        real.setMediaItem(MediaItem.fromUri("film:2"));
        // The renderer tells the films apart. The first one also has a single
        // track for a moment, while its two are freed.
        await(() -> FakeLibass.renderersMade() == 2 && liveObjects().equals("1 renderer, 1 tracks"));
        assertEquals(Arrays.asList("2.ttf"), FakeLibass.fonts());

        real.setMediaItem(real.getMediaItemAt(0));
        await(() -> FakeLibass.renderersMade() == 3 && liveObjects().equals("1 renderer, 1 tracks"));
        real.stop();
        real.prepare();
        real.setMediaItem(MediaItem.fromUri("film:1"));
        await(() -> liveObjects().equals("1 renderer, 2 tracks"));

        real.release();
        bridge.releasePlayer(real);
        await(() -> FakeLibass.live("library") == 0);
    }

    private static final class RealSources implements MediaSource.Factory {
        private final LibassBridge bridge;
        private final Map<String, MatroskaFile> files;

        RealSources(LibassBridge bridge, Map<String, MatroskaFile> files) {
            this.bridge = bridge;
            this.files = files;
        }

        @Override
        public MediaSource createMediaSource(MediaItem item) {
            byte[] file = files.get(item.localConfiguration.uri.toString()).bytes();
            return bridge.mount(film -> new ProgressiveMediaSource.Factory(
                    () -> new ByteArrayDataSource(file), extractors(bridge, film, bridge.newParserFactory(film))
            ).createMediaSource(item));
        }

        @Override
        public MediaSource.Factory setDrmSessionManagerProvider(DrmSessionManagerProvider provider) {
            return this;
        }

        @Override
        public MediaSource.Factory setLoadErrorHandlingPolicy(LoadErrorHandlingPolicy policy) {
            return this;
        }

        @Override
        public int[] getSupportedTypes() {
            return new int[] {C.CONTENT_TYPE_OTHER};
        }
    }

    @Test
    public void aFilmWithoutStyledSubtitlesDoesNotWaitForTheLastFilm() throws Exception {
        join(shown.load(new MatroskaFile().styledTracks(1)));
        FakeLibass.Gate release = new FakeLibass.Gate();
        FakeLibass.trackRelease = release;
        changeFilm();
        release.awaitReached();

        join(shown.load(new MatroskaFile().plainTrack()));
        assertEquals("1 renderer, 1 tracks", liveObjects());
        release.open();
        await(() -> liveObjects().equals("0 renderer, 0 tracks"));
    }

    @Test
    public void fontsAloneDoNotStartLibass() throws Exception {
        join(shown.load(new MatroskaFile().font("unused.ttf").plainTrack()));
        changeFilm();
        join(shown.load(new MatroskaFile().font("unused.ttf").plainTrack()));
        assertEquals(0, FakeLibass.librariesMade());
    }

    /** AssHandler doesn't listen to the player itself, so an event it learns to handle has to be passed on here. */
    @Test
    public void everyPlayerEventAssHandlerHandlesIsPassedOn() {
        assertEquals(1, listeners.size());
        assertFalse(listeners.get(0) instanceof AssHandler);
        assertEquals(playerEvents(AssHandler.class), playerEvents(listeners.get(0).getClass()));
    }

    private static Set<String> playerEvents(Class<?> type) {
        Set<String> events = new TreeSet<>();
        for (Method event : Player.Listener.class.getMethods()) {
            for (Method declared : type.getDeclaredMethods()) {
                if (declared.getName().equals(event.getName())
                        && Arrays.equals(declared.getParameterTypes(), event.getParameterTypes())) {
                    events.add(event.toString());
                }
            }
        }
        assertTrue(events.size() > 1);
        return events;
    }

    private void changeFilm() {
        show(new Mount(newItem()));
    }

    private MediaItem newItem() {
        itemsMade += 1;
        return MediaItem.fromUri("film:" + itemsMade);
    }

    private void show(Mount next) {
        Mount replaced = shown;
        shown = next;
        announce(next.item, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED);
        if (replaced != null) replaced.canceled = true;
    }

    private void announce(MediaItem item, int reason) {
        for (Player.Listener listener : listeners) listener.onMediaItemTransition(item, reason);
    }

    /** What libass would draw once the viewer chose the track. */
    private List<String> linesOf(String trackId) {
        for (Player.Listener listener : listeners) listener.onTracksChanged(selected(styled(trackId)));
        return FakeLibass.lines(assHandler.getTrack());
    }

    private static Tracks selected(Format format) {
        return new Tracks(Collections.singletonList(new Tracks.Group(
                new TrackGroup(format), false, new int[] {C.FORMAT_HANDLED}, new boolean[] {true})));
    }

    private static String liveObjects() {
        return FakeLibass.live("renderer") + " renderer, " + FakeLibass.live("track") + " tracks";
    }

    private static Format styled(String id) {
        return new Format.Builder().setId(id).setSampleMimeType(MimeTypes.TEXT_SSA).build();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        for (int tries = 0; !condition.getAsBoolean(); tries++) {
            assertTrue("still " + liveObjects() + ", fonts " + FakeLibass.fonts(), tries < 1_000);
            ShadowLooper.idleMainLooper();
            Thread.sleep(5);
        }
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        awaitState(thread, Thread.State.BLOCKED);
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        awaitState(thread, Thread.State.WAITING);
    }

    /**
     * Runs no messages of the main looper meanwhile. They would end the wait
     * for a film's announcement, or wait for a lock that the thread holds.
     */
    private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
        for (int tries = 0; thread.getState() != state; tries++) {
            assertTrue("" + thread.getState(), tries < 1_000);
            Thread.sleep(5);
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(10_000);
        assertFalse("a loader never ended", thread.isAlive());
    }

    private static Thread start(Runnable work) {
        Thread thread = new Thread(work, "loader");
        thread.setUncaughtExceptionHandler((loader, error) -> FakeLibass.crashes.add(error.toString()));
        thread.start();
        return thread;
    }

    private ExtractorsFactory extractors(LibassBridge.Film film, SubtitleParser.Factory parsers) {
        return extractors(bridge, film, parsers);
    }

    private static ExtractorsFactory extractors(
            LibassBridge bridge, LibassBridge.Film film, SubtitleParser.Factory parsers) {
        return bridge.wrapExtractors(
                film, () -> new Extractor[] {new MatroskaExtractor(parsers)}, parsers);
    }

    private ExoPlayer newPlayer() {
        return (ExoPlayer) Proxy.newProxyInstance(
                ExoPlayer.class.getClassLoader(),
                new Class<?>[] {ExoPlayer.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "addListener" -> {
                        listeners.add((Player.Listener) arguments[0]);
                        if (arguments[0] instanceof AssHandler handler) assHandler = handler;
                        yield null;
                    }
                    case "removeListener" -> {
                        listeners.remove(arguments[0]);
                        yield null;
                    }
                    case "getApplicationLooper" -> Looper.getMainLooper();
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static final class DiscardingOutput implements ExtractorOutput {
        @Override
        public TrackOutput track(int id, int type) {
            return new DiscardingTrackOutput();
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
        }
    }
}
