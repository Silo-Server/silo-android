# Ordered Android push registration

The phone's existing foreground/reset registration and Firebase token callback use
`ordered_android_v1`. Registration capability describes storage support, not
provider availability or successful delivery. TV has no FCM registration caller.
Signing out of a server and removing a saved server remove this device's
registration there first, as described below.

The registrar captures durable login authority before requesting a Firebase
token. A later callback supersedes an older token lookup. A mutex serializes
installation changes, while an exclusive process lock protects the private,
non-backed-up file. The file stores the random 32-byte installation proof,
positive int64 generation, exact payload/verb and original server/login/profile/PIN
identity before dispatch. It stores no access or refresh tokens. Account/profile
changes keep the installation proof and advance the generation only for a new
intent after the preceding intent is acknowledged.

POST accepts only a matching string-generation receipt with registration and
server-device IDs and the requested mode. DELETE accepts only 204. Both are
single-attempt HTTP exchanges without authentication replay. An unchanged
acknowledged intent returns its stored receipt without re-enabling registration.
An uncertain or cancelled send retains its exact intent. A later invocation under
the same durable login/profile/PIN can retry that intent, including after process
restart. If the token or verb changed, at most one exact pending replay precedes
the new intent; allocation occurs only after acknowledgment. Replacement authority
cannot replay the original intent or publish its late result.

The server records the caller's login session when it applies a new generation,
never on a replay, and capabilities advertise this as `binds_login_session`. A
registration made before that (written by an older app, or allocated while its
server did not advertise it) therefore gets one more generation for its unchanged
intent, once its server advertises it. This rebinding departs from the rules above
in three ways: an acknowledged, unchanged intent sends a request and advances the
generation, a new intent may supersede it while it is uncertain, because it only
repeats what the server already holds, and a definite refusal of it never marks the
registration refused. It keeps its receipt until the new one arrives, so pushes stay readable, and
retries the exact generation until acknowledged.
A definite refusal of a first rebinding is the one refusal that rebases: the
server refuses before applying anything, and nothing earlier sent that generation,
so it still holds the generation the rebinding replaced, and the record returns to
that acknowledged generation and receipt. After a 403, 409 or
422 it is not rebound again; the next ordinary registration binds it. A 401 is
asked again later. A refused replay of an uncertain rebinding cannot return to the
generation before it, since an earlier send may have applied, so it stays pending
with its receipt. It is still read, removed above it at sign-out, and superseded by
any new intent. After a 403, 409 or 422 it is not sent again; a 401 is asked again.
A saved server that is not active is asked at most daily whether it can be rebound;
a rebinding already uncertain retries like any other uncertain intent. A removal or
a login on its way out is never sent again this way.

Removal allocates the next generation as a removal intent and records it, in the
same write, as a pending retirement (generation and time queued) before anything
is sent; a removal not yet confirmed keeps its generation. The retirement,
`POST /api/v2/notifications/push/devices/{device_id}/retire`
(`retirePushDevice`), carries only the installation key and generation headers,
with no session, so it still works after sign-out or removal has cleared the
login. It is sent first and given at most 2 of the removal's 8 seconds. A server
that answers 404 or 405, or does not answer in time (no answer, 429, 5xx), also
gets the session DELETE, at the same key and generation, while the registering
login still exists. A retirement without a final answer stays queued and is sent again
on app start, on every foreground and when an FCM message arrives, at most three
at a time with an in-memory back-off; an attempt that runs out of time counts as
a failure. A removal that never queued its retirement, because it ran out of
time waiting on that server or an older version made it, is queued then, once
its login is gone. 200 naming the generation confirms the
removal; 403, 409 and other refusals of the request drop the entry; 404 or 405
keeps it for 30 days from queueing; anything else keeps it for up to 90 days.
Signing in again, re-adding the server or undoing a sign-out that stopped
registers at a higher generation, which drops the pending retirement.

Conflicts and definite authority/validation refusals persist a stopped state with
the server's reason, except for a rebinding as described above and the lost key
described next. There is no other automatic generation
rebase, secret reset, legacy fallback, counter
exhaustion recovery, or recovery UI. Corrupt storage or a missing file with an
initialization marker fails closed. Complete app-data loss cannot reconstruct
installation proof; the account that owns the installation resets it instead.

## Recovery from a lost installation key

A reinstall or cleared storage keeps the device ID (`ANDROID_ID`) but creates a
new installation key, which the server refuses with `403`
`push_installation_key_mismatch` when the caller's own account owns the
installation. If the capabilities report `installation_reset_available`, the
registrar then sends
`POST /api/v2/notifications/push/devices/{device_id}/reset`
(`resetPushDeviceInstallation`) with its current key, and registers once more with
the same key at the next generation. Both run under that server's lock, like its
other commands, and only one reset runs at a time across saved servers.

- One reset per registration attempt. A second mismatch, or a refused reset
  (including 401, and 404 from an older server behind the same address), is left alone for
  six hours, also across restarts.
- The refusal is stored before the reset is sent, marked as one the reset may have
  lifted. A reset without an answer, or a process that ends before the registration,
  leaves a record the next registration starts from, for whichever profile is then in
  use. That one asks the server, whatever another saved address's record says. The registration after a reset
  is persisted before it is sent and replayed exactly, like any other.
- A sign-out that begins during a recovery stops it before anything more is
  registered, and nothing recovers for that login while it is leaving, even if it had
  not registered yet. If that
  sign-out is undone, the next foreground recovers.
- A removal and a rebinding never reset.
- Another account's installation (`permission_denied`), 409 and 422 stay definite
  refusals. A 401 may be a token that expired meanwhile, so on a server that offers
  the reset it is asked again after six hours.
- Older app versions stored a refusal without a reason, and a server that predates
  the reset answers a lost key with a plain 403, which is stored without one too.
  Such a record is sent once more when its server offers the reset: a mismatch recovers as above, a 401
  waits as above, and any other refusal is stored with its reason and stands.
- A saved server that is not active recovers the same way in the background, asked
  at most daily.

One server saved under two addresses has one installation per device. When another
saved address that reports the same deployment identity (`server_id`) holds a
registration under a login still saved, this address does not reset it, and once
refused does not register again, so the other one keeps its pushes. It recovers once that address is signed out of or
removed. The reported identity is unproven, which is enough to skip a reset; no key
is ever shared between addresses. A refused address waits for another one's reset to
finish before it registers again. If the identity is unknown, the reset goes ahead,
and an address whose sign-out is undone while another one is resetting can still
register beside it. Until either registers again, both then claim the server's
pushes, which are shown without their text.
An unresolved intent from another login/profile/PIN, other than an uncertain
rebinding, blocks registration until its original authority can resolve it. This
conservative boundary does not promise uninterrupted push delivery during account
changes after uncertainty.

Every API server behind an address must run a release with the reset before any of
them advertises it. If one still predates it, its plain 403 can be taken for a
definite refusal, which then stands until the next sign-in.

## Deployment and tests

Activation requires the server migration and guarded writers on every API node;
a capability response cannot establish fleet-wide deployment safety. No real
installation enrollment is part of the tests. Provider requests already in
flight cannot be recalled, and a storage receipt does not guarantee immediate
delivery revocation.

Focused tests cover strict wire receipts/statuses and captured scope, durable
allocation before send, unchanged intents, exact uncertain replay, token rotation,
concurrent/cancelled sends, account replacement, late token lookup, storage failure,
proof preservation, generation exhaustion, and recovery from a lost key through the
real API client. File tests cover round-trip
persistence, exclusive ownership, corruption and missing-proof refusal. They do
not exercise a live Firebase provider, device enrollment, actual auth-refresh
interceptor, operating-system process kill, or power-loss durability.
