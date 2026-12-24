# Sequenced playback on Android

Phone, TV and online audiobook playback require v2 playback capabilities before
starting. An unavailable endpoint, missing required features or denied admission
produces an unavailable or update-required state. Playback does not fall back to
v1, including after a configured-v2 failure. Admission requires a saved login,
authenticated profile and the server's installation ID. Temporary credentials do
not grant durable playback authority. The retained v1 health probe is not a
playback fallback.

Every playback v2 call goes through the shared `ApiV2Gate`, so a server in the
update-required state is refused locally without an HTTP exchange. Start returns
HTTP 201 `PlaybackDecision` (`outcome` playable or adaptation_unavailable);
progress and stop return HTTP 200 `PlaybackMutation` (`outcome` applied,
replayed, stale_sample or stopped); route events return HTTP 202 with the echoed
`event_id`. Capability `state` is available, disabled, not_configured or
unsupported; Android reads `installation_id`, `state`, `allowed`,
`protocol_versions` and `features` only.

Server runtime and admission remain off by default. Installing this client or
passing its tests does not enable either. Playback requires separately configured
and authorized server admission; unavailable capabilities must remain visible.

## Durable commands and recovery

The shared repository owns the protocol so staged candidates, cast sessions and
orphan cleanup use the same stop path. Start bodies are persisted before sending.
Regular progress samples receive increasing sequences; an uncertain periodic
sample retries with its original position and paused state before a newer
periodic sample is allocated. Backward seeks can therefore supersede older
positions without changing the bytes of an unresolved periodic sample.

Stops persist one UUID and body before dispatch — including before candidate
cleanup on teardown. When a sequenced session exits with a final position and
paused state, that final sample is journaled directly into the stop body at
`sequence + 1` (reusing an identical pending sample when unchanged) instead of
issuing a separate final `POST /progress`, because the server accepts any stop
whose sequence exceeds its last accepted sequence. This preserves the exit
position even if an earlier periodic sample failed during a transient outage.
Only a matching HTTP 200 stopped or replayed receipt confirms completion. Network errors and HTTP 503 responses
keep the stop in the journal after the bounded retry sequence, and playback
moves on regardless. The next start for the same login, server and profile
first resends any retained stop, then starts whether or not that succeeded.
Each start makes one attempt per retained stop and ends that pass at the first
failure, so a server that is not answering stops cannot hold a start for longer
than one request. It never waits on earlier sessions: the server allows a new session while an older
one is still open and expires a session nobody stops. It does not stop a
currently adopted in-process player. Identity changes fence pending requests;
stored requests grant no authority.

A start whose reply was lost is dropped, not replayed. A replay would open a
session the server may never have created just to stop it, and the server
expires any session the lost request did open. Retained requests recorded under
an origin, account or installation this server no longer reports can never be
acted on again, so the next start drops them as well.

A 404 that names the session means the server no longer has it, after a restart
or an expiry. The progress report, a failure recovery or a seek can each learn
that first, and all replace the session the same way. The old attempt leaves the
journal without a stop, and nothing sends one later. The server can still hold
that attempt, and only its own expiry leaves a newer saved position alone: a stop
would put the old position over what the new session stored. The new session
starts at once with the same file, confirmed tracks and pause state, at the newest
seek or where playback was, with the device's capabilities detected again. This
happens once until something plays, so sessions that vanish before playing end in
an error. The client writes no position of its own for the lost session, because
the server saved one with every report it accepted. A 410 leaves playback instead.

Route events are journaled before they are sent and leave the journal when the
server accepts them, or refuses one with HTTP 429. One whose send fails on the
network stays, as does the phone's `plan_summary` for the playing plan, which
it saves without `throughput_kbps` when the app leaves the foreground. If the
plan then ends in that process, its real summary replaces the saved one under
the same `event_id`. At launch, once the saved login is restored, and again
whenever the signed-in profile changes, the app sends the retained events of
earlier processes under the login, server, address, profile, account and
installation that recorded them; the server records each
`event_id` once per attempt. A replayed event goes without `throughput_kbps`:
the server files that sample under the connection of the request that delivers
it, which may be another network. Events over 24 hours old are dropped, as are those
the server refuses with any 4xx but 401 and 408. A network failure or any other
error keeps the rest for the next launch. A settled attempt keeps its unsent
events. Android TV sends a summary when its player closes, so it only replays.

The app-private journal uses atomic writes and a process ownership lock and is
excluded from Android backup. It stores request identities and bodies without
credentials. Clearing application storage removes this recovery state. Existing
queued intents retain their original bytes and authority; they are not converted,
reset or replayed as new v2 intents.

## Audiobooks

The server has no whole-book timeline. The audiobook player stitches the
item's part files into one client-side timeline from detail metadata
(`buildAudiobookTimeline`), plays one part per session with
`progress_persistence: "client"` and a part-local `start_position`, and
resumes from the detail's whole-book progress position. Progress and stop
samples are part-local; whole-book resume is written through the personal
data path, not the playback session.

## Media URL authentication

`SequencedPlayback.start` drops `header_authenticated_media_v1` from a start
unless the playback capabilities advertise it, and
`authorized_media_origins_v1` unless they advertise both, before the body is
journaled. `SequencedPlayback.replan` then makes each replan list the two
features exactly as the journaled start does, so the attempt keeps one answer
and a resent replan compares equal to its journaled body. Every decision
returned for an attempt whose start lists both carries a transient mark,
`PlaybackStreamV3.authorizedMediaOrigins`, which is never serialized. The
player needs it to send the account header to a proxy origin. Only phone and TV
video starts ask. Request headers per origin are described in the
[player architecture](01-media3-only-player-architecture.md#media-request-authorization).

## Other transports and validation limits

Negotiated sessions use v2 control, replan and route-event operations. Unsupported
replan responses remain unavailable; a documented HTTP 501 rejection can settle
that replan without claiming a replacement plan exists. Uncertain mutations
retain their exact authority and bodies. Negotiated sessions do not trigger a
legacy outage replacement or write progress through the personal-data outbox.

Failing progress reports show the viewer nothing: the journal keeps the sample
and resends it. A lost connection shows only once playback stands still because
of one, as "Reconnecting…" (`PlaybackReconnect`), and lasts until playback runs.
After 135 seconds of trying, Apple's budget, playback ends with "Connection
lost", the session stops at the last position, and Retry goes on from there. The
time stands still during a pause, and a drop within 30 seconds of a recovery
goes on with what is left. A Watch Party shows the notice without a limit.

File IDs remain JSON strings in requests and the journal; the renderer accepts
only canonical positive IDs representable by its integer model.

Focused tests cover persisted commands, receipt validation, lost replies,
restart recovery, identity changes and shared lifecycle behavior.
Phone and TV builds check caller integration. These checks do not
establish rendered media behavior, device process-kill durability, live server
admission or physical TV acceptance. Actual isolated native media validation is a
separate requirement; client conformance does not activate the server runtime.

## Proxy auxiliary subtitles

A proxy subtitle artifact must identify the issued proxy origin and session with
an absolute credential-free URL:
`/stream/v3/{session_id}/subtitles/{nonnegative track}.{format}`. Supported route
suffixes are `ass`, `ssa`, `srt`, `vtt` and `sup`; renderer support still determines
which artifacts can be mounted. Preserve the issued `file_id` and immutable
`embedded_stream_index`, `external_subtitle_key` or `downloaded_subtitle_id`
selectors, including their encoded bytes. The matching explicit response and
plan `session_id` bind auxiliary references to the playback session. A signed
primary stream supplies the issued origin; its opaque path is never parsed to
recover identity. Captured auxiliary headers are not attached to that signed
primary or to unissued sibling routes. A header-authenticated primary on the
proxy origin of an attempt that negotiated `authorized_media_origins_v1` does
not take them either: its playlist, segments and progressive bytes carry the
live session's bearer, which a token refresh replaces and a replan does not
retire. PGS `windowed`, `position` and
`duration` options remain unchanged. Duplicate pins are preserved for the
producer's authoritative rejection. Do not append an access token or substitute
`source_file_id` for `file_id`.

The server publishes references, not viewer credentials. Its auxiliary producer
requires a live captured `Authorization: Bearer ...` header and matching
`X-Profile-Id` selector. The recipe's signed profile remains authority; the
selector is not proof. Android captures the headers actually sent on the owning
START or replan request and joins them to the validated artifact only in
transient native request state. Bearer credentials are excluded from serialized
plans and durable journals. A changed identity, stopped session or replacement
plan invalidates the old scope. A later data-source open cannot substitute the
ambient token or selected profile, refresh auxiliary credentials, or send them
to another origin, session, path or changed subtitle query.

The actual subtitle data source uses those captured headers only for issued
references. Auxiliary redirects and automatic connection-failure retries are
disabled. Existing signed `/stream/subtitles/{token}/...` references and API
executor references with opaque `st` remain separate URL families. Android has
no runtime font-bundle loader in this path; DTO inventory does not establish
`/fonts` consumption or justify creating one. The URL-only Cast receiver cannot
supply the proxy header contract; Cast starts do not ask for header-authenticated
media, and Cast preparation refuses proxy v3 routes before its existing
query-signing step rather than appending an access token.

This requires the server proxy auxiliary producer, immutable artifact
construction and configured admission to be joined and reviewed. Native source
and transport tests do not establish that runtime wiring or media acceptance.
