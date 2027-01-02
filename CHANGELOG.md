# Changelog

## Unreleased

### New

- **The CLI drives an app on the iOS simulator.** With `--target ios` (and `--udid` when several are booted),
  `hotswan reload` compares the screen before and after the reload as it does on Android, and `status`, `ui tree`,
  `ui find`, `ui wait`, `ui tap` and `journey` work there too. The CLI finds the app from the port its HotSwan runtime
  published, and asks `lsof` which process serves that port, so no bundle id has to be named and an app on
  another simulator is not taken for it. A reload that ends the app's process reports `APP_CRASHED`. The
  iOS runtime publishes taps only, so a tap at a point, `ui scroll`, `ui type`, `ui long-tap` and `ui press` answer
  with the reason. In `hotswan mcp`, the ui, journey and status tools take `target`, `udid` and `bundleId` per
  call. `hotswan status --target desktop` reports a running Compose Desktop app.
- **`hotswan run --target ios` starts the simulator app with the reload delta on.** The delta, the fast tier for
  most edits, opens only in an app process started with `HOTSWAN_NATIVE_BLOCKS=1`, which the IDE sets and a plain
  `xcrun simctl launch` does not: such an app took every edit on the full simulator reload, and the CLI result only
  said `NOT_RENDERED` and pointed at `hotswan logs`, which reads logcat. `hotswan run --target ios` relaunches the
  app Xcode installed with the variable, waits until the process it started serves HotSwan's port, and sets the
  variable for later launches on that simulator too. It builds nothing. A reload whose delta the app refused for
  this reason, or skipped because an earlier full reload moved the app, now says so with the remedy, and an iOS
  reload that did not reach the screen names the simulator's log instead of `hotswan logs`. iOS remedies that said
  to relaunch from Xcode or with a plain `simctl launch` name this command, and those that need a rebuild say
  Xcode, not `hotswan run`. The MCP `hotswan_run` tool takes `target`, `udid` and `bundleId`.

### Fixed

- **A full simulator reload no longer crashes on Compose Multiplatform 1.12 and newer.** The reload framework carries
  its own copy of Compose's Objective-C classes, but Kotlin/Native looks up the superclass of `ComposeContainerView`
  by name, and that lookup found the app's copy. Compose then refused the view with "CMPViewController's view must
  be a kind of CMPContainerView" and the app quit. A class lookup made from the reload framework now finds the
  framework's own copy. If the Xcode toolchain cannot build that lookup, the build says so and the reload framework
  links as before.
- **A class with an `isX` and an `x` property no longer fails the build.** Two properties whose accessor names
  collide, such as `isOpen` and `open` (both `setOpen`), `Accent` and `accent` (both `getAccent`), or two
  `by mutableStateOf` properties named that way, failed with `Platform declaration clash` on an accessor such as
  `access$setOpen$p`: HotSwan's copy reaches a private field from outside its class, and Kotlin gives that reach the
  accessor name the other field's has. A class, object or file whose copy reaches a field of such a pair now stays
  native, and HotSwan names the pair with the remedy: renaming one of the two makes it hot-reloadable. The check errs
  toward keeping a class native, so a pair that would have compiled (two different reference types, say) stays native
  too.
- **A reference to a private property with its own getter no longer crashes the build.** A function such as
  `fun f() = run(::accent)` over `private val accent: Color get() = ...` (a custom or `by` getter, or a custom setter
  the reference calls) failed with `Backend Internal error: Exception during IR lowering` and `Dispatch receiver type
  ..._INTERP is not a subtype of ...`: HotSwan's copy of the function called the property's private accessor from
  outside its class. Such a function is now left out of the copy, and the rest of its class is copied as before. The
  same holds for `val r = ::count; r.set(1)` when `count` has a `protected set` in a superclass from another package.
- **The literal fast path works when a convention plugin applies HotSwan.** With HotSwan applied from `build-logic`,
  no build script names it, and every literal edit took a full Gradle reload (`reason=gate-closed`). For a literal-only
  edit in such a module the IDE plugin now asks Gradle, once per build-file state, and opens the fast path where
  HotSwan's `literalPatching` is on and HotSwan instruments the module's compile. That answer also sees an opt-out no
  script shows (a convention plugin's), so the fast path stays closed there. A module whose script names HotSwan costs
  no Gradle run, and its answer now reads `hotswan.literalPatching` from `gradle.properties` and from an
  `ORG_GRADLE_PROJECT_` variable, as Gradle does.
- **Two CLI reloads in one project no longer fail each other.** `hotswan watch` beside a manual or MCP reload ran two
  Gradle builds in one directory, and one could fail on files the other was regenerating (a KSP task's outputs, for
  one). A reload or `hotswan run` now waits for the one before it, from its change scan to its screen check, and says
  which process it waits for (`timing.lockWaitMs` in `--json`). Android Studio's own reloads are not part of this yet.
- **`hotswan logs --follow` no longer streams every app's log when your app is not running.** It now answers as
  `hotswan logs` does: the app is not running, and `hotswan run` starts it.
- **A reload on Compose Desktop says that the screen was not compared.** `--json` carries `screen.notChecked` with
  the reason (also for `--no-verify`, a locked device and an iOS app the CLI could not find), and `screen.changed`
  stays null, so a skipped check no longer reads as a passed one.
- **`hotswan doctor` no longer fails without adb when a desktop app or an app on a booted simulator can be reloaded.** It also
  names the HotSwan app running on each booted simulator.
- **`hotswan mcp` works with several booted simulators.** The server takes `--udid`, `--bundle-id` and `--ios-entry`
  next to `--target`, and tool calls take a simulator, a target, a module and a variant (reload), a module, variant
  and activity (run), `since` and `lines` (logs), and `shot` (ui actions, with the image in the answer).
- **`hotswan ui scroll` exits 6 when nothing moved**, as the help and the agent skill say (it exited 1). A scroll that
  could not be sent, or a screen that could not be read after it, still exits 1, with the reason (2 on the iOS
  simulator, where no scroll can be sent).
- **`hotswan ui wait` says when the screen could not be read**, for example after a crash, instead of a timeout, and
  a timeout names `hotswan ui tree`.
- **A `--shot` that fails says why** (`screenshotError` in `--json`) instead of leaving the screenshot out silently.
- **`hotswan screenshot --target ios` with no simulator booted** exits 3 with the step to boot one, as reload does.
- **`hotswan run` tells a slow app from a missing plugin.** When the app started HotSwan's server but it did not
  answer within 30 s, it no longer asks whether the plugin is applied. It clears the port file a previous run left
  before launching, so only this launch's server counts.

## 2.4.3

2.4.3 fixes `assembleRelease` in builds where AGP instruments your libraries' classes, which 2.4.2
broke, and the build failures and wrong results reported on 2.4.2: `allWarningsAsErrors`, Compose
Multiplatform 1.13 from Xcode, product flavors that start with an uppercase letter, a Service in its own
process, local unit tests with MockK or Robolectric. It adds `compiledUntilEdited`, which keeps code that runs every frame at compiled speed
until you edit it, `iosEnabled = false` for apps that hot reload only on Android or Desktop, and
`--gradle-arg` for the CLI.

### Upgrading

- **Update the IDE plugin and the Gradle plugin together, then run your app once before your first
  save.** With Gradle isolated projects, update the settings plugin to the same version too. As since
  2.2.0, a structural save into an app another HotSwan version built is refused before anything is
  applied, with a message saying to run the app once.
- **If you pinned ASM in your build script to get `assembleRelease` working on 2.4.2, remove the pin.**
  HotSwan no longer changes the ASM version your other Gradle plugins get.

### New

- **`iosEnabled = false` builds a module's iOS (Kotlin/Native) targets as they are without HotSwan,
  while Android and Desktop keep reloading.** HotSwan reaches the Kotlin Multiplatform libraries of
  your app module, and on their iOS targets it added its iOS runtime, compiler passes, reload tasks and
  Xcode build hooks, so an iOS framework with nothing to hot reload grew by megabytes. `dispatchRewriteEnabled = false`
  turned Android off as well. Set `hotSwanCompiler { iosEnabled.set(false) }` in the module you apply
  HotSwan to (the modules it reaches follow it, and a module's own block overrides), or
  `hotswan.iosEnabled=false` in `gradle.properties`, the route under Gradle isolated projects. Each
  iOS framework is then built as it is without HotSwan. The IDE leaves such a module out of a save's
  iOS reload and says so once, and asking Gradle for its iOS reload task fails with a message naming
  the option.
- **`compiledUntilEdited = true` runs your code compiled until you edit it, so code that runs every frame keeps its
  speed.** Every instrumented method ran in HotSwan's interpreter from launch, so a `Canvas` or a
  `drawWithCache { onDrawBehind { } }` block paid for interpretation on every frame: a screen of animated canvases
  dropped from 60 to a few frames per second once HotSwan was applied, before any edit. With the option on, each class
  runs its compiled body until a reload changes it, and code you have not edited stays compiled when an edited caller
  calls it. On an API 34 emulator with 15 animated canvases, one canvas's draw block took about 30 µs, as without
  HotSwan, against about 1,700 µs, and janky frames fell from 50 to 77 % to 4 to 9 %. The code you edit then runs
  interpreted until the app is installed again, and what turns interpreted is the whole file or class you edit, with
  every lambda in it, so a screen in the same file as its `Canvas` takes the canvas with it. What compiled code stored
  in `remember` is built again the first time its file runs interpreted (an object's state starts over, and the log
  names it). An edit that compiled code reaches without asking HotSwan (a changed constructor, changed default arguments
  of a function that is not `@Composable`, a changed initializer in a file whose top-level or companion values other
  code can read, a new class that extends another class, a class HotSwan has no interpreted copy of) turns every class
  to the interpreter for the rest of the run and says so in the device log, and so does a reload run with
  `-PhotswanGroupKeys`. A `LaunchedEffect` that compiled code started before its file's first reload keeps its installed
  code until it starts again (the log names it), and so does a callback it handed to an object outside the screen (the
  log does not name it). Off by default: set `hotSwanCompiler { compiledUntilEdited.set(true) }` in the module you apply
  HotSwan to, or `-Photswan.compiledUntilEdited=true`. On Android,
  `adb shell setprop debug.hotswan.compiledUntilEdited true|false` overrides the build for every HotSwan app on the
  device until it is cleared or the device restarts. On Compose Desktop the option is on when any module on the
  classpath asks for it, and `-Dhotswan.compiledUntilEdited` in the app's JVM arguments overrides it. Android and
  Compose Desktop; iOS ignores it.
- **`hotswan` passes your Gradle arguments to every build it starts.** A project that applies HotSwan only
  behind a Gradle property (`-Plts.hotswan=true`, so that `check`, CI and release builds never configure it)
  could not be reloaded from the CLI: it read the project and ran the reload without that property, and `hotswan
  doctor` reported that no module applies the plugin. `--gradle-arg <arg>`, repeatable and accepted by every
  command, and a `gradleArgs` list in `.hotswan/cli/config.json` now go to every Gradle build the CLI runs, the
  project read included; a change to them reads the project again.

### Fixed

- **`assembleRelease` builds again when AGP instruments your libraries' classes, a regression in 2.4.2.** The
  HotSwan Gradle plugin declared ASM 9.11.1, and all the Gradle plugins of a build share one classpath, so Gradle
  replaced AGP's own ASM (9.9 under AGP 9.5) with HotSwan's. ASM 9.11 gives up computing a method's stack map frames
  past a new size limit, and AGP's instrumentation, which the Firebase Performance plugin asks to recompute the frames of
  library classes, failed on AppsFlyer 7.0.4 with `Error occurred while instrumenting class
  com.appsflyer.internal.AFb1ySDK` (`LimitExceededException: Too many operations`). 2.4.1 was not affected because its
  older ASM lost to AGP's. The Gradle plugin now carries its ASM inside its own jar, moved to a HotSwan package, and
  declares none, so the other plugins get the ASM they would get without HotSwan: `./gradlew buildEnvironment` shows
  AGP's ASM version unchanged. HotSwan's own copy is still ASM 9.11.1, so it reads class files up to Java 28. Its
  rewriting of your classes, which ran on ASM 9.11.1 in 2.4.2 too, now raises that limit to ASM's maximum, so a 49 KB
  method with a jump longer than 32 KB, which stopped it in 2.4.2, is rewritten.
- **A Service in its own process no longer takes hot reload away from your screen.** When code in a process other than
  the app's main one (a Service declared with `android:process=":worker"`, for example) ran a function HotSwan
  rewrote, HotSwan started a second reload server there, and it overwrote the `files/hotswan_v2_port` file that the
  IDE, `./gradlew :app:hotReloadDebug` and `hotswan reload` find the app through. From then on every edit went to that
  process, which shows nothing, while the reload reported `rendered` and the screen kept the old code. HotSwan now
  starts only in a process that hosts one of your app's Activities (read from the manifest, so an Activity declared
  with its own `android:process` keeps hot reload); every other process runs your code as compiled, as it does without
  HotSwan, and says once in logcat why. The reload's render check also counts the compositions in the process it
  reached, so a reload that re-composed nothing no longer reports `rendered`: in a process with no Activity it reports
  `not-rendered` and names the process, and in one that has not composed its screen yet it says the edit runs when it
  does. `adb shell setprop debug.hotswan.processGate false` and an app restart let every process start HotSwan as
  before; a reload that then reaches a process with no Activity is named before it is sent.
- **A module with `allWarningsAsErrors = true` builds with HotSwan applied.** HotSwan's compiler plugins reported what
  they noticed as compiler warnings, and `-Werror` counts every warning, so a module that compiles cleanly on its own
  failed with `warnings found and -Werror specified`: on the iOS simulator over a plain `remember` whose state a full
  reload resets, or a Compose entry the iOS warm restart cannot re-invoke, and on any target over a reload HotSwan
  reports as degraded. They are now the Kotlin compiler's `FIXED_WARNING`, which Gradle shows as `w:` and Xcode as
  `warning:`, which `-nowarn` does not hide, and which `-Werror` does not count, on every Kotlin version HotSwan
  supports. The messages are unchanged, and the one that says the interpreter runtime on the classpath is older than
  the plugin, kept at `--info` until now so that it could not fail such a build, is shown again.
- **A `tailrec` function builds under `allWarningsAsErrors` on Kotlin 2.5.** Kotlin 2.5 checks `tailrec` after the
  compiler plugins run, and HotSwan had made the function's body a call into the interpreter that no longer calls
  itself, so the build failed with `A function is marked as tail-recursive but no tail calls are found` on code that
  is fine. The rewritten function now gives up `tailrec`, and the compiled copy it runs when there is nothing to
  interpret keeps it, so a deep recursion still loops. `-Photswan.keepCompiledBodies=false` failed the same way and is
  fixed too.
- **Product flavors that start with an uppercase letter no longer fail the build.** HotSwan publishes each variant of a
  library for the app to resolve, with the variant's attributes copied from AGP's configuration for it. It looked that
  configuration up with its first letter lowercased, so with flavors such as `BRANDOne` and `BRANDTwo` it found
  nothing, both flavors' variants carried the same attributes, and Gradle failed the app's build with `Consumable
  configurations with identical capabilities within a project ... must have unique attributes`. Flavors that start
  with a lowercase letter were not affected.
- **An app on Compose Multiplatform 1.13 builds from Xcode, with the iOS reload delta tier on.** HotSwan's iOS runtime
  is built against Compose Multiplatform 1.11 so that it never moves your version, and its klib names every library it
  was compiled against, among them `ui-uikit-cinterop-utils`, which 1.13 renamed to `ui-uikit-cinterop-objcUtils`.
  HotSwan read that name as a library the runtime needs, turned the delta tier off for every 1.13 app, and then the
  packaging step after `embedAndSignAppleFrameworkForXcode` failed Gradle's check of a cache directory that was never
  created, which failed the Xcode build itself. The runtime uses nothing from that library, so HotSwan now refuses a
  library missing from the build only when a klib imports from a package that none of the libraries it depends on
  declares, read with the Kotlin/Native distribution's own `klib` tool, and the packaging step takes its own "tier is
  off" path when the cache directory or the framework is missing (and fails, naming why, when you run it by name). A
  library that is really missing, such as `kotlinx-serialization-json` in an app that does not depend on it, still
  turns the tier off by name, and in the module that links the framework the message names the packages nothing
  provides and says to add their library there, instead of calling the gap expected.
- **The Compose Multiplatform version note prints once per build.** Outside the tested range (Compose Multiplatform
  1.10.0 to 1.12.x) HotSwan prints a heads-up, and it printed it once for every Kotlin Multiplatform module it was
  applied to, iOS targets or not, nine times in one Android `installDebug`. It now prints once per build, only from
  a module whose iOS targets HotSwan wires, so not with `iosEnabled = false`.
- **On Android, an edit to a generated or anonymous class HotSwan cannot reach reads as not hot reloadable instead of
  applied.** An edit inside a lambda you pass to an inline function in a constructor or property initializer, such as
  `flowOf(…).map { … }` in a ViewModel, lands in a class kotlinc generates in your module
  (`DetailsViewModel$special$$inlined$map$1$2`), whose `emit` kotlinx.coroutines calls as compiled code. HotSwan has no
  entry point into such a class, so the edit never ran, not even for a new ViewModel, while the reload read as applied
  and a later `hotswan reload --restart` said there was nothing to push. The same held for every anonymous object,
  local class and class kotlinc generates for a lambda (a `collect { }` inside a coroutine, for example) outside the
  functions HotSwan hot reloads. An edit to such a class now makes `hotswan reload` answer `NOT_RELOADABLE` (exit 4),
  naming the class and why in `notReloadable`, and the IDE shows the reload as partial, or as not applied when nothing
  else changed. The app no longer records the class as held, so `hotswan reload --restart` rebuilds and reinstalls
  instead of finding nothing to push. Once reported, the class is listed as still running its installed code (a note
  in the IDE, a warning in the CLI) rather than reported again on every later save. A reload with nothing new to push
  while such an edit is pending answers `NOT_RELOADABLE` too, and `--restart` restarts for it, an earlier edit to a
  declaration HotSwan does not hot reload included. Lines added above such a class, which move the source positions
  Compose writes into it, are not an edit. The check sees classes only: a lambda kotlinc compiles to `invokedynamic`
  has no class of its own, and an edit to one is not covered. `adb shell setprop debug.hotswan.localClassVerdict
  false`, then a restart of the app, turns the report off.
- **Local unit tests run your code as compiled, so MockK mocks and Robolectric tests behave as they do without
  HotSwan.** HotSwan put a module's interpreter baseline on its local unit-test classpath, and since 2.4.2 those of its
  libraries too, so `test<Variant>UnitTest` ran most calls between your classes in HotSwan's interpreter. The
  interpreter runs the class bytes the build packaged, so it bypasses anything that changes the loaded classes at run
  time: a MockK inline mock of a final class (`mockk<Repository> { every { value() } returns "stub" }`) ran the real
  `value()` when another class called it, and failed with `NullPointerException: invoke
  kotlin/jvm/functions/Function0.invoke()Ljava/lang/Object; on null receiver`. Under Robolectric HotSwan also started
  from its startup initializer over the app's merged assets, and a unit test opened a reload socket. Unit tests have
  nothing to hot reload, so their classpath no longer carries a baseline, HotSwan does not start under Robolectric, and
  every instrumented call runs its compiled code. A hoisted composable lambda (a `@Composable {}` content lambda that
  captures nothing, which Compose moves into `ComposableSingletons$<File>Kt`) had no compiled code to run outside the
  interpreter; it now keeps its compiled body behind the same check as every other function HotSwan rewrites, so it
  renders in a unit test. On a device it still runs in the interpreter and hot-reloads as before, and the baseline and
  the classes a reload pushes are unchanged; a holder missing from a broken install now runs as compiled instead of
  painting nothing. `-Photswan.unitTestBaseline=true` puts the baseline back on the unit-test classpath and interprets
  the tests as before. Instrumented tests on a device (`androidTest`) still run the app's code in the interpreter, so an
  inline mock of an app class is bypassed there the same way.
- **A method overridden in a class HotSwan does not interpret runs that override when interpreted code
  calls it.** On a device, a call from interpreted code to an object whose class runs compiled (a
  nested or anonymous class, a class excluded with `hotSwanCompiler { exclude(...) }`, generated Java,
  or a class in a module built without HotSwan) ran the method of the class the call names whenever
  HotSwan interprets that class, so an override that exists only as compiled code was skipped. The
  interpreter now goes from the object's class up and runs the first class that overrides the method:
  interpreted if HotSwan interprets it, compiled otherwise. `adb shell setprop
  debug.hotswan.compiledOverrides false`, then a restart, brings back the previous dispatch. Local unit
  tests reach this only with `-Photswan.unitTestBaseline=true` (see above), where the system property
  `hotswan.compiledOverrides=false` does the same.
- **`hotswan run` and `hotswan reload --restart` start your app, not LeakCanary.** A debug build with
  a second launcher activity, which LeakCanary and other debug tools add, opened that tool's screen
  in some runs, and on an emulator without hardware keys nothing at all ("SYS_KEYS has no physical
  keys"). With two launchers `resolve-activity` answers with the system chooser, and the CLI then
  fell back to `monkey`, which picks one of them at random and needs hardware keys. The CLI now
  starts the first launcher activity the device lists for the app: the first enabled one in the
  merged manifest, where the app's own entries come before those merged in from libraries (one
  whose filter also has the DEFAULT category is listed first, and Android Studio prefers it too). An
  Android TV app with only a `LEANBACK_LAUNCHER` activity starts that one. `hotswan run --activity
  <class>` (a fully qualified class name, or `.Name` relative to the application ID) starts another
  one; once it starts it is remembered for the app,
  also by `reload --restart`, and `--activity=` forgets it. `hotswan run --json` reports the
  activity it started.
- **The CLI's progress lines are UTF-8 off a console.** Since 2.4.1 `--json`, `hotswan mcp` and redirected
  output are UTF-8, but the progress lines on stderr still used the Windows code page, so under Git Bash the `…`
  of "Reading the Gradle project" showed as a replacement character, and in a redirected log as `?`. stderr now
  decides for itself: the console's code page when it is a console (also when only stdout is redirected, as in
  `hotswan reload --json > out.json` in cmd), UTF-8 everywhere else.
- **`hotswan reload` shows a run's folder correctly on Windows.** The line with the screenshots printed
  `.hotswan/C:\path\to\project\.hotswan\runs\...` because it looked for `.hotswan/` with a forward slash; it now
  prints `.hotswan/runs/<id>` on every platform.
- **`hotswan` reads your project again when an `ORG_GRADLE_PROJECT_` variable changes.** The CLI keeps what Gradle
  says about your project until a build file changes. A build that applies HotSwan only when a Gradle property is set,
  given as an `ORG_GRADLE_PROJECT_<name>` environment variable, kept the answer of a run without it, with no module to
  reload. It also reads `org.gradle.isolated-projects`, which Gradle 9.7 and later take besides
  `org.gradle.unsafe.isolated-projects`, as Gradle does.

### In the IDE

- **The IDE starts your app, not LeakCanary, when it restarts the app for `RESTART_REQUIRED` and
  after `hotswan_build_and_install`.** The restart used `monkey`, with the same random pick, and the
  relaunch after the install took the system chooser's name for the app's launcher activity, so it
  opened the chooser instead of the app. Both now pick the activity the way the CLI does, an Android
  TV app's `LEANBACK_LAUNCHER` activity included, and say so in the log when the device lists none.
- **A Build variant the build script does not show is used as you wrote it.** The IDE checked the Build variant
  setting against the variants it found in the module's build script and refused any other as incomplete, so flavors
  that a convention plugin declares, or a variant of two flavor dimensions, never reached Gradle. A partial name the
  script does resolve, such as `dev` or `debug`, is still completed; any other name goes to Gradle, and when the
  module has no reload task by that name, the failure says the Build variant setting names none of its variants.
- **When no module can carry a save, the IDE says what Gradle reported.** Where the build scripts do not show which
  module reloads a file, the IDE asks Gradle and keeps the answer until a build file changes. It now asks again when
  HotSwan's Environment Variables change, so a build that applies HotSwan only when a Gradle property is set
  (`ORG_GRADLE_PROJECT_<name>=true` there) is read with that property. And instead of "apply the plugin" for every
  miss, the message names the application module Gradle reports without HotSwan's reload task, with the property
  route, or the several modules that have one, with the 'Gradle module path' setting, or says that asking Gradle gave
  no answer. `org.gradle.isolated-projects`, which Gradle reads from 9.7, counts as isolated projects too.

## 2.4.2

2.4.2 fixes the build failures, launch crashes and wrong results reported on 2.4.1: custom and
debuggable build types, apps compiled for Java 25, `when` type checks from Kotlin 2.4 and newer on
JDK 21, code and coroutines that run before the Application starts, out-of-memory crashes at launch
in large apps, local unit tests that call library code, and iOS instant reload with Koin Annotations.

### Upgrading

- **Update the IDE plugin and the Gradle plugin together, then run your app once before your first
  save.** With Gradle isolated projects, update the settings plugin to the same version too. As since
  2.2.0, a structural save into an app another HotSwan version built is refused before anything is
  applied, with a message saying to run the app once.
- **On an iOS simulator, the first instant reload after updating may run as a full reload once** if
  the app was installed by an earlier HotSwan version; later sessions are instant again, and
  rebuilding and reinstalling the app removes even that one.

### Fixed

- **A component sized with `width(IntrinsicSize.Max)` around a `ConstraintLayout` measures its content
  again.** An outlined button built this way rendered at its minimum width, with its label wrapping a
  few letters per line. `ConstraintLayout { }` is inline, so its measure policy is compiled into the
  calling module; the library compiles that policy with only `measure`, leaving the intrinsic
  measurements to `MeasurePolicy`'s default methods. HotSwan answered an interface default that an
  interpreted object does not override with its return type's default value, so the layout reported a
  max intrinsic width of 0. Such a default now runs its own body, as it does without HotSwan.
- **iOS instant and delta reloads work in a multi-module app that uses Koin Annotations.** Every
  reload was refused with "declared in more than one module: [org.koin.ksp.generated.module]".
  Koin's KSP declares `val <X>Module.module` in the package `org.koin.ksp.generated` in each module
  that has a `@Module` class, and the reload data keyed a top-level property by its name alone, so
  these extension properties looked like one declaration in two modules. A property's key now
  includes its receiver types, as Kotlin tells such properties apart; the key of a property without
  a receiver is unchanged.
- **An app whose Application constructor or `attachBaseContext` calls app code starts again.** The
  app crashed at launch with "Interpreter.dispatch called before the runtime was initialized": the
  call reached an instrumented class before Android publishes the Application, so HotSwan could not
  start yet. A function or method that runs that early now runs as compiled, and HotSwan starts as
  usual afterwards.
- **A coroutine started in the Application constructor or `attachBaseContext` no longer crashes the
  app at launch.** A `launch { }` written there failed with the same "Interpreter.dispatch called
  before the runtime was initialized": HotSwan rewrites each coroutine class to run through the
  interpreter, and the rewritten class kept no compiled code to run before HotSwan can start. It now
  keeps it, and runs it wherever the interpreter cannot run the class yet; once HotSwan has started,
  the coroutine continues through the interpreter, so editing it still hot-reloads. The same applies
  in a local unit test to a coroutine of a class that no interpreter baseline holds, which returned a
  default value and failed with a `NullPointerException`. `-Photswan.keepCoroutineCompiledBodies=false`
  restores the previous classes. This needs the `interpreter-runtime` of this release, which the
  plugin adds; with one older than 2.4.0 declared instead, the coroutine classes stay as they were
  and the build says why.
- **`when` type checks compiled with Kotlin 2.4+ and JDK 21 no longer crash in the interpreter.**
  With `jvmTarget` 21, Kotlin 2.4 compiles `when` type checks to `INVOKEDYNAMIC` calls against
  `java.lang.runtime.SwitchBootstraps.typeSwitch`, which `StackInterpreter.invokeDynamic` rejected
  as an unsupported bootstrap method. `StackInterpreter` now evaluates `SwitchBootstraps.typeSwitch`
  for ART and interpreted types, array types, `String`/`Int` constant labels, `null`, and
  `restartIndex` restarts.
- **Indexing the result of a composable call compiles again.** A function such as
  `stringArrayResource(R.array.names)[index]` failed the build with an `AssertionError` in the Kotlin
  compiler's array access (`correctElementType`). HotSwan wraps each composable call in `key(...)`, and
  the wrapper took the bare type parameter `T` of `key` as its type instead of the type of the call it
  wraps, so the array access saw no array. The wrapper now has the type of the wrapped call.
- **An anonymous object that a library calls back no longer crashes calling a local function.**
  With an `object : TimerTask() { … }` or an SDK listener whose method calls a local function of the
  enclosing method, the app crashed with `NoSuchMethodError: … access$load$deliver …` when the
  library invoked it. The class kept in the APK for such an object called an accessor only the
  interpreter's copy of its owner declares. The owner class now carries a stub for each, which runs
  the interpreted method, so editing the local function also hot-reloads.
- **A product flavor with "test" in its name builds again.** With a flavor such as `latest`,
  `assembleLatestDebug` failed with "Task with name 'extractLatestDebugInterpClasses' not found":
  HotSwan took `latestDebug` for a test compilation and left it out, while still wiring the variant.
  Test compilations are now recognised by how their name ends.
- **A custom build type other than `debug` builds again.** With a build type such as `staging` or
  `qa` (`create("staging") { initWith(getByName("debug")) }`), `assembleStaging` failed with "Task
  with name 'rewriteStagingSuspendLambdaShims' not found", and a library that declares such a build
  type failed the same way on `transform<BuildType>HotswanClasses`. HotSwan now instruments a
  variant exactly where it wires it: in an app module `debug` and the debuggable build types the
  next entry describes, in a library module `debug` only. A library's other build types build
  without HotSwan, and only its `debug` gets the `minSdk` 26 floor, so a library's own `tv` no
  longer raises the `minSdk` of the app variant that uses it.
- **Every debuggable build type of an app gets hot reload.** With a build type made debuggable on
  its own, such as `create("debugProd") { isDebuggable = true; matchingFallbacks += "debug" }`,
  HotSwan instrumented `debugProd` but added its runtime only to `debugImplementation`, so
  `compileDebugProdKotlin` failed with "Interpreter.dispatch not found". A debuggable build type
  without `debug` in its name, such as `billing`, failed earlier, with "Task with name
  'extractBillingInterpClasses' not found". HotSwan now instruments every debuggable build type of an
  app module, and adds its runtime to that build type's own configuration
  (`debugProdImplementation`), never to `implementation`, so the release build still carries none.
  `release` is left out even when made debuggable, and so is a debuggable build type with
  `isMinifyEnabled = true`, such as a `qa` copied from `release`: R8 removes the Compose classes the
  HotSwan runtime looks up, and the app crashed at launch. The build names such a build type and the
  remedy. A library module keeps `debug`, which the app's `debugProd` takes through
  `matchingFallbacks`; a library that declares its own `debugProd` builds it without HotSwan, so its
  code does not hot-reload there. An Android KMP library is instrumented only in a build whose tasks
  name the `Debug` build type: it is for `assembleDebugProd`, but for `assembleBilling` it compiles
  without HotSwan and the build says so.
- **A Kotlin Multiplatform module that uses SKIE configures again.** When HotSwan reached a module
  that applies SKIE (`co.touchlab.skie`) and declares an iOS framework, configuration failed with
  "Failed to query the value of property 'freeCompilerArgs'" caused by a
  `ConcurrentModificationException`. Reading the module's iOS simulator compiler arguments resolved
  its iOS compile classpath, and SKIE's hook on that resolution added to the arguments being read. A
  separate task now collects what HotSwan needs from the dependency modules when it runs, so reading
  the arguments resolves nothing. Because SKIE reads those arguments before that task runs, the first
  iOS simulator build after a clean compiles without them and says so; the next build includes them.
  HotSwan also said "This is non-fatal" about a module that failed to configure, right before the
  build failed. That warning now says whether the build fails.
- **Local unit tests run the code of the libraries a module depends on.** In `testDebugUnitTest` of
  a module that depends on another Android library, calls into that library returned default
  values: `equals` returned `false`, `toString` failed with "null cannot be cast to non-null type
  kotlin.String", and its coroutines failed with a `NullPointerException`. HotSwan put only the
  module's own interpreter baseline on its test classpath, not those of its libraries. A module's
  unit tests now get the baseline of every library on their classpath, as the app does. Where a
  class is still in no baseline, a function, method or coroutine of it runs as compiled instead of
  returning a default value; hoisted composable lambdas have no compiled code to fall back to.
  Off a device, the warning about such a class names the classpath rather than an APK.
- **A large app no longer runs out of memory at launch.** At startup HotSwan parsed every class of
  the app's interpreter baseline and kept the parsed copy, five to six times the size of the class
  files, for the life of the process. An app with 37 MB of baseline classes crashed with an
  `OutOfMemoryError` in `hotswan-baseline-fill` (or whichever thread allocated next) under a 192 MB
  heap limit, and with `android:largeHeap` its Java heap was about four times larger than without
  HotSwan. A class is now parsed when the app first runs it. On a test app with 38.2 MB of baseline
  classes (3,154 classes), the first screen registers 110 of them and its Java heap is 25 to 37 MB
  instead of 214 to 248 MB, and the launch that crashed every time under 192 MB now starts. Hot
  reload is unchanged, including an edit to a class nothing has run yet. If the classes an app runs
  still take half of its heap limit, HotSwan logs a warning that names the remedy
  (`android:largeHeap="true"`) before memory runs out. `adb shell setprop debug.hotswan.lazyBaseline
  false`, then a restart, parses every class at launch as before.
- **`hotSwanCompiler { exclude(...) }` in the app module reaches the libraries HotSwan applies itself
  to.** With HotSwan applied only to `:app`, an `exclude` there had no effect on the Compose library
  modules it applies itself to: each got its own `hotSwanCompiler` settings with default values, and
  its classes were instrumented anyway. Every Compose module HotSwan reaches from the app module now
  follows its `exclude(...)` patterns and `instrumentObjects`, whichever way HotSwan was applied to
  that module. A module's own block adds patterns and overrides `instrumentObjects`. `debugOnly` and
  the other options still apply to the module that sets them. Under Gradle isolated projects one
  module cannot read another's settings, so put the patterns in `gradle.properties` as
  `hotswan.excludePatterns=com.example.storage.**`, a new comma-separated property every module
  reads; there the app module warns when its block sets one of these options. The README also
  shows how to configure every module from the root build script, through the public
  `InterpreterExtension` type.
- **An app compiled for Java 25 starts again.** With the app's classes compiled for Java 25
  (`jvmToolchain(25)`, or `targetCompatibility` 25), the app crashed at launch with
  "java.lang.IllegalArgumentException: Unsupported class file major version 69", reported as "Unable
  to create application" when the app's own startup code ran first. HotSwan reads the app's classes
  with ASM on the device, and the ASM it shipped (9.7.1) reads class files only up to Java 24.
  HotSwan now ships ASM 9.11.1, which reads them up to Java 28, so such an app starts and its edits
  hot-reload.
- **Host tests of a Compose Multiplatform library compile again.** With HotSwan applied to the app
  module, `compileAndroidHostTest` failed in every library on `com.android.kotlin.multiplatform.library`
  with `withHostTest {}`, with "Unresolved reference" on the classes of its `commonMain` dependencies or
  "The Compose Compiler requires the Compose Runtime to be on the class path": the host-test compile
  classpath had lost every `commonMain` dependency. AGP copies the main compilation's dependencies into
  that classpath when the build first reads it, and HotSwan, checking whether the module declares
  HotSwan's runtime itself, read it before the Kotlin plugin had added `commonMain` to the main
  compilation, so the copy stayed empty. HotSwan no longer makes AGP take that copy early.
- **A missing class in a call that runs on ART is no longer turned into `null`.** When interpreted
  code called a method that runs as compiled, such as the getter of
  `private val Context.dataStore by preferencesDataStore(...)`, and that call failed with
  `ClassNotFoundException` or `NoClassDefFoundError`, HotSwan returned `null` instead and logged
  "registered DEX-absent owner" without the exception. The app then crashed one step later with a
  `NullPointerException` in its own code (`.getData()` on that `null`), with no sign of which class was
  missing. HotSwan took every class it knows for one that is not in the APK, and since every class of
  the interpreter baseline is known, that was any class of the app. It now asks ART whether the
  method's class exists: when it does, the exception reaches the caller with its message, as it would
  without HotSwan. Only a class that is not in the APK, one a hot reload added, still gets the default
  value, and that log line now includes the exception.

### In the IDE

- **Hot reload no longer runs on a module that does not have HotSwan.** When the app module applied
  the Android plugin through a convention plugin the IDE could not read, the IDE did not recognise it
  as the app and sent every reload to another application module, such as a test helper that applies
  `com.android.application` directly and has no HotSwan. Each reload failed with "task
  'hotReloadDebug' not found in project ':core_test'". The IDE now picks an application module that
  applies HotSwan (by plugin id, alias or a convention plugin) over one that does not, and when the
  build scripts do not show which module that is, it asks Gradle. If the chosen module still has no
  reload task, the error names the setting that chooses it, Settings > Tools > Compose HotSwan >
  Gradle module path, and the module that applies HotSwan. App Module Path does not choose that
  module, and the settings page now says so. An `:app` module that applies HotSwan is no longer
  reported as "':app' module not found".
- **The IDE detects the right launcher activity.** It took the first `android:name` in
  `AndroidManifest.xml` with MAIN and LAUNCHER anywhere below it, which in most manifests is a
  `<uses-permission>` or `<uses-feature>`, so the project settings recorded
  `android.hardware.camera` as the main activity. The manifest is now read as XML, and the activity
  is the `<activity>` or `<activity-alias>` whose intent filter has both MAIN and LAUNCHER.

## 2.4.1

2.4.1 adds `hotswan setup`, which applies the HotSwan Gradle plugin to your project for you, and a
Claude Code skill and plugin that set HotSwan up. It also fixes the build failures, crashes and wrong
reload results reported on 2.4.0.

### Upgrading

- **Update the IDE plugin and the Gradle plugin together, then run your app once before your first
  save.** With Gradle isolated projects, update the settings plugin to the same version too. As since
  2.2.0, a structural save into an app another HotSwan version built is refused before anything is
  applied, with a message saying to run the app once. Run the CLI installer again
  (`curl -fsSL https://hotswan.dev/install.sh | sh`) to get `hotswan setup`.

### New

- **`hotswan setup` applies the HotSwan Gradle plugin for you.** It adds the plugin to the version
  catalog (or by id and version without one), registers it in the root build script, applies it in
  your app module, adds `mavenCentral()` to the plugin and project repositories when it is missing,
  and adds the settings plugin when Gradle isolated projects is on. Without `--apply` it only prints
  the edits. With `--apply` it reads the Gradle build again and puts every file back if a write fails
  or Gradle does not then apply the plugin. A Kotlin version below 2.3.20, a module without the
  Compose compiler plugin, a HotSwan version older than 2.3.0 already in the build, and a build with
  several app modules are refused with the manual step instead. It also applies the plugin to the
  Compose modules HotSwan cannot reach on its own because Gradle configures them first, such as a
  Kotlin Multiplatform UI module next to a thin Android app; `hotswan doctor` now warns about those.
- **A skill that sets HotSwan up.** `hotswan agent init` now writes two Claude Code skills:
  `hotswan-setup` installs the CLI, applies the plugin, launches the app and verifies a first reload,
  and `hotswan` runs the edit, reload and verify loop. The repository is also a Claude Code plugin
  marketplace with the same skills: `/plugin marketplace add skydoves/compose-hotswan`, then
  `/plugin install hotswan@hotswan`.

### Fixed

- **`hotswan reload` right after a build no longer reports "no code change" for an edit it never
  compiled.** Gradle's file-system watching could miss an edit made the moment the previous build
  ended and skip the compile; the CLI now runs Gradle with `--no-watch-fs`.
- **`curl -fsSL https://hotswan.dev/install.sh | sh` works on macOS.** The installer stopped with
  "unbound variable" under macOS's `/bin/sh`.
- **Modules that use kapt build again.** With kapt in the same module (`org.jetbrains.kotlin.kapt` or
  `com.android.legacy-kapt`), `kaptGenerateStubs…Kotlin` failed with "compilerOptions.freeCompilerArgs
  doesn't have a configured value". kapt's stub task now takes HotSwan's compiler flags from its
  compile task, as kapt intends.
- **An anonymous object with a suspend function in a property initializer no longer fails D8.**
  `private val store = object : Store { override suspend fun ... }` (also in an `init` block or a
  constructor default) failed the build with "Multiple annotations of type DebugMetadata". From Kotlin
  2.4, such an object calling `launch { }` or holding a function reference built, but threw
  `NoClassDefFoundError` on a device when that code ran. HotSwan cannot copy such an object for its
  constructor helpers, so the class that creates it stays a regular compiled class: it runs as usual,
  and edits to it need a rebuild. Declaring the object as a named nested class keeps the class
  hot-reloadable. The IDE names such a class when you edit it.
- **Gradle isolated projects work on Gradle 9.7 and newer.** From Gradle 9.7 every module failed to
  configure with "Project ':app' cannot access Gradle.extensions", the settings plugin applied or not.
  HotSwan now takes what the settings plugin knows from each module's own properties and keeps
  build-wide state in a build service. Update the settings plugin and the Gradle plugin together.
- **An inline function with a `crossinline suspend` block no longer breaks the modules that call it.**
  `inline fun LifecycleOwner.watch(crossinline block: suspend CoroutineScope.() -> Unit)` declared in
  one module and called from another failed at launch, before any edit: `IllegalArgumentException:
  Expected receiver of type ...watch$1` or a `NullPointerException` on the block. HotSwan rewrote the
  coroutine inside the inline function, and the Kotlin compiler copied that rewrite into every caller
  in another module. Coroutines inside non-private inline functions now stay as compiled; each
  caller's own copy still hot reloads. An edit to the coroutine in the inline function itself needs a
  rebuild, as an edit to an inline function's body already did for its callers.
- **`hotswan reload --json` and `hotswan mcp` write UTF-8 on Windows.** Screen text with a character
  outside ASCII (`Straße`) arrived in the Windows code page, which JSON readers and MCP clients
  reject.
- **`hotswan reload` names Compose Multiplatform resource edits instead of reporting no change.** An
  edit under `composeResources/` (strings, drawables, fonts) now answers that it needs `hotswan run`
  or `hotswan reload --restart`, which rebuilds and reinstalls; a file you name that HotSwan does not
  reload is named too. A project checked out under a directory called `res` no longer treats every
  XML file as a resource.
- **An Android KMP library compiles with `debugOnly = false` when another plugin gave it an
  `implementation` configuration.** `compileAndroidMain` failed with "Interpreter.dispatch not found":
  HotSwan added its runtime to the first configuration name it found, there `implementation`, which
  feeds none of the library's compilations. The runtime now goes on `androidMainImplementation`, the
  one its main Android compilation reads, in either mode.
- **An edit inside a declaration HotSwan does not hot reload is no longer reported as applied.** A
  generic function, for example, stays a regular compiled function; an edit inside one compiled, the
  rest of the reload applied, and `hotswan reload` answered `APPLIED` while the app kept running the
  old code. It now answers `NOT_RELOADABLE` (exit 4) and lists each such `declaration` with its
  `reason` under `notReloadable`; `hotswan reload --restart` rebuilds and relaunches. Later reloads
  that do not touch it apply as usual and warn that it still runs its installed code until
  `hotswan run`. An edit above or below such a declaration no longer counts as one inside it, and
  the IDE names only the declarations the edit changed, not every one in the file.
- **A `@JvmStatic` function on an `object` no longer crashes the app at start.** Interpreted code
  calling one (`Flags.enabled()` inside `Analytics.init()`) failed with
  `ArrayIndexOutOfBoundsException: length=0; index=0` in `loadArgsIntoLocals`, so
  `instrumentObjects.set(false)` was needed. HotSwan's copy of the function now has the static shape
  the Kotlin compiler gives the original.
- **An anonymous object stored in a field typed with an interface no longer crashes.**
  `callback = object : ComponentCallbacks { ... }` failed with "field ... has type
  android.content.ComponentCallbacks, got ...InterpreterInstance". The object now crosses into the
  field as an implementation of the interface, as it already did when passed as an argument, so the
  framework can call it back.
- **A class calling `protected` functions inherited from a superclass in another package builds in
  the Kotlin daemon.** The daemon failed with "Dispatch receiver type ..._INTERP is not a subtype of
  ..." and the build fell back to a slower compile outside it (or failed with
  `kotlin.daemon.useFallbackStrategy=false`). Those calls now compile in HotSwan's copy as they do in
  the class itself. A function that takes a reference to such a member (`this::protectedValue`) stays
  compiled as it is, and the IDE names it with the remedy.

### In the IDE

- **The IDE's save watchdog no longer warns after a successful reload on Windows.** Every save
  ended in "save watchdog (never-admitted)" about 15 seconds after it reloaded, because the same file
  was recorded with `/` and admitted with `\`.
- **The IDE finds the application ID when the build computes it.** `applicationId = appId.get()`
  from a Gradle property, or any value that is not a quoted literal, left it empty, so
  `hotswan_build_and_install` did not launch the app and `hotswan_run_preview` failed. The ID now
  comes from the built APK's `output-metadata.json` (with the variant's suffix), and the tools that
  still cannot find it say how to set it.

## 2.4.0

2.4.0 adds `hotswan`, a command line that hot reloads your app without the IDE, for you or a coding
agent, and supports Kotlin 2.5.0 and Gradle isolated projects. It also fixes the build failures,
launch crashes and blank screens reported since 2.3.0.

### Upgrading

- **Update the IDE plugin and the Gradle plugin together, then run your app once before your first
  save.** As since 2.2.0, a structural save into an app another HotSwan version built is refused before
  anything is applied, with a message saying to run the app once. On the iOS simulator, the first reload
  after the update rebuilds HotSwan's reload caches once.

### New

- **`hotswan`, a command line for hot reload without the IDE.** Install it with `cli/install.sh`, then
  `hotswan run` builds and launches the app and `hotswan reload` pushes your edits. Each reload checks
  the screen from outside the app: a before/after screenshot diff that ignores the screen's own
  animation, the text that appeared or disappeared, and a crash check. It writes `compare.png` and
  `zoom.png`, prints compile errors as `file:line:column`, and on any failure writes an issue-ready
  `report.md` with versions, device, Gradle and device logs (paths rewritten to `<project>` and `~`).
  `hotswan ui` reads the screen as text and taps, types and scrolls through the app's own semantics.
  `--json` and fixed exit codes make every command usable by coding agents, and `hotswan agent init`
  writes a Claude Code skill. Needs the HotSwan Gradle plugin 2.3.0 or newer (older plugins accept
  reloads only from the IDE).

- **`hotswan reload --restart` applies what cannot be hot reloaded and brings you back.** A change that
  needs a fresh process (or crashed the app), and resource or manifest edits, are applied by rebuilding
  and relaunching; the path you took to the current screen, recorded from your `hotswan ui` actions, is
  walked again, and the screen is compared with the one before the change.

- **Journeys.** `hotswan journey save <name>` keeps the path to the current screen; `journey run` and
  `hotswan run --journey <name>` walk it again after any restart.

- **`hotswan watch`** reloads on every save, and **`hotswan mcp`** is an MCP server that needs no IDE:
  reload and screenshot results carry their images inline (`hotswan agent init --mcp` registers it).

- **Kotlin 2.5.0 support.** With HotSwan applied, every Kotlin 2.5.0 compile failed with an internal
  compiler error (`NoSuchMethodError: IrPluginContext.getMessageCollector()`): Kotlin 2.5 removed that
  API. The compiler plugins now use one that every supported Kotlin version has. Kotlin 2.5's Compose
  also builds the content lambdas that capture nothing (`ComposableSingletons`) differently, and HotSwan
  follows it: an edit inside such a lambda reloads on Android, and the iOS delta carries such lambdas
  again. A Compose Multiplatform app was built and hot reloaded on the iOS simulator with Kotlin 2.5.0.

- **A warning when the project's Kotlin is newer than any HotSwan was verified with** (2.5.0 for this
  release). A new Kotlin line can change what Compose generates, and a reload could then show nothing;
  the warning names both versions and what to do.

- **Gradle isolated projects.** A build with `org.gradle.unsafe.isolated-projects=true` failed to
  configure as soon as HotSwan was applied. Add the new settings plugin,
  `id("com.github.skydoves.compose.hotswan.settings")` in `settings.gradle.kts` (Gradle 8.8 or newer),
  and HotSwan applies itself to your Compose modules and configures and builds with isolated projects
  on, for Android, Compose Desktop and iOS simulator projects. Without the settings plugin, the build
  log and every reload that finds nothing to send name the line to add. The `hotswan` CLI reads
  isolated-projects builds too.

### Fixed

- **Apps without Material3 no longer crash at launch.** The runtime's launch check also required
  Material3, which only an internal fixture uses, so an app on Material 2 or on `foundation` alone
  crashed as soon as it started with "Compose runtime is missing from the host app's dependency graph".

- **Android KMP libraries without Android resources reload, and run, correctly.** A module using
  `com.android.kotlin.multiplatform.library` has Android resources off by default, and its classes
  shipped instrumented but without the baseline the interpreter runs them from: every call into them
  returned a default value, so code never ran (a DI setup in such a module was skipped and the app
  crashed at launch with an unrelated error). The app now packages these modules' baselines with its
  own, from included builds too. Nothing changes in your build files.

- **A static that hot-reloaded code writes on a class from the installed app now reads back what was
  written.** The write went to HotSwan's copy while the read came from the app. On Kotlin 2.5 this
  blanked the first screen of every app: Compose creates each `ComposableSingletons` lambda the first
  time it is read, the interpreter read it back as `null`, and the screen failed with `Parameter
  specified as non-null is null: … parameter content`.

- **Instrumented code no longer fails where HotSwan cannot start, which broke Compose Previews.**
  Android Studio's Preview runs your composables without the app, so they threw `IllegalStateException:
  Interpreter.dispatch called before the runtime was initialized`. Each instrumented function now keeps
  its compiled body and runs it when no HotSwan dispatcher can start; on a device, and in a desktop app
  packaged for hot reload, every call still goes through HotSwan as before. The compiled bodies make
  a debug APK larger, by 0.4% to 3.5% in the apps we measured (more with many composables); the
  classes they generate are left out of hot reload pushes and of the packaged baseline.

- **A function returning its own anonymous object no longer blanks the screen.** `private fun make() =
  object : Listener { ... }` failed at runtime on a device and blanked the screen around its caller,
  and threw `ClassCastException` in Compose Preview. Such a function stays a regular compiled function
  (its callers still hot reload); the IDE names it when you edit it, and declaring its return type
  (`: Listener`) makes it hot-reloadable.

- **Value classes over `String` (or any other reference type) work in instrumented code.** `copy()` on
  a data class holding one threw `IllegalArgumentException: Can not set final java.lang.String field`,
  a function taking one could see the wrapper where it read the value (a `Map` lookup by `id.value`
  missed), and a function returning a nullable one, a data class `component1()` included, threw
  `ClassCastException`. Value classes over primitives were not affected.

- **Gradle sync no longer fails with "It is too late to add actions as the callbacks already
  executed".** When an Android Compose library is configured before the module you apply HotSwan to
  (`:analytics` beside `:app`, or `:feature-a` beside `:apps:androidApp`), HotSwan can no longer wire
  it. Sync now succeeds and a warning names those modules and the one-block fix in the root build
  file that brings them back into hot reload. A reload with nothing to push names them again, since an
  edit there compiles but cannot reach the app.

- **Functions returning a value class with a private constructor compile.** Returning Compose's
  `KeyboardType` or `ImeAction` (or any value class from another module whose constructor is private)
  from an instrumented function crashed the compile with `Value class ... has no primary constructor`.

- **Subclasses of your own classes no longer crash the build with `Expected value generated with
  NEW`.** A class extending another class of yours failed to compile (`Couldn't transform method
  node: hotswanInit`) when its constructor, a property initializer or an `init {}` block used an
  inline function that allocates (`map {}`, `filter {}`, `mutableListOf()`, `require`, `error`,
  `buildString`), a range (`0..n`), a local `var` changed inside a lambda, or, on JVM 1.8, a string
  template. Such classes, and those that were left out of hot reload for constructing an object in
  their constructor (an anonymous object, a `throw`, a suspend lambda), now hot-reload their functions.

- **Coroutine chains in property initializers no longer crash the Kotlin compiler.** A property whose
  initializer nests a suspend lambda inside another lambda (`flow.flatMapLatest { ...scan { } }`,
  `mapLatest { ... ::reference ... }`) failed with `class in initializer should have been moved out by
  LocalDeclarationPopupLowering` or `Inherited platform declarations clash`.

- **`flow.collect(::privateFunction)` no longer crashes the Kotlin compiler.** A reference to a
  private function passed where a `fun interface` is expected (`FlowCollector`, your own SAM types)
  failed the build with `Dispatch receiver type ..._INTERP is not a subtype of ...`. The function
  holding the reference now stays a regular compiled function; its edits need a rebuild.

- **Long generated class names no longer fail the build with `File name too long`.** Classes a
  cross-module inline function generates can have names past the 255-byte file-name limit, which
  failed `package<Variant>InterpAssets` or `compress<Variant>Assets`. Names over 200 bytes are now
  shortened with a hash when packaged; shorter ones keep their name.

- **`allWarningsAsErrors` builds no longer fail on HotSwan's `SKIPPED` lines.** A declaration HotSwan
  leaves native (a generic function, for example) keeps working and only its edits need a full build,
  so the line is now reported at `INFO` (`--info`). It is still written to `skipped-patterns.json`,
  and the IDE still names it when you edit that file.

### In the IDE

- **The IDE plugin reads module paths from your Gradle sync.** A module registered under a name that
  differs from its folder (a settings helper like `includeModule("feature/a")` that registers
  `:feature-a`) made hot reload run `:feature/a:hotReloadDebug` and fail with `project 'feature/a'
  not found`. The IDE now uses the Gradle path from the last sync; before a first sync it still reads
  `settings.gradle`, and no longer turns a folder name such as `feature/a` into a project path.

- **The IDE reloads Android KMP libraries and modules that get HotSwan from a convention plugin.** An
  edit in a module the IDE could not match to an app module (an app or HotSwan applied through a
  precompiled convention plugin, or a library reached only by the app's propagation) failed with "no
  hot-reload-enabled Gradle module", and an Android KMP library was sent to a `hotReloadDebug` it does
  not have. Where the build scripts do not say, the IDE now asks Gradle once and routes the edit through
  your app module. Asking Gradle for a library's `hotReloadMain` together with tasks that are not
  debug work now fails with the reason and the command that works, instead of "task not found".

### iOS

- **iOS: switching Kotlin versions no longer breaks the instant reload until a clean.** The reload
  caches built by the previous Kotlin/Native compiler were reused and crashed the new one. They are now
  rebuilt after a switch, and once after updating HotSwan (older caches do not record their compiler).

### Changed

- **A reload gathers your modules through Gradle's dependency resolution.** The changed classes of the
  modules your app loads now reach a reload the way Gradle passes any output between modules, chosen
  with your app's own build type and flavors. Nothing changes in your build files, and an Android
  reload no longer resolves your app's classpath while Gradle plans the build.

- **`strictManifestLint` is deprecated.** It never had an effect, because no build runs the manifest
  check it configures. Setting it now produces a deprecation warning; it will be removed in a future
  major version.

- **`hotswan.native=full` is no longer accepted.** The experimental native interpreter does not load
  method arguments yet, so it must never be authoritative. The value now leaves it off and logs a
  warning; `shadow` still works for parity checks.

## 2.3.0

HotSwan is now free and open source under the Apache License 2.0.

- **No licence, trial or subscription any more.** The licence check is gone, and the IDE plugin no
  longer contacts any server.

- **Works with the Gradle plugin versions already published, 2.0.0 to 2.2.0.** The IDE still sends the
  session argument those versions expect, so you can update the IDE plugin first.

- **If an older Gradle plugin still refuses a reload,** the IDE says so and tells you to update
  `com.github.skydoves.compose.hotswan.compiler` to 2.3.0 or newer, sync Gradle, and run the app once.

- **Packaged Compose Desktop apps run your plain classes.** The JVM target is instrumented only in
  builds that run the app (Run in the IDE, `run`, `jvmRun`) or run a HotSwan task; packaging,
  publishing, `build`, `jar` and tests compile it plain, so a packaged app opens no reload port. The
  HotSwan runtime library stays on its classpath, inactive. With 2.2.0 a packaged app crashed at
  launch with `NoClassDefFoundError: sun/misc/Unsafe`, or, with `jdk.unsupported` added, kept the
  reload port `127.0.0.1:8621` open. A development build whose task depends on packaging or publishing
  is now refused, and a build that runs the app but compiles it without HotSwan, such as
  `./gradlew build run`, warns that saves will not reach that app.

- **The IDE's local bridge now requires a token.** The MCP server reads it from
  `.hotswan/bridge.json`, which is written with owner-only permissions on file systems that support
  them, and the Palette page gets its own narrower token through its URL. Requests without a token,
  or addressed to another host or from another web page, are refused, Palette edits stay inside the
  project, and Palette serves only the screenshots it registered. After updating, restart your AI
  tool so it launches the bundled MCP server, or copy the MCP configuration again from HotSwan
  settings.

- **Compose Multiplatform 1.12.** The Gradle plugin no longer warns about 1.12.x. An iOS app on
  1.12.0 reloads on the simulator through the instant path, the iOS runtime passes its host test
  suites against 1.12.0 on both Kotlin lines, and a Compose Desktop app on 1.12.0 reloads. On 1.12
  the iOS delta tier, which structural edits use, can turn itself off: Kotlin/Native cannot build its
  per-library cache for some libraries of that generation (`lifecycle-viewmodel-compose` 2.11,
  `navigationevent-compose` 1.1 and HotSwan's own Compose runtime fail with `No inline function
  reference` for `DisposableEffectScope.onDispose`). The build says so when that happens, and those
  edits take the full warm restart.
  The iOS runtime still compiles against 1.11.0 with Compose as a compile-only dependency, so apps on
  1.11 keep linking.

- **HotSwan is built with Kotlin 2.4.21.** Projects on Kotlin 2.3.21 or newer keep working, and the iOS
  runtime is still published for both the 2.3 and 2.4 lines.

- **The IDE plugin is verified on IntelliJ IDEA 2026.3 and Android Studio Rabbit (2026.2).** Its code
  now targets the Kotlin runtime of the oldest supported IDE (2.1), whose coroutine classes every IDE
  serves to plugins, instead of a newer one.

## 2.2.0

Most of this release is Android: structural saves spend far less time in HotSwan, keep more of your
state and end amber far less often, and several stale screens and crashes are fixed. It also fixes two
2.1.0 problems: a release crash with an Android KMP library and an iOS simulator link failure.

### Upgrading

- **Run your app once after upgrading, before your first save.** 2.2.0 compiles your code differently
  from 2.1.0, and a structural save into an app another HotSwan version built would push thousands of
  classes into it, enough to run the app out of memory. On Android and Compose Desktop that save is now
  refused before anything is applied, after an upgrade or a downgrade, with a message saying to run the
  app once. Literal edits and the iOS simulator are not checked.

### Fixed

- **Release builds no longer crash at launch when the app uses an Android KMP library.** In 2.1.0 a
  `com.android.kotlin.multiplatform.library` module got HotSwan in release builds too, even with
  `debugOnly`, and the APK carried HotSwan's runtime and plain copies of your classes outside R8. It now
  gets HotSwan only in builds that do nothing but debug work, so install with Run or `installDebug`:
  `assemble` leaves it out and warns. Android Studio's "Profile with low overhead" crashed every HotSwan
  app too; a profileable build now leaves your code uninstrumented.

- **The iOS simulator build links again when a remembered lambda declares its own `by` delegate**, such
  as `LazyColumn` content that captures a value and holds `item { var x by remember { ... } }`. 2.1.0
  failed `linkDebugFrameworkIosSimulatorArm64` with "A use of uninitialized variable VAR
  PROPERTY_DELEGATE". Remove the `hotswanIosMemoEveryCapture=false` workaround from `gradle.properties`:
  it is no longer needed, and it turns off parts of the instant path.

### Android

- **A structural save that edits composable bodies spends far less time in HotSwan.** After a
  composable's first such save, HotSwan re-runs only the composables that ran its code, not the whole
  tree, and confirms the result sooner. An infinite animation no longer holds up a save, and Compose
  Desktop gets the same changes.

- **A value edit that takes the structural reload no longer rebuilds every visible item of a
  `LazyColumn`.** An edit that changed the value's length (`8.dp` to `20.dp`) moved Compose's group
  keys, so every visible item started over with its `remember` state and animations, and a `key(x) { }`
  block did the same. These edits now keep the groups.

- **Far fewer saves end amber when your edit fully applied.** The first save after each app start no
  longer re-sends hundreds of unedited classes and ends in `partial ... rebuild + reinstall to apply`,
  which a reinstall never fixed. An enum that only moved down its file, a note naming Compose's
  `ComposableSingletons`, and a save that rebuilt some groups no longer report `partial`.

- **More of your state survives a structural edit.** Adding or removing a call in a composable around a
  screen's `rememberSaveable` state (typed text, a selected tab) no longer resets it. Removing a call in
  a lazy list's `itemsIndexed { }` item no longer scrolls the list back to its first item or closes an
  open detail pane, and a later save no longer puts a list back where it was during an earlier one. A
  screen with no `rememberSaveable` of its own still loses its scroll position on such an edit.

- **Fewer crashes.** None of these crash the app any more: changing a `rememberSaveable` state's type
  (`mutableStateOf("abc")` to `mutableIntStateOf(7)`, which now starts that state over), a save that
  changes top-level values in a file whose code runs every frame, adding a `launch { }` above a running
  ViewModel coroutine, and deleting a lambda above another under `-Xlambdas=class`. Two same-named
  functions in one class (a `suspend` overload beside a regular one) no longer mix up their code, which
  could throw `NoSuchMethodError` even before a save.

- **Fewer edits said "applied" over an unchanged screen.** An edited `LaunchedEffect` or
  `DisposableEffect` now restarts when the same save changes structure elsewhere, and runs once, not
  twice, after a key and body edit. A top-level function edited to return `Color` instead of `DpSize` no
  longer runs its old body, a `remember { }` with edited template text re-runs, and a value edit in a
  file with a `@Preview` no longer stays off screen in a fully compiled app.

- **A save into an app that does not answer fails in seconds, with the remedy.** A save into an app
  Android had frozen (behind a sleeping screen, say) sent the whole module and failed minutes later; it
  now stops in about 14 s, before sending anything, and says to unlock the device and bring the app to
  the foreground. Messages no longer claim a restart or a kept `remember` state that did not happen, or
  an unchanged screen that changed, and name your file, not a library's, for a re-nesting edit.

### iOS

- **An edited effect runs after an instant reload.** A save that changed only a `LaunchedEffect` or
  `DisposableEffect` block reported success and left the old block running. The edited effect now
  restarts with its new body while the effects beside it keep running, and a value inside an effect
  block takes the structural reload. A few effects run once more when their composable first takes the
  instant path; `hotswanIosEffectGroups=false` in `gradle.properties` turns the restart off.

## 2.1.0

Most of this release is the iOS simulator: a structural save compiles only the files you changed, far
more edits skip the native build, and many cases where a reload said "applied" over a stale screen,
lost state or crashed the app are fixed. Every platform gets HotSwan's state in the status bar and a
kept Gradle connection for each save.

### In the IDE

- **HotSwan's state is in the status bar.** A session does not start by itself after an IDE restart,
  and your saves did nothing without saying so. The status bar now shows `HotSwan: stopped`,
  `watching`, `reloading…` or `last save failed`, and the first Kotlin save while HotSwan is stopped
  offers to start it.

- **Each save's Gradle build starts through a kept connection, on every platform**, which starts each
  save sooner. It never costs a save: when the connection cannot run a build, the save starts
  `./gradlew` as before. "Launch Gradle through a kept connection (faster start)" in Settings → Tools →
  Compose HotSwan turns it off.

### Fixed

- **A project inside a folder named `src` could have every save ignored.** The watcher read the path
  on disk instead of the path inside your project. A project under a folder named `res`, and a sibling
  folder whose name starts with your project's, were misread the same way.

- **Your saves are no longer dropped while an AI tool reloads through the MCP server.** Only the files
  the tool named are skipped now. A save that is dropped, left in a queue, or ends with no result is
  named in an amber `save watchdog` line with what to do.

- **After a Cancel, the next save no longer starts a second build.** A Cancel pressed before the build
  began no longer applies the edit anyway, and saves queued behind a cancelled reload now run.

- **A literal edit no longer lands on the wrong value** in two files with the same name or after a
  failed compile, and on Android the first literal edit after the app restarts takes the structural
  reload.

- **A second copy of your project no longer turns the literal path off.** With a git worktree or a
  second clone on the same machine, the shared build cache restored the other copy's literal keys into
  this one, and every literal edit of a file both copies have took the structural reload. Only files
  of the build you are running count now.

- **Messages point to Settings → Tools → Compose HotSwan**, where the settings page is.

### iOS

- **A structural save compiles only the files you changed**, in a compiler kept warm between saves,
  against a snapshot of the build on the simulator. It is on by default ("iOS resident saves"); after
  upgrading, build and run the app once from Xcode so it can take its snapshot.

- **Far fewer structural saves end in a full reload**, which also turned the reload delta off until
  the app was relaunched. The IDE now tries the delta whenever the running app can take one, and a save
  that puts a file back to the installed code drops the reloaded code.

- **The first save of a session starts warm**, and a fixed 200 ms pause after each delta and most
  instant pushes is gone. The warm compiler takes about 1.2 to 2.2 GB of memory while it runs and is
  let go after 10 idle minutes.

- **More edits take the instant path**, with no native build: `for` loops, an early `return`, `is`,
  `!is` and `as?`, `when` and `if` as values, `?.let`, event lambdas and nested content that read the
  composable's parameters and state, inline functions taking a lambda, the edited file's private
  declarations, constructors of your own non-generic classes, `rememberSaveable` and `derivedStateOf`,
  and, in a resident save, adding or removing a private composable or a private value built from
  constants when the composables using it are covered.

- **A literal edit reaches code the instant path installed.** That code read its values as constants,
  so a colour or size you tuned right after a structural save reported "patched" while the screen kept
  the old value. It now reads a value of its own file from the patch. A value it cannot take this way
  (one it reads as a constant, one compiled code reads too, or one in code the instant path did not
  replace below an edit in the same file) goes to the structural reload.

- **No more "applied" over a stale screen** after the app was relaunched, when a value you tuned with a
  literal edit was replaced, when one of two same-named private values changed, or when one composable
  was reverted while another was edited.

- **State stays where it belongs.** An inserted `remember`, `if` or remembered call no longer takes its
  neighbour's state or crashes the app, a `remember`ed state whose type changed starts over instead of
  reading the old value, content you pass no longer takes the callee's state, and private composables
  and `rememberCoroutineScope()` keep their state across an edit.

- **A reload the app cannot vouch for is amber, not green**, with the reason. A reload the app took
  back late is retried, a comment-only save is no longer red, a save to a closed app is refused at
  once, and a project whose iOS target comes from a convention plugin no longer reports a reload that
  never happened.

## 2.0.2

A launch crash on Kotlin 2.4, two build fixes, and a round of iOS reload work that removes the long
waits from the start of a session.

### Fixed

- **An app could crash at launch on Kotlin 2.4, before you made a single edit.** A class holding a
  property declared with `by` over a state value would fail during the first composition. The failure
  surfaced somewhere else entirely, usually as a layout error inside Compose, so it read like a bug in
  your own UI code. Reinstalling did not help and no setting avoided it. It is fixed, and nothing in
  your code needs to change.

- **Excluding more than one class pattern now works.** A second pattern used to fail the build.

- **A package named `build` no longer leaves generated files in your source tree.**

### iOS

- **The first save in a file is fast again.** Editing a value such as a colour or a dimension used to
  fall back to a full reload the first time you touched each file.

- **A save no longer queues behind HotSwan's own background work.** When you save while start-up
  warm-up is still running, that work now yields to you immediately instead of holding the build.

- **Start-up warm-up for the slowest step.** Once a simulator is booted, HotSwan prepares the reload
  framework in the background so your first structural reload does not pay the cold cost. It installs
  nothing, it gets out of the way as soon as you save, and it can be turned off.

- **Clearer reporting throughout the iOS path.** Warm-up used to claim it had prepared the compiler
  without checking. Steps that decided to skip did so silently. Each of those now says what it did,
  what it skipped, and what that costs you, so a slow reload is explainable instead of mysterious.

- **A structural save no longer compiles the same module twice.**

## 2.0.1

A patch release led by one user-reported crash, plus new MCP tools and more of your code on the iOS
instant path.

**Fixed: a Compose Desktop crash in DI provider code.** Reported with Metro:

```
java.lang.ClassCastException: class jdk.proxy1.$Proxy7 cannot be cast to
class dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
```

Nothing about Metro is special. The shape is a top-level `object` holding a function that returns an
anonymous `object : SomeAbstractClass()`. HotSwan moved the body to an interpreted sibling, the
anonymous class came to exist only inside the interpreter, and crossing back into your app it was
handed over as a JDK proxy. A proxy can only implement interfaces, so any supertype that is a real
class fails the cast. It affected **Compose Desktop and plain JVM modules**; Android was not affected.
Covers anonymous `object : AbstractBase()`, DI provider bodies across Metro/Dagger/Hilt/Koin/Circuit,
and Compose `Modifier.Node` factories, with no per-project exclusion and no annotation to discover.

**Fixed: `@HotPathArt` on a function did nothing.** It is declared `@Target(CLASS, FUNCTION)`, but only
the class position was ever read, so annotating a method compiled fine and changed nothing. It is now
honoured.

**Fixed: HotSwan said "Using 2 device(s)" and reloaded one.** The Android leg reaches one device per
save. Selecting several never said so, and the result line carried no serial. It now names the device
that receives the reload and the ones that do not, once per situation rather than once per save, and
says outright that Compose Desktop and every selected iOS simulator do reload together.

**Fixed: snapshots were invisible to a session that never opened the tool window.** An AI tool driving
HotSwan over MCP saw an empty list with metadata sitting on disk, and ids restarted from 1.

**New MCP tools.** `hotswan_get_device_logs` reads your application's own log, where stack traces
live. On Android it scopes to the app's pid and widens with a named note when the process is gone,
which is exactly the case after a crash. `hotswan_list_snapshots` says which recorded snapshot ids
`hotswan_screen_delta` will actually accept. A reload now names the snapshot id it captured and renders
the evidence the literal fast path records.

**iOS simulator: more of your code rides the instant path.** An extension property on an object, such
as `Icons.Filled.X`, and `repeat(n) { … }` now convert.

**A transport diagnostic for iOS on a physical device.** `hotswanIosDeviceProbe` reports whether a USB
transport carries a connection to a HotSwan reload server running inside an app on an attached iPhone.
It reloads nothing and is wired into no reload path. If you have a development-provisioned iPhone and
run it, please share the result in an issue.

## 2.0.0

HotSwan ships its own **interpreter engine inside your app**: new code is *executed* rather than
installed, so a structural edit is routed around the runtime instead of being forced through it. The
virtual machine is never asked to change its mind.

What that buys is a different class of edit. **Add and remove composables, change how a screen branches,
wrap or unwrap layout, split one composable into three, and replace a whole screen with code that looks
nothing like what was there before**, while the process stays alive and your state stays where you left
it. Scroll position, navigation backstack and `remember { }` survive. That is not a value tweak; it is
new structure applied to a running app in place.

### Three platforms, one save

| leg | what a save does |
|---|---|
| **Android** | The edit reaches the running app on a device or emulator, with no reinstall, no `Activity` recreate and no navigation loss. Structural changes included. |
| **iOS simulator** | Edit shared Kotlin and the change appears in the already-running simulator app. No Xcode rebuild, no reinstall, no relaunch. **New in 2.0.** |
| **Compose Desktop (JVM)** | The same save updates the running desktop window, alongside Android if both are attached. The runtime self-bootstraps, so applying the Gradle plugin is the setup; an explicit `installInterpreterBaselineDesktop()` in `main()` stays recommended and is install-if-absent. |

Multiplatform bugs live in the gap between targets, which is why the legs share one engine and one save
rather than one pipeline each.

### An MCP server for AI tools

HotSwan exposes the reload pipeline over an **MCP server**, so an AI coding tool can drive it directly:
reload, screenshot, read the layout and semantics of what is actually on screen, and act on it. You
watch the tool rewrite a screen and the device updates as it works.

### Scope

On iOS the target is the simulator; real devices are not supported. On Android, hot reload is a
debug-build tool, so your release configuration is left alone.

### Compose hot reload on the iOS simulator

- **Edit shared Compose, see it on the running simulator app.** Kotlin/Native is a closed world with no
  in-place code swap, so the leg has three paths and picks one per save: an **instant** op-stream
  pushed over a socket into the live process, a **reload delta** (one small `dlopen`-able image
  installed into the live composition), and a **full** Kotlin/Native warm restart that relinks the
  framework and re-seeds the composition from disk. The first two keep the process and the composition;
  the third keeps the process and restores saveable state from a file.
- **Applying the Gradle plugin is the entire setup: there is no Swift line and no extra dependency.**
  For a module with iOS targets the plugin adds and `export`s the iOS runtime on your framework,
  IR-wraps your `ComposeUIViewController { … }` entry so saveable state survives, IR-hosts that entry in
  the reload container that polls for and swaps in a delivered image, and registers the reload task. Your
  `main.ios.kt` and your Swift stay HotSwan-free. The one contract is that the entry must be a
  **top-level, zero-argument function returning a `UIViewController`**: a reload re-invokes it inside a
  second Kotlin/Native image, and Swift-supplied arguments live in the first image and cannot cross. That
  shape is detected and refused by name rather than reloaded wrongly.
- **Booted simulators are first-class reload targets in the IDE.** They appear in the HotSwan tool
  window as `iossim:<UDID>` beside your adb devices and the Desktop entry, with the bundle id
  auto-detected from your `.xcodeproj`. Selecting a simulator and a device reloads both from one save.

### The two fast paths are the default, and the fast phase lasts a session

- **The reload delta is on by default on the simulator, and there is nothing to switch on.** A
  structural edit the socket cannot carry ships as a small dynamic image the running app `dlopen`s:
  same PID, no relink, no warm restart, so scroll position, the selected tab and the navigation stack
  survive, and the composition is left untouched instead of rebuilt from saved state.
- **The first save of a session no longer has to be a full reload.** The instant path's baseline used to
  be seeded only by a full delivery, so every session began by paying one warm restart. The baseline is
  now seeded from the manifest of the build the simulator already has installed, and only when that
  manifest provably belongs to the installed build: a stale snapshot is refused and the save takes the
  full leg, which is the safe direction.
- **A session's fast phase lasts across saves**, instead of ending after the first one.
- **Leaf modules can ride a delta.** A leaf UI module's klib closure is incomplete on its own, so
  `konanc` could not cache it and every leaf edit took the full leg. The topology is now borrowed from
  the module that owns the app.

### The instant path pushes data, not code

- **A covered edit crosses as a small op-stream frame.** There is no link, no new image and no restart;
  the interpreter runs the edited body in the live process. Everything outside the covered set is
  refused **by name** and takes a slower path rather than being applied wrongly.
- **Inline literals patch in place.** A `Color(0x…)`, a `.dp`, a text or a `fontSize` edit is pushed
  as a literal patch and applied without a Gradle recompile or a composition swap, the iOS mirror of
  the Android literal fast path.
- **The op-stream producer covers everyday Compose, not demo-shaped code.** Conditionals and `when`,
  collection loops, `by remember` and keyed `remember(k1..kn)`, capturing and scoped-content lambdas,
  `animate*AsState` and `AnimatedContent`, `stringResource`/`painterResource`, suspend lambdas,
  value-returning composables, multi-content EXITs and composables that take a receiver are all
  expressible.
- **Being covered is necessary, not sufficient, and the app says so.** The op-stream targets functions
  by an id fixed when the installed `.app` was compiled, so an edit that introduces a call the running
  build never registered is declined **on the device, by name, with the op index and the id**, after
  the host gate has passed. Practical reading: the instant path is widest for literal and arithmetic
  edits inside a covered body and narrows as an edit reaches for code the installed app does not already
  call; a rebuild and relaunch widens it again.

### Your state survives an iOS reload

- **Plain serializable `remember { }` survives a warm restart with zero app changes.** A compile-time IR
  pass promotes it to `rememberSaveable`, so a value you never opted into saving still crosses the
  Kotlin/Native world boundary through the on-disk state file. Non-serializable values (a
  `CoroutineScope`, `Job`, `Flow`, `ViewModel`, live handle or lambda) reset, which is Android
  process-death parity rather than an iOS defect, and the compiler emits a per-module census of what it
  refused to promote instead of letting that state vanish silently.
- **Navigation survives the full reload.** The navigation back stack is restored across a full-leg
  warm restart, in the same process.
- **A reload that changes an element type no longer plants the old world's values.** `List` and `Map`
  savers erased their element type, so `mutableStateListOf<String>()` → `mutableStateListOf<Int>()`, the
  kind of edit hot reload exists for, restored `String`s into an `Int` list and threw a
  `ClassCastException` in the caller's frame on the next read, while the map case corrupted state without
  crashing at all. The promotion pass now materialises the element types as compile-time witnesses and
  the saver resets **only that slot** when a payload fails one. A new pass against an old runtime
  degrades to a plain `remember` rather than breaking.

### Two ways an iOS delta could install without rendering, both closed

- **A delta that installed but never rendered is fixed.** An edit inside a `@Composable` content lambda
  (`TopAppBar(title = { … })`, `Card { … }`, `item { … }`) routed to the delta tier, acked
  `delta-installed`, and did not change the screen. Compose builds a capture-free `@Composable` content
  lambda once, so the delta handed a skippable child the base image's identical frozen instance, and
  the child skipped. The delta now **defines the lambda it runs**, copying Compose's own initializer for
  same-module holders, so the reloaded lambda keeps its group and its `remember` state. A plain memoised
  lambda is separately re-initialised exactly once; a same-module holder whose initializer cannot be
  resolved is refused by name and takes the full leg. One behaviour change worth naming: an edit that
  **moves** a lambda's durable key used to fail at `dlopen` and fall back; it now applies, and that
  lambda's subtree's `remember` state resets, strictly less loss than the warm restart it replaces.
- **The host stopped losing deltas the device had already taken.** The ack budget was spent blind, so a
  delta the app had accepted could be discarded and re-run as a full leg.
- **A composable that throws is contained per key** instead of taking the app down, an entry that throws
  during a warm restart is contained rather than crossing the ObjC boundary into `abort()`, and an
  unparseable stream is refused rather than flowed into a handler. A reload that reached no app, or whose
  composition threw, says so. Containment also discards that composable's composed state: a body that
  threw part-way may already have rewritten its own slots, and restoring the compiled body over them is a
  process abort rather than a stale screen. The cost is that composable's own `remember`s, on a path that
  only runs because its reloaded body crashed.
- **An edit that changes a composable's slot shape now lands instead of taking the full reload.** The
  post-settle slot-shape gate used to revert every reload whose own-slot run displaced the compiled
  baseline's, which is what a screen redesign looks like. It now keeps such a reload when Compose
  reports no caught error and the body demonstrably wrote every slot it diverged at, and in that case
  nothing is disposed and no state is lost. This needs androidx Compose runtime **1.11+**, which is
  where `RecomposerInfo.errorState` arrived. On an older Compose the check cannot run, HotSwan treats
  that as "cannot prove safe", and such an edit takes the full reload exactly as before, and it says so
  once per process.
- **The slot-shape gate stopped silently reverting almost every real screen.** It compared the settled
  slot signature against the baseline for equality, but Compose's lambda memoization appends 0 to 2 slots to
  any body taking a lambda argument, so an interpreted body was a strict prefix and was reverted after
  rendering one frame. It compares prefixes now.
- **An early return in a composable no longer has its guard clause deleted from the shipped build.** A
  `?: return` guard could be stripped from the deployed body with no reload involved. Such declarations
  are now refused by name (`EARLY_RETURN_GROUP_EXIT`).

### The runtime ships once per Kotlin line

- **A KLIB records an `abi_version` that a consuming compiler hard-refuses when it is newer than its
  own**, so one artifact cannot serve every consumer. The iOS runtime is published once per Kotlin line:
  the default line built by 2.4.10 (`abi_version=2.4.0`) and a `-kotlin2.3` line built by 2.3.21
  (`abi_version=2.3.0`), and the plugin resolves the coordinate from *your* Kotlin version. You do not
  select it. Kotlin 2.2 and older get a named refusal instead of a broken build.
- **One command publishes every line.** `scripts/publish-ios-runtime-lines.sh` derives each qualifier
  rather than trusting you to type it, and `scripts/ios-runtime-line-parity.sh` fails when a published
  line's contract symbols or `abi_version` do not match its coordinate.

### iOS limitations

- **Simulator only.** `iosArm64` registers a task that answers instead of doing nothing: it never
  reloads and never fails your build, it names the two host-side pieces that are missing (reading the
  port file with `devicectl device copy from`, forwarding the port over usbmuxd with `iproxy`) and prints
  the exact commands, and it says in the message itself that none of it has run against an iPhone.
- **The reload delta needs an embed-and-sign app.** An XCFramework / SwiftPM `binaryTarget` consumer has
  no Embed & Sign phase to attach to, so the delta tier is unavailable there and says so; the instant and
  full paths work normally. A CocoaPods consumer is not detected at all, a known gap.
- **Each warm restart maps memory the process can never unmap** (iOS `dlclose` is a no-op), so a long
  session with many full reloads grows the process.
- **`@Preview` capture and the Compose inspector remain Android-only.** Over MCP the iOS app answers the
  stats, semantics and reload-health requests, screenshots are host-side `simctl`, and an app built
  through the plugin's own entry point registers a semantics provider over Compose's UIKit
  accessibility mirror, so a semantics pull returns a tree instead of `available:false`. Two limits:
  the registration rides `hotSwanComposeUIViewController`, so an app that hand-wraps
  `HotSwanReloadableRoot` instead of using the injected entry still gets the refusal; and the mirror is
  a lossy projection of the semantics tree: screen-reader-focusable nodes only, `text` and
  `contentDescription` fused, ids content-derived, and `click` the only offered action, with everything
  else refused by name rather than answered wrongly.
- **`hotswanRemember(key) { … }` is deprecated.** It was a proof-of-concept entry point that no compiler
  pass ever emitted and that sat outside the guarantees of the automatic promotion path, which already
  carries plain `remember` of serializable shapes with no source change. The deprecation puts that where
  you meet it, at the call site. It still works and is not removed. Structural-edit key loss has no
  supported one-liner today.

### iOS fixes

- **The plugin could not be applied to a project without AGP at all**, and a pure KMP + Compose module
  with no Android target was skipped, which is the module a Compose Multiplatform iOS app keeps its UI in.
- **Under `org.gradle.configureondemand=true` the plugin did nothing and said nothing**; auto-derivation
  was off for every module whose name contains a hyphen; a colliding `-PhotswanIosBaseName` is rejected
  rather than producing a framework the container refuses.
- **Hot reload failed the build on any project with default configuration-cache settings**, and the
  reload feature could break the very build it serves: the default Xcode path had uncaught throws where
  the sibling task named the same exception and skipped.
- **A build that changes nothing no longer pays for the delta topology.** Device and Release builds
  stop paying for a simulator-only cache entirely.
- **Turning iOS off stayed off.** The plugin used to turn it back on again on every save.
- **The fast leg stopped telling you to run the command the IDE was already running**, the dynamic
  framework stopped losing its declared `baseName`, and the bundle id stopped picking the wrong target.

### Android fixes

- **A reload no longer compiles modules your app does not use.** `hotReload<Variant>` used to depend on
  every module in the build that the plugin had reached, so a test-support module, or a second
  application module, became a compile dependency of your reload. A test-support module that does not
  compile on its own made hot reload impossible on an app whose `assembleDebug` is green. The reload now
  compiles exactly the app variant's own resolved dependency closure, and no module the app actually
  uses is lost. `-Photswan.crossModuleScope=all` restores the previous behaviour if you need it.

### Desktop fixes

- **A desktop reload no longer compiles your test-support modules.** `hotswanReload<Jvm>Main` depended
  on every instrumented `jvm()` module in the build, including test-support modules that may not compile
  on their own. A reload now excludes the modules that some module's **test** classpath resolves to and
  no module's **production** classpath does. `-Photswan.crossModuleScope=all` restores the previous
  behaviour.
- **It still reloads a module your app was launched with but does not declare.** On Desktop there is no
  app module to key on, and a conditional dependency gated on the tasks `run` uses is invisible to the
  invocation that reloads, so the exclusion is keyed on the whole build rather than on any one app.
  Such modules stay in the reload, a leaf module still aggregates every sibling, and your application
  module is never excluded, even if another module's tests depend on it. The one cost is that a desktop
  reload now resolves each instrumented module's test classpath; where that cannot be resolved, the
  exclusion simply does less.
