# AGENTS.md — Reel Blocker project guide

## What this is

A tiny Android app that blocks Instagram Reels while leaving feed/DMs
usable. It's an `AccessibilityService`, scoped to `com.instagram.android`
only, that watches Instagram's on-screen accessibility tree. In the
immersive Reels player it allows **one reel** (e.g. one a friend sent), and
the moment you move on to a second it bounces you out: it taps Instagram's
Home tab if the bottom nav is on screen, otherwise it uses system Back
(which returns a reel opened from DMs to the chat). It also limits Home feed
scrolling (see below).

It's built to require zero local Android tooling: all builds run on GitHub
Actions, and the only local tools needed are `git` and `adb`. See
[README.md](README.md) for end-user install instructions — this file is for
whoever is extending or maintaining the code itself.

## Architecture

### Detection strategy

Instagram does **not** expose `viewIdResourceName` to the accessibility tree
at all (confirmed via a real `adb logcat` full-tree capture — every node came
back `id=-`). So detection keys off `contentDescription` instead: the label
Instagram attaches to the immersive Reels player for screen-reader users,
e.g.:

```
Reel by shahin_doors. Double tap to play or pause.
```

This is matched by `ReelMatcher.isReelPlayerDescription()` — `startsWith("Reel
by")` AND `contains("Double tap to play or pause")`. The `startsWith` check
is deliberate: Instagram's Home-feed inline "suggested reel" cards use a
different, non-immersive wording (`"Suggested Reel by someuser, 41 comments,
..."`), which must **not** trigger a redirect, or ordinary feed scrolling
would be constantly interrupted.

### The off-screen-node trap (already hit and fixed once — don't reintroduce)

Content-description matching alone isn't sufficient, because Instagram keeps
the Reels tab's `ViewPager` page (and its accessibility nodes) instantiated
in the tree even while you're on Home — it's just positioned off-screen, not
destroyed. A pure tree-wide description match will keep finding that stale
node forever and loop the redirect on every polling cycle (this was observed
live: the app snapped back to Home once, then kept re-triggering every
~1.2–2s indefinitely). The fix, in `ReelBlockerService.collectReelPlayerKeys()`,
is to additionally require `node.isVisibleToUser` before treating a match as
real. Any future detection logic must preserve this visibility gate.

### Code layout

- `ReelMatcher.kt` — pure string-matching logic (no `android.*` imports),
  covering: the immersive Reels player label, a view-ID fallback (kept in
  case Instagram ever re-exposes resource IDs), and the bottom-nav Home tab
  label. Deliberately framework-free so it's unit-testable on the JVM without
  an emulator or Robolectric.
- `ReelBlockerService.kt` — the `AccessibilityService`. Walks the
  accessibility tree (`collectReelPlayerKeys`, `findHomeTabNode`), calls into
  `ReelMatcher` for the actual string matching, and performs the redirect
  (`goHomeOrBack`). Also has an optional full-tree logging mode
  (`DEBUG_DUMP`) and a permanent low-cost "near-miss" log line (any node
  whose description merely contains "reel", cheap since it's a simple
  substring check) for diagnosing future Instagram wording changes.
- `ReelAllowance.kt` — pure "one reel at a time" logic for the immersive
  player (see "One reel at a time").
- `FeedLimiter.kt` — pure (framework-free) ladder logic for the Home feed
  scroll limit: per-session distance tracking, stage advance, midnight
  reset, "never stack modals". Persistence and "today" are injected (`Store`,
  `today: () -> String`) so it's JVM-testable; the service backs `Store`
  with SharedPreferences (`feed_limit` prefs: `stage`, `date`).
- `FeedModalOverlay.kt` — the full-screen `TYPE_ACCESSIBILITY_OVERLAY`
  modal (no overlay permission needed). Focusable so Back is delivered to
  it and swallowed; clickable root so all touches are consumed.
- `MainActivity.kt` — trivial status screen (shows whether the accessibility
  service is currently enabled) + a button that opens Accessibility settings
  directly.
- `app/src/main/res/xml/accessibility_service_config.xml` — service config;
  `android:packageNames="com.instagram.android"` is what scopes the service
  to Instagram only. `android:canRetrieveWindowContent="true"` is required
  for tree inspection.
- `app/src/test/.../ReelMatcherTest.kt` / `FeedLimiterTest.kt` /
  `ReelAllowanceTest.kt` — JUnit unit tests for the three pure classes.
  Runs in CI via `gradle testDebugUnitTest` before every build.

### One reel at a time

`ReelAllowance.kt` (pure, JVM-tested) decides when to bounce out of the
immersive player. One reel is allowed per visit to the player; a second
one bounces you out. A "second reel" is either of:

- **a new player label:** `collectReelPlayerKeys` returns the labels of every
  *visible* player node whose on-screen part fills at least 40% of the window
  (`ReelAllowance.fillsEnoughOfScreen`). Mid-swipe, both reels pass that
  bar near the halfway point. Without it, a small nudge that showed the next
  reel's edge bounced you out (seen on device). Blind spot: two reels in a row by the
  same account have the same label.
- **the pager moving:** a `TYPE_VIEW_SCROLLED` while the player is up, from a
  list at least 80% of the window height (`ReelAllowance.isReelPager`, which
  keeps out comment sheets), whose net `scrollDeltaY` passes half the list
  height. A small drag that snaps back doesn't count.

The allowance resets once the player has been *observed* gone (a scan
finds no visible player node) for 1.5 s. That covers both leaving on your
own and being bounced out. A long quiet spell with the player still up
never resets it, and a brief flicker doesn't either. The bounce is sticky
until then, so if it doesn't take, it retries (after `COOLDOWN_MS`) rather
than treating the reel left on screen as a fresh first one.

Logs (tag `ReelBlocker`): `Reels player: N reel(s) seen`, `player scroll
dy=…`, `Second reel (…) — bouncing out`.

### Home feed scroll limit

Scrolling the Home feed has a daily allowance, in screen lengths, that
shrinks: 2.5, then 2, then 1.5 screens, and after that a quarter screen of Home feed scrolling shows a final
modal whose OK sends you to the Android home screen. The stage resets at
local midnight. Feed content is deliberately not inspected: no reel
detection, no per-item keys. See README for the user-facing description.

- **Home feed gate:** the event is `TYPE_VIEW_SCROLLED`, no immersive Reels
  player is visible (the redirect runs first and short-circuits), and the
  scrolled list is the Home feed (`isHomeFeedList`). That means its parent
  (the Home ViewPager page) is `isVisibleToUser` and also holds the top-bar
  logo `desc="Instagram Home Feed"` (`ReelMatcher.isHomeFeedHeader`). The
  list must also be at least half the window height
  (`FeedLimiter.isMainFeedList`), which keeps out the stories tray. Don't
  use the bottom-nav Home tab for this: a device capture showed Instagram
  never sets `isSelected` on any tab, so the first version of this gate
  never fired. The logo node collapses to zero height (`vis=false`) once you
  scroll, but stays in the tree, so its own visibility isn't checked; the
  page's visibility is the gate.
- **Distance:** `FeedLimiter.ScrollSample` carries `scrollDeltaY` and the
  list height (pixels → screens). Instagram's feed RecyclerView does report
  `scrollDeltaY` (device capture, Dec 2026), but only if the service gets
  every scroll event. That's why `notificationTimeout` is **0**: at 100 ms
  the system dropped about 40% of scroll events, and their deltas with them.
  To keep the cost down, the full-tree Reels scan is rate-limited in code
  (`SCAN_INTERVAL_MS`, with a trailing scan). Events with `dy = 0` are
  ignored. Instagram fires several of those every time it opens; when stage
  3 counted any scroll event, that locked you out of the app. There is
  deliberately no `fromIndex` (row) fallback: each post is several rows, so
  it overcounted 4–5×, and rows shift when posts load in. Progress is the
  furthest point reached below the highest point seen, so scrolling back up
  and down again doesn't add.
- **Leaving Instagram:** the service only receives Instagram's events, so it
  can't see the launcher come forward. While a modal is up or a session is
  in progress, it polls `windows` once a second (this needs
  `flagRetrieveInteractiveWindows`) and resets the session and drops the
  modal once no Instagram application window is left. A dropped modal
  counts as acknowledged: a soft one still advances the stage, so leaving
  Instagram can't be used to dodge it.
- **Soft OK:** taps Home twice, 150 ms apart (Instagram treats that as
  scroll to top and refresh), then ignores feed scrolls for 2 s.
- **Debug broadcasts** (only registered in debuggable builds, and only
  accepted from senders holding `android.permission.DUMP`, i.e. `adb shell`):
  `DEBUG_RESET`, `DEBUG_SET_STAGE --ei stage N`, `DEBUG_ROLL_DATE`,
  `DEBUG_DUMP --ez on true|false` (all under `com.example.reelblocker.`).
  Logs go to the `ReelBlockerFeed` tag. Every feed scroll logs its raw
  `dy`/`scrollY`/`from`/`to`/`items`, which is what to check if distances
  look wrong on a new Instagram build.

## Build / CI / release pipeline

- **Build:** GitHub Actions (`.github/workflows/build.yml`), triggered on
  push to `main`/`master`, or manually via `workflow_dispatch`. Runs
  `gradle testDebugUnitTest` then `gradle assembleDebug` on GitHub's hosted
  runners (Android SDK preinstalled — no wrapper or local SDK needed). The
  built APK is uploaded as the `ReelBlocker-debug-apk` workflow artifact.
- **Releases:** built APKs are attached to tagged GitHub Releases (see the
  [Releases page](../../releases)) rather than committed into the repo —
  committing binaries directly bloats git history and was tried and reverted
  once already; don't reintroduce that pattern.
- **Signing:** the repo commits a fixed `keystore/debug.keystore` (standard
  Android debug alias/password: `androiddebugkey` / `android`), referenced
  from `app/build.gradle`'s `signingConfigs.debug`. This is intentional and
  safe — debug keys aren't secret, Android Studio generates an equivalent one
  locally on every machine. The point is that every build (CI or local) is
  signed identically, so `adb install -r` always updates in place instead of
  hitting `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. (Switching *to* this fixed
  keystore from some other signature requires one uninstall/reinstall; after
  that, updates apply cleanly.)
- **Package name:** `com.example.reelblocker`. Service class:
  `.ReelBlockerService`. A **fresh install** (not an update) resets the
  Accessibility toggle — re-enable at Settings > Accessibility > Installed
  apps > Reel Blocker. Also, installing via `adb install` (rather than
  tapping the APK from Files/Dropbox/etc.) skips Android's "restricted
  settings" block on newly sideloaded apps, so the toggle works immediately.

## Testing

Unit tests cover `ReelMatcher` (string matching), `FeedLimiter` (the ladder
and scroll-distance tracking) and `ReelAllowance` (one reel at a time). The
accessibility-tree-walking code in `ReelBlockerService` (`collectReelPlayerKeys`,
`findHomeTabNode`, `dumpTree`) depends on `android.view.accessibility.*`
framework types and is not unit tested; it's exercised by manual on-device
testing instead (see README's troubleshooting section for the `DEBUG_DUMP`/
`adb logcat` workflow). If you refactor tree-walking logic, prefer extracting
any new pure decision logic into `ReelMatcher` so it stays testable, rather
than growing untested logic inside the tree walk.

## Extending

- **Block other Instagram surfaces** (e.g. the Explore grid): capture its
  accessibility label via `DEBUG_DUMP`, add a matcher function to
  `ReelMatcher`, cover it with a test, then call it from
  `collectReelPlayerKeys()`.
- **Block Reels-equivalent content in other apps** (Facebook, YouTube
  Shorts): add the target package to
  `accessibility_service_config.xml`'s `android:packageNames` (colon-
  separated list) and `INSTAGRAM_PACKAGE`-style checks in
  `ReelBlockerService`, then add app-specific matchers to `ReelMatcher` (the
  label wording will differ per app).
- Whatever you add, preserve the `isVisibleToUser` gate (see "The
  off-screen-node trap" above) — it's easy to reintroduce the redirect loop
  by matching on tree presence alone.

## Known limitations / maintenance burden

- Instagram can change the Reels player's accessibility label wording at any
  time, silently breaking detection. There's no way around this — it's the
  same burden every accessibility-service-based blocker (free or paid) has.
  The `NEAR-MISS` log line exists specifically to make re-diagnosing this
  fast: it fires on any node whose description merely contains "reel",
  whether or not it currently matches, so a fresh device capture will show
  the new wording immediately.
- No automated on-device/instrumentation testing exists (would require an
  emulator or physical device in CI); all tree-walking behavior is verified
  manually. If this becomes painful, consider Robolectric for
  `AccessibilityNodeInfo` shadows rather than a full instrumentation suite.
