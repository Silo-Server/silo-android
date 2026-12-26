# Live TV (IPTV) — Upstream Touchpoints

All Live TV / IPTV code lives in dedicated, isolated paths so future merges from
`Silo-Server/silo-android` stay virtually conflict-free:

## Dedicated New Paths
- `shared/src/commonMain/kotlin/org/siloserver/silo/iptv/**` — domain models, closed live-only `XtreamEndpoint`, lossy `XtreamJsonParser`, `XtreamClient`, `M3uParser`, `IptvGuideTimeline`
- `shared/src/androidMain/kotlin/org/siloserver/silo/iptv/**` — encrypted `IptvCredentialStore`, isolated `createIptvKtorClient`
- `shared/src/commonTest/kotlin/org/siloserver/silo/iptv/**` — protocol & parser unit tests
- `android-shared/src/androidMain/kotlin/org/siloserver/silo/iptv/**` — separate Room `IptvDatabase` (`silo_iptv.db`), streaming `XmltvStreamParser`, polite `IptvRepository`, `IptvSyncWorker`, `IptvSettingsStore`, `IptvPlayerController`, `IptvGuideViewModel`, `IptvDesignTokens`, `IptvStatsHud`, `iptvModule`
- `android-shared/src/androidMain/res/values/iptv_strings.xml` — isolated string resource (never edits `strings_catalog.xml`)
- `android-shared/src/androidUnitTest/kotlin/org/siloserver/silo/iptv/**` — XMLTV gzip/window & MockWebServer request-budget tests
- `androidTvApp/src/androidMain/kotlin/org/siloserver/silo/tv/iptv/**` + `IptvTvShellExt.kt` — Android TV 10-foot UI matching `b78691/silo-apple`
- `androidApp/src/androidMain/kotlin/org/siloserver/silo/android/iptv/**` — responsive Phone & Tablet Live TV UI

## Tagged Upstream Hooks (`// IPTV-HOOK:`)
Run `git grep -n "IPTV-HOOK"` to locate every single line added to upstream files:

| # | File | Purpose |
|---|---|---|
| 1 | `androidTvApp/.../SiloTvApplication.kt` | Register `+ iptvModule` in Koin |
| 2 | `androidTvApp/.../ui/shell/TvRootDestination.kt` | Add `TvRootDestination.Iptv` |
| 3 | `androidTvApp/.../ui/navigation/TvRoute.kt` | Add `TvMainRoute.Iptv` |
| 4 | `androidTvApp/.../ui/shell/TvTopMenuBar.kt` | Render `Live TV` top-bar tab with red live dot |
| 5 | `androidTvApp/.../ui/shell/TvMainShell.kt` | Insert tab via `.withIptvTab()`, route `IptvTvRootScreen`, suppress/hide bar during full-screen live playback |
| 6 | `androidApp/.../SiloApplication.kt` | Register `+ iptvModule` in Koin |
| 7 | `androidApp/.../ui/navigation/Routes.kt` | Add `Route.LiveTv` |
| 8 | `androidApp/.../ui/navigation/BottomNavBar.kt` | Add `Tab.LiveTv` enum entry |
| 9 | `androidApp/.../ui/screens/MainScreen.kt` | Insert `Tab.LiveTv` into visible tabs and render `IptvPhoneRootScreen()` |
| 10 | `androidApp/.../ui/navigation/AppNavigation.kt` | Register `composable(Route.LiveTv.route)` and tab-bar route sets |

No existing Silo VOD playback, `SiloDatabase` schemas, `gradle.lockfile`, or `strings_catalog.xml` files are modified.
