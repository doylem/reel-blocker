<div align="center">

# 📵 Reel Blocker

**A free, tiny Android app that blocks Instagram Reels — nothing else.**

[![Build APK](https://github.com/doylem/reel-blocker/actions/workflows/build.yml/badge.svg)](https://github.com/doylem/reel-blocker/actions/workflows/build.yml)
[![Latest release](https://img.shields.io/github/v/release/doylem/reel-blocker)](https://github.com/doylem/reel-blocker/releases/latest)
[![Platform](https://img.shields.io/badge/platform-Android%208.0%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tools/releases/platforms)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

</div>

Works on **Instagram**, **Facebook** and **YouTube Shorts**. Feed, Stories,
DMs, Marketplace, posting and normal YouTube videos all work exactly as
normal. You can watch one reel (say, one a friend
sent you), but the moment you swipe on to a second, you're bounced out: back
to wherever you opened it from (a chat, the feed), or to your Home tab. No
subscription, no account, no ads, no analytics, and no network permission —
the app doesn't even request internet access.

Built as a free/DIY alternative to paid "Reels blocker" apps, for anyone who
wants their feed and DMs but not the infinite-scroll video trap.

## How it works

Android's `AccessibilityService` API lets an app — with your explicit,
revocable permission — inspect the on-screen content of other apps. This one
is scoped to `com.instagram.android` only (see
`accessibility_service_config.xml`); it cannot see or act on any other app.

It watches for the accessibility label Instagram itself attaches to the
immersive Reels player (the text a screen reader would announce), e.g.:

```
Reel by someuser. Double tap to play or pause.
```

One reel is allowed. When a second one appears (a different label, or the
player scrolls to another reel), the service taps your Home tab for you, or
presses Back if there's no tab bar on screen. Leaving the player resets the
allowance. It
deliberately does *not* match the wording Instagram uses for an inline
"Suggested Reel" card in your normal Home feed (`"Suggested Reel by
someuser, 41 comments, ..."`). Those are covered by the Home feed scroll limit
below instead.

## Home feed scroll limit

The Home feed never ends. The app gives you a daily scroll allowance,
measured in screen lengths, that shrinks each time you use it up. Instagram
and Facebook each have their own allowance (YouTube's feed isn't limited,
only Shorts):

| Stage | Home feed scroll allowed | When exceeded |
|-------|-------------------------|---------------|
| 0 | 2.5 screens | "Hey, let's get back to what matters." OK scrolls Home back to the top and refreshes |
| 1 | 2 screens | Same |
| 2 | 1.5 screens | Same |
| 3 | ¼ screen | Final modal. OK closes Instagram |

- It only measures how far down the feed you've got. It doesn't look at
  what's in the feed. Scrolling back up, then down over the same ground,
  doesn't add distance.
- The distance goes back to zero when you press OK or leave Instagram. The
  stage doesn't: it only resets to 0 at local midnight. It's stored on the
  phone, so it survives restarts and reboots.
- The modal is a full-screen accessibility overlay. Tapping outside it,
  swiping or pressing Back won't dismiss it. Only OK will.

Debug builds accept these `adb` broadcasts for testing:

```
adb shell am broadcast -a com.example.reelblocker.DEBUG_RESET              # both apps back to stage 0
adb shell am broadcast -a com.example.reelblocker.DEBUG_RESET --es app facebook   # just one app
adb shell am broadcast -a com.example.reelblocker.DEBUG_SET_STAGE --ei stage 2
adb shell am broadcast -a com.example.reelblocker.DEBUG_ROLL_DATE          # pretend it's a new day
adb shell am broadcast -a com.example.reelblocker.DEBUG_DUMP --ez on true  # full tree dump on/off
adb logcat -s ReelBlockerFeed:D
```

## Install

### Option A — prebuilt APK (fastest)

Check the [Releases](../../releases) page for a prebuilt `app-debug.apk`.
Download it to your phone and skip to [Enable the service](#enable-the-service)
below.

### Option B — build it yourself with GitHub Actions (no Android Studio needed)

This repo builds itself on GitHub's free hosted runners (they come with the
Android SDK preinstalled) via `.github/workflows/build.yml` — no local
install, no disk space used beyond this folder.

1. Fork or clone this repo, and push it to your own GitHub repo.
2. Open your repo's **Actions** tab. A "Build APK" run should already be in
   progress (triggered by the push). Wait for the green check (~2-3 minutes).
3. Open the finished run, scroll to **Artifacts**, and download
   `ReelBlocker-debug-apk` — it's a zip containing `app-debug.apk`.
4. Get that APK onto your phone (see below) and install it.

**Installing the APK:** the easiest way is `adb install -r app-debug.apk`
(see [Android Platform Tools](https://developer.android.com/tools/releases/platform-tools)
if you don't have `adb`) — this also sidesteps Android's "restricted
settings" block on newly sideloaded apps, so the Accessibility toggle in the
next step works immediately. If you instead tap the APK directly from Files/
Dropbox/etc. to install it, Android may block the Accessibility toggle for a
few minutes as an anti-malware measure; just wait it out or reinstall via
`adb`.

### Option C — Android Studio (if you already have it / want a debugger)

1. Install [Android Studio](https://developer.android.com/studio).
2. Open this folder as a project and let Gradle sync.
3. Connect your phone via USB with USB debugging enabled (Settings > About
   phone > tap "Build number" 7 times > Developer options > USB debugging).
4. Click Run ▶.

## Enable the service

1. Open the **Reel Blocker** app, tap **Open Accessibility Settings**, find
   **Reel Blocker** in the list, and turn it on. Android shows a standard
   warning about accessibility services being powerful — that's boilerplate
   for any app using this API, not a red flag specific to this one.
2. Open Instagram and tap into Reels — it should bounce you back to Home
   almost instantly.

## About the debug keystore

This project includes `keystore/debug.keystore`, a fixed Android debug
signing key committed directly into the repo. This is intentional and safe —
debug keys are meant to be shared (unlike release keys, which must stay
secret); Android Studio itself auto-generates one of these on every machine
using the same well-known alias/password. Committing a fixed one here means
every build — GitHub Actions or your own machine — is signed identically, so
`adb install -r` always updates in place instead of occasionally failing with
a signature mismatch. (If you're switching from some other build of this app,
you'll need to uninstall once first, since the old signature won't match.)

## If Reels isn't being blocked (or stops working after an Instagram update)

Instagram can change this label's wording at any time — this is the same
maintenance burden every accessibility-service-based blocker (free or paid)
has, there's no way around it.

1. Install `adb` if you don't have it (see above).
2. Turn on the tree dump with
   `adb shell am broadcast -a com.example.reelblocker.DEBUG_DUMP --ez on true`
   (or set `DEBUG_DUMP = true` in `ReelBlockerService.kt`, rebuild, and
   reinstall with `adb install -r app-debug.apk`).
3. Capture logs while opening Reels:
   ```
   adb logcat -s ReelBlocker:D ReelBlockerDump:D
   ```
   (If more than one device shows up in `adb devices`, pin the command to
   your phone with `-s <serial>` right after `adb`.)
4. Look for `NEAR-MISS candidate desc="..."` lines — these fire on any node
   whose description merely contains "reel", so they'll show you Instagram's
   current exact wording even if it no longer matches.
5. Update `isReelPlayerDescription()` in `ReelBlockerService.kt` to match the
   new wording, rebuild, reinstall.
6. Turn the dump off again (`--ez on false`, or set `DEBUG_DUMP = false`)
   once it's confirmed working, to stop the log spam and save a little
   battery.

If the Home feed limit stops kicking in, check `adb logcat -s
ReelBlockerFeed:D` while scrolling Home. Every feed scroll logs a `feed
scroll dy=… from=…` line. If there are none, Instagram has probably renamed
the Home feed's top-bar logo (currently `desc=Instagram Home Feed`). The dump
logs each node's `vis=`, `sel=`, `scroll=` and `bounds=` so you can find the
new one and update `isHomeFeedHeader()` in `ReelMatcher.kt`.

## Extending it

- To block Reels in other apps too (Facebook, YouTube Shorts), duplicate the
  package filter in `accessibility_service_config.xml` and add an
  app-specific description matcher alongside `isReelPlayerDescription()`.
- To block other Instagram surfaces (e.g. the Explore grid), find their
  accessibility label the same way (via `DEBUG_DUMP`) and add a matcher.

## Testing

The label-matching logic lives in a plain Kotlin object, `ReelMatcher`
(`app/src/main/java/com/example/reelblocker/ReelMatcher.kt`), kept free of
any Android framework types specifically so it's unit-testable without an
emulator. Tests live in `app/src/test/.../ReelMatcherTest.kt` and cover the
real captured label strings, case-insensitivity, and the "Suggested Reel"
Home-feed wording that must *not* match. They run automatically in CI (`gradle testDebugUnitTest`) before every build;
run them locally the same way if you have Gradle and the Android SDK
installed (this project doesn't commit a Gradle wrapper, to keep the repo
free of Android Studio requirements — see [Setup](#install) above).

The Home feed scroll limit's ladder logic (distance tracking, stage changes,
midnight reset) lives in `FeedLimiter`, which is also framework-free and
covered by `FeedLimiterTest`.

If you add a new matcher (e.g. for a different app or a different Instagram
surface), add it to `ReelMatcher` and cover it with a test the same way.

## Contributing

Issues and PRs welcome — especially reports of Instagram wording changes
that break detection (include the `NEAR-MISS` log line from step 4 above).
