/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * One recorded UI step, replayable as a `hotswan ui` command line. [selector] is a stable selector chosen at
 * record time (a test tag, an exact text, a description), never a node id, which changes on every recompose.
 */
internal data class Step(val argv: List<String>) {
  /** The step's free arguments: everything after `--`, so a text such as `-5` is never read as an option. */
  val positionals: List<String>
    get() {
      val marker = argv.indexOf("--")
      return if (marker >= 0) argv.drop(marker + 1) else argv.drop(2).filterNot { it.startsWith("--") }
    }

  /**
   * The selector to wait for before the step, or `null`. A `scroll-to` target is never waited for: it is
   * off screen by definition until the step itself scrolls to it.
   */
  val waitFor: String?
    get() = when (argv.getOrNull(1)) {
      "tap", "long-tap" -> positionals.firstOrNull()?.takeUnless { it.startsWith("@") }
      "type" -> positionals.firstOrNull()?.takeIf { positionals.size >= 2 }
      else -> null
    }

  override fun toString(): String = argv.joinToString(" ") { if (it.contains(' ') || it.isEmpty()) "\"$it\"" else it }

  companion object {
    /** `ui <verb> [options] -- [positionals]`, the shape every recorded and replayed step has. */
    fun of(verb: String, options: List<String> = emptyList(), positionals: List<String> = emptyList()): Step =
      Step(listOf("ui", verb) + options + (if (positionals.isEmpty()) emptyList() else listOf("--") + positionals))
  }
}

/**
 * The trail of UI steps taken in each app process, and saved journeys built from it.
 *
 * Every successful `hotswan ui` action appends to `.hotswan/cli/trail.json`, under the app's session id. A new
 * session (the app restarted) starts a new trail, because a restarted app opens on its first screen again: a trail
 * is exactly the path from launch to where the user is now. Trails are kept per slot (one app on one device), so
 * driving the iOS app does not erase the path the Android app's `reload --restart` walks back.
 */
internal class Journeys(private val ws: Workspace) {
  private val trailFile = File(ws.cliDir, "trail.json")
  private val dir = File(ws.dir, "journeys")

  private class Trail(val session: String, val slot: String, val steps: List<Step>)

  /**
   * Appends [step] to the session's trail. Detours stay in it: whether a `back` undid the tap before it (or
   * a tap only toggled something) cannot be told from here, and replaying a detour is slower but correct.
   */
  fun record(session: String, slot: String, step: Step) = ws.locked {
    // By session alone: a session id names one process, and a trail the released CLI wrote under its `app` key
    // is then carried into the slot instead of starting over.
    val current = readTrails().firstOrNull { it.session == session }
    writeTrail(session, slot, current?.steps.orEmpty() + step)
  }

  /** The trail of [session], or nothing when the app has restarted since it was recorded. */
  fun trail(session: String): List<Step> = readTrails().firstOrNull { it.session == session }?.steps.orEmpty()

  fun replaceTrail(session: String, slot: String, steps: List<Step>) = ws.locked { writeTrail(session, slot, steps) }

  fun save(name: String, steps: List<Step>): File {
    require(name.matches(Regex("[A-Za-z0-9._-]+"))) { "journey names use letters, digits, '.', '_' and '-'" }
    dir.mkdirs()
    val f = File(dir, "$name.json")
    f.writeText(encode(steps))
    return f
  }

  fun load(name: String): List<Step>? = File(dir, "$name.json").takeIf { it.isFile }?.let { decode(it.readText()) }

  fun names(): List<String> = dir.listFiles { f -> f.extension == "json" }?.map { it.nameWithoutExtension }?.sorted().orEmpty()

  /** Newest first. A file from before trails were kept per slot holds one, at its top level, keyed by `app`. */
  private fun readTrails(): List<Trail> = runCatching {
    val o = Json.parseToJsonElement(trailFile.readText()).jsonObject
    fun trailOf(t: JsonObject) = Trail(t.str("session").orEmpty(), t.str("slot") ?: t.str("app").orEmpty(), decode(t["steps"].toString()))
    (o["trails"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::trailOf) } ?: listOf(trailOf(o))
  }.getOrDefault(emptyList())

  private fun writeTrail(session: String, slot: String, steps: List<Step>) {
    ws.ensure()
    // The slot's older session is a process that has since restarted, so its trail leads nowhere.
    val trails = listOf(Trail(session, slot, steps)) + readTrails().filterNot { it.slot == slot || it.session == session }
    val doc = buildJsonObject {
      put(
        "trails",
        JsonArray(
          trails.take(KEPT_SLOTS).map { t ->
            buildJsonObject {
              put("session", t.session)
              put("slot", t.slot)
              put("steps", Json.parseToJsonElement(encode(t.steps)))
            }
          },
        ),
      )
    }
    ws.writeAtomically(trailFile, doc.toString())
  }

  companion object {
    /** Devices and apps driven from one project; the least recently driven beyond these is forgotten. */
    const val KEPT_SLOTS: Int = 8

    fun androidSlot(serial: String, packageName: String): String = "android:$serial:$packageName"

    fun encode(steps: List<Step>): String =
      JsonArray(steps.map { s -> JsonArray(s.argv.map { JsonPrimitive(it) }) }).toString()

    fun decode(text: String): List<Step> =
      (Json.parseToJsonElement(text) as? JsonArray).orEmpty().mapNotNull { e ->
        (e as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.takeIf { it.size >= 2 && it[0] == "ui" }?.let(::Step)
      }

    /**
     * The most stable selector for [node] on [tree]: a test tag, then an exact text, then a description, each
     * only when it names one node; else the node's centre, which survives nothing but is better than nothing.
     */
    fun stableSelector(tree: UiTree, node: UiNode): String {
      // Unique the way a replayed tap judges it: every match acts on this node. The iOS accessibility mirror gives a
      // button its children's label as well, so "Accept" matches the button and its label, and a node count of one
      // recorded every button tap there as a point, which the simulator cannot replay. A lone match that clicks
      // nothing is unique too: a label inside a node nothing clicks (a scrolled list) leads to that node. A lone
      // match that clicks something else (an "Edit" button inside the tapped row) is not: replayed, it taps Edit.
      fun clickTarget(n: UiNode) = tree.actionTarget(n, "OnClick")?.id
      val own = clickTarget(node) ?: node.id
      fun unique(sel: Selector): Boolean {
        val matches = Matcher.find(tree, sel).nodes
        val lone = matches.singleOrNull()
        if (lone != null && clickTarget(lone).let { it == null || it == own }) return true
        return matches.isNotEmpty() && matches.all { (clickTarget(it) ?: it.id) == own }
      }
      if (node.testTag.isNotEmpty() && unique(Selector(Selector.Field.TAG, node.testTag))) return "tag=${node.testTag}"
      if (node.text.isNotEmpty() && unique(Selector(Selector.Field.TEXT, node.text))) return "text=${node.text}"
      if (node.contentDescription.isNotEmpty() && unique(Selector(Selector.Field.DESC, node.contentDescription))) {
        return "desc=${node.contentDescription}"
      }
      // A label inside the clickable node often names it better than the node itself.
      tree.nodes.filter { it.parentId == node.id && it.text.isNotEmpty() }.firstOrNull { unique(Selector(Selector.Field.TEXT, it.text)) }
        ?.let { return "text=${it.text}" }
      return "@${node.centerX},${node.centerY}"
    }
  }
}

/** Runs `hotswan` command lines in this process and returns their JSON documents. */
internal class InProcess(private val cwd: File, private val common: List<String>) {
  class Result(val code: Int, val doc: JsonObject?, val stdout: String, val stderr: String) {
    val message: String
      get() = doc?.str("message") ?: stderr.lines().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
  }

  fun run(argv: List<String>, json: Boolean = true): Result {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    // Options first: a step's own `--` must stay the last option marker, after which everything is text.
    val full = common + (if (json) listOf("--json") else emptyList()) + argv
    val code = Cli(PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8), cwd).run(full)
    // A cancelled call (the command caught the interrupt and kept the flag) ends here, not in the next step.
    if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
    val text = out.toString(Charsets.UTF_8)
    val doc = if (json) runCatching { Json.parseToJsonElement(text.trim().lines().last()).jsonObject }.getOrNull() else null
    return Result(code, doc, text, err.toString(Charsets.UTF_8))
  }
}

/**
 * Replays [steps]: before each step that names a node, waits for it to appear, so a replay does not race a
 * screen still animating in. Stops at the first failure and says which step it was.
 */
internal class Replayer(private val cli: InProcess, private val out: Out) {
  class Outcome(val done: Int, val total: Int, val failedStep: Step?, val message: String?) {
    val ok: Boolean get() = failedStep == null
  }

  fun replay(steps: List<Step>, waitMs: Long = 10_000): Outcome {
    steps.forEachIndexed { i, step ->
      out.progress("  ${i + 1}/${steps.size} $step")
      step.waitFor?.let { sel ->
        val waited = cli.run(listOf("ui", "wait", "--timeout", "${waitMs}ms", "--", sel))
        if (waited.code != ExitCode.OK) return Outcome(i, steps.size, step, "waiting for $sel: ${waited.message}")
      }
      // A screen that is still loading (no list yet to scroll) fails a step that would pass a moment later.
      val deadline = System.currentTimeMillis() + waitMs
      val verb = step.argv[1]
      val argv = listOf("ui", verb, "--no-record") + (if (verb == "scroll-to") listOf("--timeout", "${waitMs}ms") else emptyList()) + step.argv.drop(2)
      var r = cli.run(argv)
      while (r.code != ExitCode.OK && r.code != ExitCode.USAGE && System.currentTimeMillis() < deadline) {
        Thread.sleep(RETRY_MS)
        r = cli.run(argv)
      }
      if (r.code != ExitCode.OK) return Outcome(i, steps.size, step, r.message)
      Thread.sleep(UiCommand.SETTLE_MS)
    }
    // The last step usually starts a transition, and the screen may still be loading: return once it holds
    // still, so whatever runs next (a reload's before-shot) sees the finished screen.
    awaitStill()
    return Outcome(steps.size, steps.size, null, null)
  }

  private fun awaitStill(timeoutMs: Long = 6_000) {
    val deadline = System.currentTimeMillis() + timeoutMs
    var last: String? = null
    while (System.currentTimeMillis() < deadline) {
      val nodes = cli.run(listOf("ui", "tree")).doc?.get("nodes")?.toString()
      if (nodes != null && nodes == last) return
      last = nodes
      Thread.sleep(STILL_POLL_MS)
    }
  }

  companion object {
    const val RETRY_MS: Long = 500
    const val STILL_POLL_MS: Long = 400
  }
}

/** `hotswan journey <list|show|save|run|clear> [name]`. */
internal class JourneyCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("journey", setOf("app", "timeout") + UiCommand.TARGET_OPTIONS)
    val ws = s.requireWorkspace()
    val journeys = Journeys(ws)
    val sub = args.positional(0) ?: "show"
    val name = args.positional(1)
    val out = s.out
    return when (sub) {
      "list" -> {
        val names = journeys.names()
        out.emit("journey list", true, ExitCode.OK) { put("journeys", JsonArray(names.map { JsonPrimitive(it) })) }
        if (names.isEmpty()) out.line(out.dim("(no journeys; walk to a screen with `hotswan ui …`, then `hotswan journey save <name>`)"))
        names.forEach { out.line(it) }
        ExitCode.OK
      }
      "show" -> {
        val steps = if (name != null) journeys.load(name) ?: throw notFound(name, journeys) else currentTrail(journeys)
        out.emit("journey show", true, ExitCode.OK) { put("steps", JsonArray(steps.map { JsonPrimitive(it.toString()) })) }
        if (steps.isEmpty()) out.line(out.dim("(empty: no `hotswan ui` action recorded in this app session)"))
        steps.forEachIndexed { i, st -> out.line("${i + 1}. hotswan $st") }
        ExitCode.OK
      }
      "save" -> {
        val n = name ?: throw UsageException("usage: hotswan journey save <name>")
        val steps = currentTrail(journeys)
        if (steps.isEmpty()) {
          throw CliFailure(ExitCode.NOT_FOUND, "Nothing to save: no `hotswan ui` action was recorded in this app session.", "Walk to the screen with `hotswan ui tap …`, then save.")
        }
        val file = runCatching { journeys.save(n, steps) }.getOrElse { throw UsageException(it.message.orEmpty()) }
        out.emit("journey save", true, ExitCode.OK) {
          put("name", n)
          put("steps", steps.size)
          put("path", file.absolutePath)
        }
        out.line("${out.okMark} saved journey $n (${steps.size} step${if (steps.size == 1) "" else "s"})")
        ExitCode.OK
      }
      "run" -> {
        val n = name ?: throw UsageException("usage: hotswan journey run <name>")
        val steps = journeys.load(n) ?: throw notFound(n, journeys)
        runJourney(s, n, steps, args.durationMs("timeout") ?: 10_000)
      }
      "clear" -> {
        val app = s.drivenApp()
        journeys.replaceTrail(app.sessionId, app.trailSlot, emptyList())
        out.emit("journey clear", true, ExitCode.OK)
        out.line("${out.okMark} cleared the trail of this app session")
        ExitCode.OK
      }
      else -> throw UsageException("usage: hotswan journey <list|show|save|run|clear> [name]")
    }
  }

  private fun currentTrail(journeys: Journeys): List<Step> = journeys.trail(s.drivenApp().sessionId)

  private fun notFound(name: String, journeys: Journeys) = CliFailure(
    ExitCode.NOT_FOUND,
    "No journey named $name.",
    journeys.names().takeIf { it.isNotEmpty() }?.let { "Saved: ${it.joinToString()}." } ?: "Save one with `hotswan journey save <name>`.",
  )

  companion object {
    /** Replays [steps] in the running app and records them as the session's trail. */
    fun runJourney(s: Session, name: String, steps: List<Step>, waitMs: Long = 10_000): Int {
      val out = s.out
      val started = System.currentTimeMillis()
      val root = s.requireRoot()
      // Resolved once: every step then names the same app, and no target is guessed again per step (a device that
      // drops offline mid-journey would otherwise send the next step to a desktop app or a simulator).
      val app = s.drivenApp()
      // Every step would wait out its retries on the same answer: say it once, now.
      if (app is DrivenApp.Desktop) {
        val tree = Capture.semantics(app.socket).tree
        if (tree?.available != true) {
          throw CliFailure(
            ExitCode.NOT_READY,
            "The desktop app does not publish its screen to HotSwan${tree?.reason?.let { ": $it" }.orEmpty()}, so no journey can walk it.",
            UiCommand.DESKTOP_UI_REMEDY,
          )
        }
      }
      val stepArgs = commonArgs(s, root) + app.targetArgs()
      val replay = Replayer(InProcess(File(System.getProperty("user.dir")), stepArgs), out).replay(steps, waitMs)
      Journeys(s.requireWorkspace()).replaceTrail(app.sessionId, app.trailSlot, steps.take(replay.done))
      val elapsed = System.currentTimeMillis() - started
      if (!replay.ok) {
        throw CliFailure(
          ExitCode.NOT_FOUND,
          "Journey $name stopped at step ${replay.done + 1}/${replay.total} (`hotswan ${replay.failedStep}`): ${replay.message}",
          "Check the screen with `hotswan ui tree`; re-record with `hotswan journey save $name` once you are there.",
        )
      }
      out.emit("journey run", true, ExitCode.OK) {
        put("name", name)
        put("steps", steps.size)
        put("elapsedMs", elapsed)
      }
      out.line("${out.okMark} journey $name: ${steps.size} step${if (steps.size == 1) "" else "s"} in ${formatMs(elapsed)}")
      return ExitCode.OK
    }

    /** The options every in-process step must carry so it acts on the same project, device and app. */
    fun commonArgs(s: Session, root: File, module: String? = null, variant: String? = null): List<String> = buildList {
      module?.let {
        add("--module")
        add(it)
      }
      variant?.let {
        add("--variant")
        add(it)
      }
      add("--project")
      add(root.absolutePath)
      runCatching { s.device() }.getOrNull()?.let {
        add("--device")
        add(it.serial)
      }
      s.args.value("app")?.let {
        add("--app")
        add(it)
      }
      addAll(s.args.gradleArgOptions())
    }
  }
}
