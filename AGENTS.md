# Silo Android

Phone code lives in `androidApp/`, TV in `androidTvApp/`, shared Kotlin in
`shared/` and Android playback and UI in `android-shared/`. Keep unrelated
fixes separate. See `docs/playback/` for playback decisions.

## Current Product Exposure

- Reading and ebooks are phone only. Phone navigation includes Home,
  Libraries, For You, Calendar and Downloads when the profile has downloads.
  Video, Audio and Reading are library modes.
- TV keeps search on the left, then Home, the available media tabs, For You
  with Watchlist and Favorites, Calendar and the profile avatar on the right.
- When `requests_enabled` is set, expose Requests in search and the profile
  menu on both devices. Allow requesting, canceling one's own pending requests
  and checking status. Administration and moderation stay on the web. Keep
  pairing. Adding STATS, other admin tools or login session management
  requires a product decision.
- Keep Watch Party behind Settings → Experimental → Watch Party on both
  apps, including detail actions and phone invitations. Default on for debug
  and off for release. Require server room and playback capabilities. See
  [qualification](docs/watch-party-implementation-plan.md).

## Build and test

Use Compose and the existing Silo namespace. Both apps share
`org.siloserver.silo` as the application ID. Preserve distinct module
namespaces, touchscreen and leanback targeting, and distinct version
codes. Use [the release guide](docs/releasing.md) and `scripts/release-version.py`.

Run `./gradlew :androidApp:assembleDebug` for phone or
`./gradlew :androidTvApp:assembleDebug` for TV. Use a running Silo server
for realistic playback, sign-in and browsing checks. Run the
[PR gate](CONTRIBUTING.md#validate-your-change) before submission.

Android tests use Kotlin test/JUnit where present, especially under `android-shared/src/androidUnitTest`. Do not add tests for small changes or UI changes unless requested. For shared logic changes, add focused tests only for critical or high-risk behavior.

Keep local SDK overrides, signing material, logs, generated builds,
tool state and media fixtures out of git.

## Cross-client parity

For behavior users notice, check Apple, Android, Roku and Web. Record a
reason for each unaffected client, including documented scope differences.
When the PR opens, search first, then update or file a parity issue for
each gap unless the user limits publication. Title new issues
`Parity: <behavior> (from Silo-Server/silo-android#NNN)` and link the PR and
implementation. Record outcomes on `Other clients:`. If you can build
and verify that client, get developer authorization for its PR and link
it from the issue.

## Pull requests

Open a PR only on the developer’s request. Keep one concern per PR.
Follow [eligibility](CONTRIBUTING.md#pull-requests), the
[submission guide](CONTRIBUTING.md#open-the-pull-request) and
[template](.github/PULL_REQUEST_TEMPLATE.md). Use a Conventional Commit
title. Explain the problem, solution, evidence, risks and follow-ups in
plain language. End with the AI disclosure naming exact model, harness
and tools.

Before changing behavior users see, check the
[affected devices and evidence requirements](CONTRIBUTING.md#show-visible-changes).
Capture the same data before and after, including video for motion,
timing or focus. Account for each device. Keep private information and
PR media out of git. Use the authorized evidence channel. If publishing
exits 4, have the developer run `npx @silo-server/evidence login`. Never
approve that login or read its saved key.

When asked to monitor a PR, use the host's watch mechanism. Verify new
feedback against the current head. Fix confirmed issues, explain dismissals
and check outstanding reviews as well as CI before handing back.
