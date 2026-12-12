# Contributing to Silo Android

> [!IMPORTANT]
> The most helpful way to contribute to Silo right now is a clear, accurate
> issue. Feature ideas go in
> [Discussions → Ideas](https://github.com/Silo-Server/silo-android/discussions/categories/ideas).
> Check [who can submit a pull request](#pull-requests) before starting work.
> Every pull request needs evidence.

## Why we're asking for issues

Pull requests now arrive faster than we can review them carefully. Reviewing a
change properly means reading every line, checking it against work already in
flight, re-running validation, and owning the result after it merges. Writing
the change ourselves from a precise issue takes less time, and it keeps every
change on one workflow with the same tests and the same review.

This is about review capacity, not the quality of anyone's work, and it applies
whether or not you used AI. We'll revisit it as Silo approaches 1.0. Thank you
for taking the time to write things up well.

## Write a useful issue

Open an [issue](https://github.com/Silo-Server/silo-android/issues) for problems
in the Android phone and TV apps. Server and API problems belong in
[`silo-server`](https://github.com/Silo-Server/silo-server/issues/new/choose).
Search first; if an issue already covers the problem, add what's new there.

Using Claude Code or Codex? The
[Silo troubleshooting skill](https://github.com/Silo-Server/silo-troubleshooting-skill)
helps you collect these details and drafts the issue, then has independent
reviewers check it against your evidence before you post it.

- One problem per issue.
- Describe what you observed before any theory about the cause.
- Give exact steps to reproduce, expected and actual behavior, the app version,
  your device (phone or TV) and Android version, and the Silo server version.
- Paste raw logs rather than a summary. Redact credentials, tokens, personal
  data, and private media details, mark each redaction, and leave the rest
  untouched.
- If you found the cause or have a fix in mind, add it under a Technical notes
  heading, apart from what you observed. Point to the files involved; a short
  code excerpt is fine. We may implement it differently.
- Disclose AI use, as described in the
  [Silo contribution guide](https://github.com/Silo-Server/.github/blob/main/CONTRIBUTING.md#ai-assisted-contributions).

Report security vulnerabilities privately with **Report a vulnerability** on
the repository's Security tab, not in a public issue.

## Suggest a feature

Post feature ideas for the Android phone and TV apps in
[Discussions → Ideas](https://github.com/Silo-Server/silo-android/discussions/categories/ideas),
not as issues. Search first and upvote an existing idea rather than repeating
it. Describe the problem the feature solves and who it affects. Ideas that need
new server behavior belong in
[silo-server's Ideas](https://github.com/Silo-Server/silo-server/discussions/categories/ideas).
Maintainers open an issue for an idea when they plan to build it or want help
building it.

## Pull requests

The [Silo contribution guide](https://github.com/Silo-Server/.github/blob/main/CONTRIBUTING.md)
covers project-wide coordination, focused changes, evidence, AI disclosure, and
pull request expectations. Those requirements apply here; this guide adds the
Android-specific workflow.

Authors with triage or higher access can go straight to
[preparing the change](#before-you-start). Everyone follows the validation,
evidence and disclosure requirements.

### Contributor eligibility

These rules apply to authors without triage or higher access.

- You need a merged pull request in a Silo repository or a maintainer’s
  invitation. Until you have a merged pull request, the workflow closes new
  submissions automatically. The inviting maintainer can reopen yours.
- For a feature (`feat`), propose the idea in Discussions → Ideas first.
  In the pull request description, link an issue in this repository that
  a maintainer has labeled `accepted`.
- Open the pull request ready for review. The workflow closes drafts,
  including pull requests converted to drafts.
- If the `Evidence` check still needs evidence after 24 hours, the workflow
  closes the pull request. The clock starts when the PR opens. It restarts
  when a maintainer reopens it or someone marks it ready for review.
  Reopening your own PR as a contributor does not reset the clock.

If the workflow closes your pull request, link it from the bug report or
feature idea. Once you meet the requirements, ask a maintainer to reopen it.

## Before you start

For a feature, check [contributor eligibility](#contributor-eligibility)
if you lack triage access.

Open an [issue](https://github.com/Silo-Server/silo-android/issues) before implementing
a navigation or behavior change, large refactor, or work that changes the shared
server contract. Documentation in this repository, narrow fixes, and
well-scoped parity corrections can go straight to a pull request. The docs on
[siloserver.org](https://siloserver.org/docs) don't take pull requests from
contributors: open a docs issue in
[`siloserver.org`](https://github.com/Silo-Server/siloserver.org) instead.
Select **Suggest a change** at the bottom of the page, or use the
[Suggest a docs change](https://github.com/Silo-Server/siloserver.org/issues/new?template=docs.yml) form.

This repository owns the Android phone and Android TV clients. Server/API work
belongs in [`silo-server`](https://github.com/Silo-Server/silo-server), and
shared client behavior should be checked against
[`silo-apple`](https://github.com/Silo-Server/silo-apple).

## Development setup

Read [README.md](README.md) for prerequisites and build commands, then read
[AGENTS.md](AGENTS.md) for the current product exposure, module ownership, and
testing guidance.

Build the two debug applications with JDK 21 and an Android SDK:

```sh
./gradlew :androidApp:assembleDebug
./gradlew :androidTvApp:assembleDebug
```

A running Silo server is required for realistic authentication, browsing, and
playback validation. Do not commit SDK overrides, signing material, generated
build output, logs, or media fixtures.

## Validate your change

Run focused module tests while iterating. Before opening a pull request, run the
same checks as CI:

```sh
./scripts/test-check-build-supply-chain.sh
./scripts/check-build-supply-chain.sh
./gradlew testDebugUnitTest
./gradlew \
  :android-shared:lintDebug :androidApp:lintDebug :androidTvApp:lintDebug \
  :androidApp:lintVitalRelease :androidTvApp:lintVitalRelease
```

Then build every affected app with `:androidApp:assembleDebug` and/or
`:androidTvApp:assembleDebug`. Do not regenerate a lint baseline to hide a new
finding. Exercise visible changes on each affected phone or TV surface.

## Show visible changes

Every pull request needs evidence. For changes with no visible effect, give
the steps, build or commit and a short test or command result. Put the result
in a fenced code block under Evidence or link the private evidence page.

A pull request that changes what a user sees must show the change in its
Evidence section. In this repository that means Android phone and Android TV. A
change is visible when it alters any of these:

- layout, styling, copy, navigation, focus, empty and error states;
- which items a screen shows, or in what order: search results, home sections,
  recommendations, library browsing, collections, sorting, or filtering;
- what an item shows: titles, artwork, descriptions, ratings, badges, episode
  grouping, or availability;
- playback behavior a user notices, such as default audio or subtitle tracks,
  markers, controls, or resume position.

Provide evidence that fits the change:

- **Changes to a screen:** before-and-after screenshots of the same screen with
  the same data, one pair per affected surface. Add a short recording when
  motion, timing, focus movement, or a multi-step flow matters.
- **Every affected device:** the phone app lays out screens differently on a
  phone, a tablet, and a foldable, and the TV app has its own interface. For a
  phone app change, capture an Android phone, an Android tablet, and an Android
  foldable such as a Galaxy Z Fold or Pixel Fold, both folded and open. Add
  Android TV when the change reaches the TV app, which shared code under
  `android-shared/` usually does. Emulator captures are fine. To skip a
  device, say why the change cannot reach it.
- Name the device, the build or commit, and for a foldable whether it was
  folded or open, for each capture.
- **Changes nothing shows**, such as internal refactors, CI, or performance
  work: the steps you ran, the build or commit, and trimmed test or benchmark
  results that show the change does what the description says.

Capture against a test library or public-domain media where you can, and keep
passwords, tokens, and API keys out of every capture. Then put the evidence in
one of two places:

- **On GitHub:** attach the screenshots or recordings under the pull request's
  Evidence heading. Everything on GitHub is public, so crop or blur hostnames,
  URLs, account names, and personal library contents.
- **On [evidence.siloserver.org](https://evidence.siloserver.org/) (optional):**
  only you and Silo maintainers can open what you publish there, after signing
  in with GitHub, so captures need no cropping or blurring. Captions that start
  with `Before:` and `After:` become a side-by-side comparison, and recordings
  get a player. Upload from the Details link of the pull request's `Evidence`
  check, or with the command line (Node.js 22 or later):
  `npx @silo-server/evidence login` once on each computer, then
  `npx @silo-server/evidence publish <folder> --pr <number>`. The
  [package README](https://www.npmjs.com/package/@silo-server/evidence) describes
  the folder. Then write
  `Evidence: https://evidence.siloserver.org/r/silo-android/pr-<number>/` under
  the Evidence heading. Until a pull request of yours has merged here, a
  maintainer approves you once before your first upload. If that approval
  hasn't come through, attach the evidence on GitHub instead.

If the evidence CLI exits 4, the developer runs `npx @silo-server/evidence login`.
Agents must never approve that login or read the saved key.

The pull request's `Evidence` check asks for evidence on every pull request and
passes once evidence is published or attached. A maintainer can waive it with
the `evidence-not-needed` label, for example for an automated dependency
update. See [contributor eligibility](#contributor-eligibility) for the
deadline. If you could not capture part of the evidence, explain why so the
reviewer can decide whether the pull request can merge without it.

## Open the pull request

Authors without triage access should check [eligibility](#contributor-eligibility)
first. For changes users notice, follow [cross-client parity](#cross-client-parity).

Use a Conventional Commit title, fill in the pull request template, explain
which surfaces are affected, paste the actual validation results, and call out
any server coordination. Read
the [AI-assisted contribution policy](https://github.com/Silo-Server/silo-server/blob/main/docs/ai-contributions.md)
and include its disclosure block.

### Cross-client parity

For behavior users can observe, check Apple, Android, Roku and Web. Explain which
clients already behave correctly, differ by design or fall outside scope.
When opening the pull request, search each affected client’s issues.
Update an existing report or file one for each gap. Use
`Parity: <behavior> (from Silo-Server/silo-android#NNN)` and link the pull request
and implementation. When you can build and verify the change and that
repository permits it, open a linked pull request there too.

For agents, permission to open the original pull request covers parity
issues unless the developer limits publication. Open additional pull
requests only when the developer or an authorized workflow covers them.

Record each issue, pull request or reason for exclusion on `Other clients:`.
Use `Other clients: N/A (no client-visible change)` when appropriate.

## Licensing of contributions

Silo Android is licensed under `AGPL-3.0-or-later` with the platform library
additional permission in [PLATFORM-EXCEPTION.md](PLATFORM-EXCEPTION.md).

By submitting a contribution, you agree that it is licensed under those
same terms, the AGPL *including* the additional permission. If you cannot
agree to the additional permission, say so in your pull request before it
is merged.

You retain copyright in your contribution; no assignment is requested.

## Instructions for coding agents

Coding agents must read [AGENTS.md](AGENTS.md) before changing the repository
(`CLAUDE.md` points to the same guidance). The organization-wide contribution
guide and AI-assisted contribution policy apply to agent and human authors
equally.
