# Silo Android

Phone code lives in `androidApp/`, TV in `androidTvApp/`, shared Kotlin in
`shared/` and Android playback and UI in `android-shared/`. Keep unrelated
fixes separate. See `docs/playback/` for playback decisions.

## Current Product Exposure

- Reading and ebooks are phone only. Phone navigation includes Home,
  Libraries, For You, Calendar and Downloads when the profile has downloads.
  Show Live after Calendar only when the server reports it available to the
  active profile. On phones, the bar holds five tabs, so Live takes Calendar's
  place and Calendar moves to the profile menu; tablets and open foldables show
  all six.
  Video, Audio and Reading are library modes.
- TV keeps search on the left, then Home, the available media tabs, For You
  with Watchlist and Favorites, then Calendar. Show Live TV after Calendar only
  when the server reports it available to the active profile. Keep the profile
  avatar at the far right.
- When `requests_enabled` is set, expose Requests in search and the profile
  menu on both devices. Allow requesting, canceling one's own pending requests
  and checking status. Administration and moderation stay on the web. Keep
  pairing. Adding STATS, other admin tools or login session management
  requires a product decision.
- Expose Watch Party under Settings → General → Features → Watch Party on both
  apps, including detail actions and phone invitations. Enabled by default across
  debug and release builds. Require server room and playback capabilities. See
  [qualification](docs/watch-party-implementation-plan.md).

## Build and test

For bug fixes, proceed without asking to open an issue. Link an existing
report when relevant. Apply submission rules to the pull request author.
Check [coordination requirements](CONTRIBUTING.md#before-you-start) for
shared contracts and large refactors.

Use Compose and the existing Silo namespace. Both apps share
`org.siloserver.silo` as the application ID. Preserve distinct module
namespaces, touchscreen and leanback targeting, and distinct version
codes. Use [the release guide](docs/releasing.md) and `scripts/release-version.py`.

Run `./gradlew :androidApp:assembleDebug` for phone or
`./gradlew :androidTvApp:assembleDebug` for TV. Use a running Silo server
for realistic playback, sign-in and browsing checks. Run the
[PR gate](CONTRIBUTING.md#validate-your-change) before submission.

Reserve new tests for critical shared logic unless requested. Kotlin and
JUnit tests live under `android-shared/src/androidUnitTest`.

Keep local SDK overrides, signing material, logs, generated builds,
tool state and media fixtures out of git.

## Cross-client parity

For behavior users notice, check Apple, Android, Roku and Web. Record gaps
[in the PR](CONTRIBUTING.md#cross-client-parity).
Before changing a visible surface, check [device coverage](CONTRIBUTING.md#show-visible-changes)
so you can capture the original behavior.

## Pull requests

For an authorized PR, follow [submission](CONTRIBUTING.md#open-the-pull-request)
and the [template](.github/PULL_REQUEST_TEMPLATE.md), including AI disclosure.
Keep private data and PR media out of git.
