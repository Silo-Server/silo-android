# Silo Android — Feature List

A detailed inventory of what the Android **phone** and **TV** clients do today. Legend:

- ✅ implemented
- 🟡 partial / basic ("bones-level") — works but slated for improvement
- 🚧 planned (design/plan exists, not built)
- 🧪 experimental — built, behind Settings → Experimental
- ➖ not present on this platform (by design or not yet built)

File pointers are repository-relative.

> **Important exposure note:** Requests is live on both Android surfaces, gated by the server's `requests_enabled` flag (`/api/v2/requests/status`), and reached from the profile menu, search, and a person page's Not in library view on phone and TV — matching the Apple clients. That view stays browsable with requests switched off; its titles just can't be requested. Request administration (approve, decline, retry, limits, auto-approve) stays in web admin. The admin screens (users/sessions/logs/scans) remain inaccessible. Watch Party is experimental, behind Settings → Experimental → Watch Party.

---

## Playback

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Media3/ExoPlayer engine via shared `MediaSessionService` | ✅ | ✅ | One session per process; UI drives it via `MediaController`. `android-shared/.../player/SiloPlaybackService.kt` |
| Direct Play | ✅ | ✅ | Progressive HTTP; server-selected from advertised capabilities |
| Remux (HLS or progressive container/audio re-mux) | ✅ | ✅ | Server-selected protocol-v3 plan |
| Transcode (HLS full re-encode) | ✅ | ✅ | Server-selected plan or classified v3 replan |
| Runtime recovery (undecodable track/stall/error → replan) | ✅ | ✅ | `PlaybackPreflightListener` + `PlaybackSessionManager.replanActiveVideoSession` |
| Mid-stream audio/subtitle-track switch | ✅ | ✅ | Protocol-v3 replan; may change delivery |
| Hardware decoder enumeration (H.264/HEVC/AV1/VP9/DV) | ✅ | ✅ | `MediaCodecCapabilitiesProbe` |
| Dolby Vision profiles 5 / 7 / 8 | 🟡 | 🟡 | Advertised only from codec + display probes; P7 additionally requires concurrent DV and HEVC decoder instances. 4K DV output still requires fixture validation on a DV display. |
| Panel HDR probe (HDR10, HDR10+, HLG, DV) + per-profile HDR toggle | ✅ | ✅ | `DisplayHdrProbe` |
| Audio passthrough (E-AC3 JOC/Atmos, TrueHD, DTS-HD) | ✅ | ✅ | TV prioritizes passthrough; `AudioCapabilityManager` |
| FFmpeg audio extension (lossless fallback) | ✅ | ✅ | Media3 1.11.0-aligned, build-flag gated; `FfmpegAudioSupport` |
| Staged playback buffer | ✅ | ✅ | `PlaybackBufferPolicy` currently defaults to Smooth Playback |
| Refresh-rate matching | ✅ | ➖ | Phone display mode; TV defers to HDMI sink |
| HDMI EDID-driven display mode | ➖ | ✅ | `HdrDisplayController` |
| Subtitle selection + styling (font/bg/position) | ✅ | ✅ | Media3 `SubtitleManager`; server plans render, convert, or burn-in fidelity |
| Subtitle sync offset (±10s) / audio sync (±5s) | ✅ | ✅ | Per-profile |
| Server subtitle sync to audio (stored and sidecar subtitles) | ✅ | ✅ | Server-gated; per-track status, progress card, reset; retimed tracks reload in place; phone offline copies refresh. `SubtitleSyncController` |
| Subtitle provider search + download | ✅ | ✅ | |
| AI subtitle transcription / translation (quota-tracked) | ✅ | ✅ | TV: `TvAiTranslateDialog` |
| AI description translation (on-view, server-gated) | ✅ | ✅ | `DescriptionTranslationController`; gated by `/api/v1/metadata/ai/status`; metadata-language setting in Settings |
| Intro auto-skip (+ manual skip banner) | ✅ | ✅ | |
| Shuffle (library, series, season, collection) | ✅ | ✅ | Server-picked random movies and episodes, gated by `/api/v2/shuffles/capabilities`. Picks play from the start; the up-next screen offers Pick Another and Stop shuffling. TV has no mixed-library screen, so mixed libraries shuffle on phone only. [docs](docs/shuffle-api-v2.md) |
| Chapters | ✅ | ✅ | Server-extracted; TV scrubber markers |
| Seek-bar thumbnails (server trickplay) | ✅ | ✅ | When the file's library generates previews (`trickplay_available`): phone above the drag bubble, TV above the focused scrubber and under the hold-seek chip. Sheets load on demand into a bounded cache; offline playback and files without previews keep the time-only preview. Shared `TrickplayPreviews` |
| Sleep timer | ✅ | ✅ | Configurable default |
| Playback speed | ✅ | ✅ | |
| Video gravity (fit / fill / stretch) | ✅ | ✅ | |
| Lock-screen / notification / headset / Assistant controls | ✅ | ✅ | Via `MediaSession` |
| D-pad transport, info HUD, chapter scrubber | ➖ | ✅ | `TvPlayerHud`, `TvPlayerScrubber` |
| Landscape-on-play (auto-rotate aware) | 🚧 | ➖ | Implemented then reverted; pending re-apply |
| Picture-in-Picture | ✅ | ✅ | `SiloPictureInPictureCoordinator`; enters on home-press during playback |

## Watch Party (experimental)

Shown only while Settings → Experimental → Watch Party is on (default on in debug builds, off in release builds) and the server advertises Watch Party.

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Hub: host, join by code, Return to Party, Rejoin | 🧪 | 🧪 | Profile menu; detail page party action |
| Lobby: staged title, Host Picks or voting, lobby Ready, suggestions | 🧪 | 🧪 | Only the room's phase opens the player |
| Invitations | 🧪 | 🧪 | Phone: share/copy link, `silo://watch-party`; TV: code and QR |
| Episode choice and shared resume | 🧪 | 🧪 | Continue Together, personal Continue Watching, Hide for me and Undo |
| Next episode | 🧪 | 🧪 | Ten second countdown with paused preparation, Play now, Cancel, Change title and Wait for host |
| Guest playback controls and activity | 🧪 | 🧪 | Everyone permits seeking and manual skips. A previous play and pause grant stays limited. |
| Synced playback (server clock, rate convergence, catch-up) | 🧪 | 🧪 | Shared `RoomPlaybackBinding` |
| Party panel on Back: Leave, Return everyone to lobby, End | 🧪 | 🧪 | Host-only actions per role |
| Reconnect, socket rotation, same-profile replacement | 🧪 | 🧪 | Room socket owned by `RoomSession` |

## Offline & Downloads

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Download video, audiobooks, and books (WorkManager) | ✅ | ➖ | TV is streaming-only |
| Public original-format files | ✅ | ➖ | Original filenames/extensions are preserved so other apps can discover/open them |
| Scoped `MediaStore` storage (API 30+) + Room metadata | ✅ | ➖ | `DownloadStorage`, `DownloadMetadataStore` |
| Offline-first playback (local `file://`, no session) | ✅ | ➖ | `OfflineMediaResolver` |
| Open downloads in other apps | ✅ | ➖ | Video/audio/books expose MIME-aware external-open intents |
| Downloads manager UI (per-item / per-section delete, storage usage) | ✅ | ➖ | `DownloadsScreen` |
| Boot directly to Downloads when launched offline | ✅ | ➖ | |

## Library, browse & discovery

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Media modes from server libraries | ✅ | ✅ | Phone reaches Video/Audio/Reading through Libraries; TV exposes Movies/TV/Music/Audiobooks as top tabs and excludes Reading |
| Home: Continue Watching, Recently Added/Released, recommendations | ✅ | ✅ | Server-defined sections |
| Library browse: genre/rating filters, sort, infinite grid | ✅ | ✅ | |
| Collections (global + library-scoped) | ✅ | ✅ | |
| Item detail: movies, series → seasons → episodes, multi-version, cast/crew | ✅ | ✅ | |
| Person detail from cast/crew | ✅ | ✅ | Long IDs supported; filmography rows filter per platform |
| Search (scoped by media type, debounced, paginated) | ✅ | ✅ | |
| Release calendar | ✅ | ✅ | Top-level mobile tab and TV top-menu tab |
| Live home refresh (events websocket) | ✅ | ✅ | `HomeRealtimeCoordinator`: user_state/catalog channels, 2s debounce; TV also refreshes on resume |
| System "Watch Next" row integration | ➖ | ✅ | `WatchNextRepository` (tvprovider) |
| Requests | ✅ | ✅ | Server-gated by `requests_enabled`, re-checked when the app returns to the foreground and when the server refuses a requests call as off (open Requests screens close once it answers off, never on a failed check); phone: profile menu, search, and a person page's Not in library view (one-tap Request on the card); TV: profile menu, search, and a person page's Not in library view (a card opens its request page); that view stays browsable with requests switched off; "Notify me when available" on titles someone else requested (when the server reports `follow_supported`); request administration stays in web admin |

## Reading (ebooks)

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| EPUB reader | 🟡 | ➖ | Reflowable reader, still improving pagination |
| PDF reader | ✅ | ➖ | `PdfRenderer` |
| CBZ (comic) reader | ✅ | ➖ | |
| CBR reader | ➖ | ➖ | Original can be downloaded/opened externally; no in-app RAR renderer |
| TXT / Markdown reader | ✅ | ➖ | |
| FB2 / FBZ (FictionBook) reader | ✅ | ➖ | |
| MOBI / AZW / AZW3 | 🟡 | ➖ | In-app when the server converts to EPUB; otherwise original opens externally |
| Themes (light/dark/sepia), text size, margins | ✅ | ➖ | |
| Table of contents / sections | ✅ | ➖ | EPUB |
| Bookmarks (local + server sync) | ✅ | ➖ | |
| Reading progress tracking + server sync | ✅ | ➖ | |
| In-text search | 🚧 | ➖ | Planned |
| Highlights & notes | 🚧 | ➖ | Server model exists; UI planned (+ server generalization) |
| Font family / brightness controls | 🚧 | ➖ | Planned |

## Audio (audiobooks)

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Audiobook detail surface | ✅ | ✅ | TV has a dedicated tvOS-style audiobook hero/detail flow |
| Audiobook player (cover, metadata, chapters) | ✅ | ✅ | Shares the Media3 engine and shared audiobook ViewModel |
| Resume + periodic progress save | ✅ | ✅ | Progress flows through the shared user-state path |
| Playback speed | ✅ | ✅ | TV includes speed panel and default speed support |
| Sleep timer (minutes, end-of-chapter, end-of-book) | ✅ | ✅ | |
| Bookmarks | 🟡 | 🟡 | Local-only (no server endpoint yet) |
| Direct-play of cover-art audiobooks (no needless transcode) | ✅ | ✅ | Advertises still-image codecs |
| Chapter navigation (prev/next), current-chapter UI | ✅ | ✅ | |
| Skip-silence / volume boost, Android Auto, widget | 🚧 | ➖ | Planned |

## Profiles, personalization & engagement

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Household profiles (multiple per account) | ✅ | ✅ | `ProfileRepository` |
| Profile menu: Switch Profile, or Add Profile while the account has one profile | ✅ | ✅ | The row follows the open account's profile count and its profile limit (`max_profiles`): no row when it has one profile and the limit is one. Change Account is always there; on TV the profile row and Change Account sit together between Settings and Sign Out, as on the phone. Shared `profileMenuRow` |
| PIN-protected & child profiles, content-rating limits | ✅ | ✅ | |
| Profile Selection at launch (Automatic, Every Time, After 1 Hour, After 12 Hours) | ✅ | ✅ | Phone: Settings → Preferences; TV: Settings → General. Device-local; shared rules in `android-shared/.../profiles/`. When it asks and several accounts are saved on the device, Change Account shows in place of Who's Watching, with no profile open. TV also hides Watch Next |
| Per-profile language / subtitle / playback prefs | ✅ | ✅ | |
| Library access restrictions per profile | ✅ | ✅ | |
| Favorites & watchlist | ✅ | ✅ | TV: from Settings |
| Ratings | ✅ | ✅ | |
| Watch history | ✅ | ✅ | |
| Content requests (browse/search TMDB, status tracking) | ✅ | ✅ | Four-step status track, My Requests, notify me when someone else's request becomes available; see Requests above |
| Release calendar | ✅ | ✅ | |
| Notifications inbox (paginated, realtime updates, mark-read) | ✅ | ✅ | REST + WebSocket |

## Servers, accounts & admin

| Feature | Phone | TV | Notes |
|---|:---:|:---:|---|
| Multiple Silo servers + switching (encrypted per-server tokens) | ✅ | ✅ | `ServerRegistry` |
| First-time server setup (admin creation) | ✅ | ➖ | TV signs in to already-set-up servers |
| Username/password login | ✅ | ✅ | |
| QR / device pairing sign-in | 🟡 | ✅ | TV displays code; phone approves device logins |
| Single-flight token refresh (REST + media streams) | ✅ | ✅ | Auth plugin + `MediaAuthInterceptor` |
| Settings (account, appearance, playback, subtitles, notifications) | ✅ | ✅ | Effective-settings cascade synced to server |
| Admin screens | 🚧 | 🚧 | Not currently accessible in either Android app |
| Manage video metadata | ✅ | ➖ | On phones, foldables and tablets, open More on a detail page or hold a movie, series, season or episode. Administrators on their primary profile and accounts with effective `metadata_curation` permission can edit, refresh and translate when configured. Fix Match applies to movies and series. |
| Choose Artwork | ✅ | ➖ | Administrators on their primary profile can select or upload artwork. Episode stills require server support. |

Reset to Provider uses the v2 metadata refresh job with `mode=reset` and the current library when known. The server offers no separate artwork reset. The editor uses `countries` for the countries list and preserves the server’s tags lock. The v2 metadata patch has no separate `tags` member.

---

## Platform summary

**Phone** is the full-featured client for playback, downloads/offline, the ebook reader, the audiobook player, the release calendar, profiles, search, and library browsing.

**TV** is a 10-foot, D-pad client focused on browsing and playback, including audiobooks, calendar, the subtitle suite, person detail, and system Watch Next integration. It intentionally omits ebooks/reading and downloads management.

**Not currently exposed on either Android surface:** the admin stats dashboard, full admin management (users/sessions/logs/scans), and request moderation (approve, decline, retry), which stays in web admin. **Experimental:** Watch Party, behind Settings → Experimental.

Both apps share the same networking, auth, repositories, most ViewModels, and the entire Media3 playback/capability stack.
