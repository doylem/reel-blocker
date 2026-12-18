# AGENTS.md — Reel Blocker: home feed reel limit

## Context

Read `AGENTS.md` first. The Reels tab bounce works. The loophole is
scrolling reels inline on the Instagram **home feed**, which the existing
detection deliberately ignores (see the `"Suggested Reel by ..."` note in
`AGENTS.md`). The first few home feed reels are fine (accounts Matty
follows). The endless tail is the problem.

This task adds a shrinking daily allowance for home feed reels. Do not
change the existing Reels tab redirect or the URL cleaner, beyond what is
needed to share helpers.

## Conventions (same as the rest of the project)

- No Android Studio. Build via GitHub Actions CI (`.github/workflows/build.yml`).
- Install with `adb install -r` to device serial `R5CX92M16GR`.
- Pure decision logic goes in framework-free code (extend `ReelMatcher` or
  add a sibling like `FeedLimiter.kt` with no `android.*` imports) and gets
  JVM unit tests. Tree walking stays in `ReelBlockerService`.
- Preserve the `isVisibleToUser` gate on every match. Off-screen nodes
  (including the Reels tab's off-screen ViewPager page) must never count.

## Step 0: capture labels before writing detection

We already know one home feed wording: `"Suggested Reel by someuser, 41
comments, ..."`. We do not yet know how reels from **followed** accounts
are labelled inline on the home feed, or how photo/carousel posts look.

1. Turn on `DEBUG_DUMP` (and keep the `NEAR-MISS` log line) while on the
   home feed.
2. Matty scrolls past a few followed-account reels, a few suggested reels,
   and a few photo/carousel posts. Pull with `adb -s R5CX92M16GR logcat`.
3. From that capture, pick: the label pattern(s) that identify a home feed
   reel item, a stable per-item key (e.g. author + comment count or caption
   snippet), and how to tell the Home tab is the selected tab.
4. Put the patterns in `ReelMatcher` with a comment saying they came from
   this capture, and add tests for them in `ReelMatcherTest`.

## Behaviour

### Allowance ladder (resets at local midnight)

| Stage | Home feed reels allowed | When exceeded |
|-------|-------------------------|---------------|
| 0 | 5 | Soft modal, OK bounces to top of home, go to stage 1 |
| 1 | 4 | Same, go to stage 2 |
| 2 | 3 | Same, go to stage 3 |
| 3 | 0 (any scroll on home feed) | Final modal, OK closes Instagram (stays at stage 3) |

- Persist stage plus the date it applies to in SharedPreferences, so it
  survives Instagram restarting, the service restarting and a reboot.
- On every event, if the stored date isn't today (device local time),
  reset to stage 0.
- The session reel count resets to 0 whenever a modal's OK is pressed and
  whenever Instagram leaves the foreground.

### What counts

- Only while the home feed is showing: Home tab selected, not on the Reels
  tab, a profile, DMs, search, stories, comments etc.
- Count distinct reel items that are `isVisibleToUser` **and** take up
  more than about half of the visible feed height. Not raw scroll events.
- Photo and carousel posts never count.
- Dedupe within a session by the per-item key, so scrolling back up past a
  reel already counted doesn't count it again.
- Stage 3: any `TYPE_VIEW_SCROLLED` on the home feed triggers the final
  modal straight away.

### Modal

- Drawn by the accessibility service itself as a
  `TYPE_ACCESSIBILITY_OVERLAY` window (no "draw over other apps" permission
  needed).
- Full screen, dimmed background, consumes all touches. The only way out
  is the OK button.
- Soft modal: "Hey, let's get back to what matters." Button: "OK".
- Final modal: "No, no, no, Matty." with a second line underneath:
  "You don't want it this way." Button: "OK".
- Copy lives in `strings.xml`.
- If Instagram leaves the foreground while a modal is up, remove it (for
  the final modal, treat that as acknowledged).
- Never stack a second modal on top of one that's already showing.

### OK actions

- Soft modal: remove the overlay, find the Home tab with the existing
  `findHomeTabNode`, click it twice about 150 ms apart (Instagram treats a
  double tap on Home as scroll to top and refresh), then advance the stage.
- Final modal: remove the overlay, `performGlobalAction(GLOBAL_ACTION_HOME)`.

## Testing helpers

- A debug-only broadcast receiver driven by
  `adb -s R5CX92M16GR shell am broadcast ...` to: reset to stage 0, jump to
  a given stage, and simulate the date rolling over.
- Logcat lines (same tag style as the existing service) for: home feed
  detected, reel counted (with key), stage change, modal shown, OK action.
- Unit tests for the ladder logic: counting, dedupe, stage advance,
  midnight reset.

## Acceptance criteria

- [ ] 5 reels on the home feed are free on a fresh day; the 6th shows the soft modal.
- [ ] Photo and carousel posts never count.
- [ ] Scrolling back over counted reels doesn't recount them.
- [ ] OK on the soft modal lands at the top of a refreshed home feed.
- [ ] Next limits are 4, then 3, then any scroll shows the final modal.
- [ ] OK on the final modal goes to the Android home screen.
- [ ] Modals can't be dismissed by tapping outside, swiping or Back.
- [ ] Everything resets to 5 after local midnight.
- [ ] Stage survives force-stopping Instagram and rebooting the phone.
- [ ] Reels tab redirect still works, with no redirect loop.
- [ ] URL cleaner still works.
- [ ] Unit tests and CI build pass; APK installs with `adb install -r`.
- [ ] `README.md` and `AGENTS.md` updated to describe the feature.
