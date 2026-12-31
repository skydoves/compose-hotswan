---
name: hotswan
description: Hot reload a running Compose app and verify the change on screen with the `hotswan` CLI. Use after editing Compose UI code to see the result in seconds without rebuilding, to read or drive the app's screen (tap, type, scroll, navigate), to capture screenshots, and to diagnose reload failures. Android first; `--target desktop` / `--target ios` reload those apps too.
---

# HotSwan: edit, reload, verify

`hotswan` pushes code changes into the running app in seconds and tells you whether they reached the
screen. Use it instead of rebuilding and reinstalling. Add `--json` to any command for exactly one
compact JSON object on stdout (`watch` prints one per reload): `ok`, `exitCode`, and on failure `message`
and `remedy`. `warnings` lists edits a live reload could not carry.

The first command in a project reads the Gradle build once and can take a minute or more on a large
project; give it a long timeout (run `hotswan doctor` first). Later commands take about a second plus
the compile.

If `hotswan` is not installed, or `hotswan doctor` reports that no module applies the HotSwan plugin,
follow the `hotswan-setup` skill first. If the project applies HotSwan only behind a Gradle property (a
convention plugin that checks `-Psome.flag=true`), pass it to every command with `--gradle-arg
-Psome.flag=true`, or ask the user to list it under `"gradleArgs"` in `.hotswan/cli/config.json`.

## The loop

1. Make sure the app is running: `hotswan status` (exit 0; add `--target desktop` or `--target ios` for those apps)
   or start it with `hotswan run` (Android; `hotswan run --target ios` relaunches an iOS simulator app Xcode
   installed; run a desktop app the way you usually do).
2. Edit the code.
3. `hotswan reload --json` (optionally name the edited files: `hotswan reload path/to/File.kt --json`).
4. Read the result:
   - `ok: true`, `outcome: APPLIED` and `screen.changed: true`: the edit is live. Look at
     `screen.images.compare` (before | after | diff) or `screen.images.zoom` (the changed region; both
     absolute paths) to check it visually; `screen.textAdded` / `screen.textRemoved` list text that changed.
   - `screen.changed: false`: the reload worked but the current screen did not change. Navigate to the
     screen that uses the edited code (see below) and look again with `hotswan screenshot`. It is only
     evidence when `screen.compared` is true and `screen.beforeCapturedBeforePush` is not false.
   - `screen.notChecked`: the reload landed, but the screen was not compared (its value says why: a Compose
     Desktop window, an iOS app the CLI could not find, a locked device, or `--no-verify`). `screen.changed` is
     then null, not evidence either way: look at the app, or take `hotswan screenshot` where it is supported.
   - `outcome: NO_CHANGES`: no file changed since the last reload. If you did edit, name the file:
     `hotswan reload path/to/File.kt`.
   - `outcome: NO_CODE_CHANGE`: the compiled code did not change (a comment edit, or the app already has
     it). If the screen still looks old, the app is out of date: `hotswan run` (on iOS, rebuild from Xcode).
   - `outcome: COMPILE_ERROR`: fix `errors[]` (file, line, message) and reload again.
   - `outcome: RESTART_REQUIRED` (exit 4) or `APP_CRASHED`, or `warnings` about resource/manifest edits:
     `hotswan reload --restart` rebuilds, relaunches and walks back to the same screen (outcome
     `RESTARTED`). Trust its `screen` result only when `restart.returned` is true. Android only: on the iOS
     simulator rebuild and run the app from Xcode for `RESTART_REQUIRED`, and after `APP_CRASHED`
     `hotswan run --target ios` relaunches it.
   - `outcome: NOT_RELOADABLE` (exit 4) with a warning that a module "does not apply HotSwan": run the command
     in `remedy` (`hotswan setup --apply --module <path>`), then `hotswan run`. For resource or build edits,
     use `hotswan reload --restart`.
   - `outcome: NOT_RELOADABLE` (exit 4) with `notReloadable` (each a `declaration` and its `reason`): the edit
     changed code HotSwan leaves out of a hot reload, such as a generic function, so the app still runs the
     installed version. Run `hotswan reload --restart` (or `hotswan run`) to see it. Until then, later reloads
     apply and warn "still running the installed code of ..."; that is the same edit, not a new failure.
   - `outcome: NOTHING_APPLIED` or `NOT_RENDERED` (exit 5): the edit did not reach the screen; read `message`.
   - Anything else: read `message` and `remedy`; `report` points to an issue-ready `report.md`.

## Reading and driving the screen

- `hotswan ui tree`: the screen as an indented outline (`#id Role "text" [click,scroll] @x,y`).
- `hotswan ui tap "Settings"`: tap by visible text; also `tag=…`, `desc=…`, `#id` or `@x,y`.
- `hotswan ui type "Search" "coffee"`: type into a field (`hotswan ui type "text"` if there is one field).
- `hotswan ui scroll --down`, `hotswan ui scroll-to "Privacy policy"` (scrolls until it is visible).
- `hotswan ui wait "Loaded" --timeout 10s`, `hotswan ui back`.
- Add `--shot` to an action to save a screenshot after it settles.
- Every successful `ui` action is recorded. `hotswan journey save <name>` keeps the path to the current
  screen; `hotswan journey run <name>` (or `hotswan run --journey <name>`) walks it again after a restart.
- `hotswan screenshot`: saves a PNG (720px wide by default) and prints its path; read the image to see it.

## Diagnosing

- `hotswan doctor`: checks Java, adb, the device, the Gradle plugin, the running app and versions.
- `hotswan logs` (HotSwan and warning lines from the app's logcat, so Android only), `hotswan logs --crash`. On
  iOS a failed reload's `remedy` names the simulator's log.
- `hotswan report`: the last failed reload or build as Markdown for a bug report (compile errors are
  your code's and write no report).

## Exit codes

0 ok · 1 failed (compile error, refused push, crash) · 2 usage · 3 not ready (no device, app, or
plugin) · 4 restart required · 5 the edit did not reach the screen · 6 not found (a selector, a journey
or its next step, nothing moved, a wait timed out).

After you change build files (including `hotswan setup`), run `hotswan run` before the next reload.

Resource value edits (`res/values/*.xml`), manifest and build file edits are not hot reloaded live; use
`hotswan reload --restart` (it walks back to the screen) or `hotswan run` on Android, and rebuild from Xcode on iOS.

On the iOS simulator (`--target ios`, with `--udid` when several are booted) `reload` compares the screen as on
Android, and `status`, `screenshot`, `ui tree`, `find`, `wait`, `tap` and `journey` work too. A warning that the
app was started without `HOTSWAN_NATIVE_BLOCKS=1` means every edit takes the slower full simulator reload:
`hotswan run --target ios` relaunches it with the reload delta on (it builds nothing). A warning that the app runs
a framework an earlier full reload delivered means the same until the app restarts; a relaunch loses the app's
state, so relaunch when the slow reloads matter, not after every one. `ui` there goes
through the app's own actions only, and the iOS runtime publishes taps only: there is no tap at a point
(`@x,y`), no `scroll`, `type`, `long-tap`, `back` or `press`, and `scroll-to` finds only a node already on
screen (each answers with the reason). Tap the app's own back button by its text, and reach a node off screen
by tapping what leads to it. A system dialog (a permission prompt) is not part of the app's screen and cannot
be tapped. On a desktop app (`--target desktop`) only `reload` and `status` work: the desktop runtime does not
publish its screen yet, so `ui` and `journey run` refuse with the reason (exit 3; exit 2 for `press`, `back`
or a point), and the CLI takes no screenshot of a desktop window, so look at the window itself.
