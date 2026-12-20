# AGENTS.md — Reel Blocker project guide

## What this is

A tiny Android app that blocks Instagram Reels, Facebook Reels and YouTube
Shorts while leaving feeds, DMs, Marketplace and normal YouTube videos
usable. It's an `AccessibilityService`, scoped to `com.instagram.android`,
`com.facebook.katana` and `com.google.android.youtube` only, that watches
those apps' on-screen accessibility trees. In the immersive Reels player it allows
**one reel** (e.g. one a friend sent), and the moment you move on to a
second it bounces you out: it taps the app's Home tab if the bottom nav is
on screen, otherwise it uses system Back (which returns a reel opened from
DMs or the feed to where it came from). It also limits Home feed
scrolling, with a separate daily budget per app (see below).

Per-app logic lives in `ReelBlockerService` behind the `App` enum
(`INSTAGRAM`, `FACEBOOK`, `YOUTUBE`), each with its own `AppState` (its own
`FeedLimiter` and `ReelAllowance`). The pure classes are shared.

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
~1.2–2s indefinitely). The fix, in `ReelBlockerService.scanTree()`,
is to additionally require `node.isVisibleToUser` before treating a match as
real. Any future detection logic must preserve this visibility gate.

### Code layout

- `ReelMatcher.kt` — pure string-matching logic (no `android.*` imports),
  covering: the immersive Reels player label, a view-ID fallback (kept in
  case Instagram ever re-exposes resource IDs), and the bottom-nav Home tab
  label. Deliberately framework-free so it's unit-testable on the JVM without
  an emulator or Robolectric.
- `ReelBlockerService.kt` — the `AccessibilityService`. Walks the
  accessibility tree (`scanTree`, `findHomeTabNode`), calls into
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
  `android:packageNames` (comma-separated: Instagram, Facebook, YouTube) is
  what scopes the service to those apps. `flagReportViewIds` is needed for
  YouTube's resource IDs (without it the service sees none, even though
  `uiautomator dump` does). `android:canRetrieveWindowContent="true"` is required
  for tree inspection.
- `app/src/test/.../ReelMatcherTest.kt` / `FeedLimiterTest.kt` /
  `ReelAllowanceTest.kt` — JUnit unit tests for the three pure classes.
  Runs in CI via `gradle testDebugUnitTest` before every build.

### One reel at a time

`ReelAllowance.kt` (pure, JVM-tested) decides when to bounce out of the
immersive player. One reel is allowed per visit to the player; a second
one bounces you out. A "second reel" is either of:

- **a new player label:** `scanTree` returns the labels of every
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

### Facebook

Captured on device, Dec 2026, Facebook 591.0.0.12.56. Where it differs from
Instagram:

- **Tabs report `isSelected`** (`"Home, tab 1 of 6"`, `"Reels, tab 2 of 6"`,
  …; `ReelMatcher.facebookTabName`). The Home feed is any visible scrolled
  list that's at least half the window, while Home is the selected tab. That
  keeps Marketplace out. Facebook **removes the tab bar from the tree** while
  you're scrolled down, so the last tab seen selected is remembered
  (`AppState.facebookTab`) rather than re-read each scan.
- **The Reels player's video node is labelled just `"Reel"`**, the same for
  every reel. The per-reel key comes from the item: its caption (the label
  on the `"Reel"` node's parent) or, if there's none, the author from the
  `"View <author>'s reels"` button (`ReelMatcher.facebookReelKey`). Not
  both: the author loads a moment after the caption, and a two-part key made
  one reel look like two.
- **Inline Home feed videos are also labelled `"Reel"`**, so player keys are
  ignored while Home is the selected tab. A reel opened from the feed's
  Reels carousel still counts (verified on device). Facebook doesn't report
  Home as selected there.
- **Facebook's pager advances on a short drag** (a slow ~370 px drag moved
  to the next reel on device, where Instagram snapped back). So a nudge on
  Facebook really is a second reel, and bouncing is correct.
- **Soft OK:** the double tap on Home first needs the tab bar back. If the
  Home tab isn't in the tree, the service does one `ACTION_SCROLL_BACKWARD`
  on the feed to make the bar reappear, then taps (`doubleTapHome`).
- The pager is 1955 of 2340 px (83.5%), so it passes `isReelPager`'s 80%.
- Reels shared in Messenger open in the Messenger app
  (`com.facebook.orca`), which isn't covered.

### YouTube

Captured on device, Dec 2026, YouTube 21.50.522. Shorts and the Home feed
are limited; normal videos aren't.

- **YouTube exposes resource IDs**, unlike the other two. Each Short is a
  `reel_player_page_container` page in the `reel_recycler` pager
  (`ReelMatcher.isYouTubeShortPage`), 1978 of 2340 px. The service only sees
  IDs because of `flagReportViewIds`. Instagram's old view-ID fallback was
  removed when that flag went in, so Instagram's behaviour didn't change.
- **One fixed key (`yt:short`)**, which only means "the Shorts player is up".
  The page's channel and title labels load a moment after the page, so
  label keys made one Short look like two, and opening the Shorts tab
  bounced you at once. Moving on to another Short is caught by the pager
  check instead (`ReelAllowance.onPlayerScrolled`): YouTube reports
  `scrollDeltaY`, and passing half a page bounces. This also covers two
  Shorts in a row from the same channel.
- Like Facebook, **YouTube's pager snaps to the next Short on a short drag**
  (a ~400 px drag was followed by a 1190 px snap on device), so a nudge is a
  second Short.
- Tabs report `isSelected` (`Home`, `Shorts`, `Create`, `You`;
  `ReelMatcher.youTubeBottomTabName`). The chips along the top of Home
  ("Home", "Music", …) also report `isSelected` and one is labelled "Home",
  so they're excluded by their ID (`tabs_bar_text_tab_view`). The bounce
  taps the `Home` tab, or uses Back if the tab bar isn't on screen.
- **Home feed** (own budget, prefs `feed_limit_youtube`): a visible scrolled
  `results` list whose parent is `view_pager`, while Home is the selected
  bottom tab (`ReelMatcher.isYouTubeHomeFeedList`, remembered in
  `AppState.selectedTab` like Facebook's). That keeps out Subscriptions,
  You and the watch page.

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
accessibility-tree-walking code in `ReelBlockerService` (`scanTree`,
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
  `scanTree()`.
- **Add another app** (e.g. YouTube Shorts): add its package to
  `accessibility_service_config.xml`'s `android:packageNames` (comma-
  separated), add an entry to the `App` enum in `ReelBlockerService` (with
  its own prefs name for a separate budget), and fill in the `when (app)`
  branches: player detection in `scanTree`, the Home feed check in
  `onFeedEvent`, and the Home tab in `findHomeTabNode`. Capture the labels
  first (`uiautomator dump` works for screens without playing video; the
  service's `DEBUG_DUMP` works always and also shows hidden nodes), put the
  string logic in `ReelMatcher` with tests, and see "Facebook" below for
  the kind of differences to expect.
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
