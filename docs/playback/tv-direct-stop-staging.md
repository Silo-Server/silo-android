# TV playback during a Direct stop

Start with a harness for `TvPlayerViewModel`. The existing session and subtitle tests cannot show which picture, error, or controls the viewer sees while the screen replaces one play with another. Keep this work on `silo-direct` until the screen tests can reproduce each ordering.

## Screen harness

Use a controllable clock. Pause each load before commit, between commit and adoption, and before publication. Hold the server stop open and release it after the competing action. Observe the screen's session ID, mount, loading and error states, the lifecycle owner, the manager's active and pending attempts, and the stop requests. Include a normal load after each case.

A Direct only play must use Direct or a covered Local route, or show the stop. An Automatic start should keep its ordinary behavior. Each completed transition should leave a playable title or an actionable error. Check that each retired server session ends once.

## Cases to reproduce

- Start Retry or a version pick before a Direct stop. Repeat while the stop waits for the server. Check cancellation, the replacement notice, buffered video from the previous session, and whether a late adoption can overwrite the stop.
- Expire Next Up during teardown. Check for a stop on the next episode at 0:00, then verify the next normal countdown. Change the room title during the same wait and check that the visible title owns the session.
- Advance progress during a staged replan. A same-session rollback should send the latest position on stop. A different session should retain its own predecessor position.
- Interrupt a subtitle change before adoption and while waiting for the mount. Check the stop and both recovery buttons at the screen. The lower-level regression tests belong to the separate subtitle fix.
- Cancel a deferred start after committing its candidate. Check for a server session left open, a stale hold, and any interval where the hold points to the first plan after a replan.
- Fail a deferred replan or roll back a staged replacement while the Local route changes. Verify the visible play is checked again, including when the manager has already settled its half.
- Deliver the coordinator's first setting while a play is staged. Check whether it counts as a setting change and bypasses the 30-second restart interval.

These are test targets from the review of #1282. A failed ordering needs a reproducible test before changing the corresponding screen behavior.
