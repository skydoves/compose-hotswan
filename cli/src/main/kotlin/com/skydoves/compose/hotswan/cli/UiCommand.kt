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

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * `hotswan ui …`: read the screen as text and drive it. Everything goes through the app's own semantics
 * (`0x17` dump, `0x19` actions), so a tap names a node, not a coordinate that moves with the layout; adb
 * input is the fallback for nodes that publish no action.
 */
internal class UiCommand(private val s: Session) {
  private val out = s.out
  private val args = s.args

  fun run(): Int {
    val sub = args.positional(0) ?: "tree"
    val rest = args.positionals.drop(1)
    return when (sub) {
      "tree", "dump" -> tree()
      "find" -> find(rest)
      "tap", "click" -> tap(rest, long = false)
      "long-tap", "long-click", "longtap" -> tap(rest, long = true)
      "type" -> type(rest)
      "scroll" -> scroll(rest)
      "scroll-to" -> scrollTo(rest)
      "wait" -> waitFor(rest)
      "back" -> press(listOf("back"))
      "press", "key" -> press(rest)
      else -> throw UsageException("unknown `ui` command '$sub'; try tree, find, tap, long-tap, type, scroll, scroll-to, wait, back, press")
    }
  }

  /** [screen] is the window extent from the latest dump; it follows rotation and folding, so it is never cached. */
  private class Context(val app: DrivenApp) {
    var screen: Pair<Int, Int>? = null
  }

  private fun context(): Context {
    val app = s.drivenApp()
    if (app is DrivenApp.Android) {
      s.workspace?.let { ws ->
        runCatching {
          ws.setConfig("app", app.id)
          ws.setState(mapOf("device" to app.where))
        }
      }
    }
    return Context(app)
  }

  /** Why a step that needs device input cannot run here, for the targets that take none ([DrivenApp.input]). */
  private fun noInput(ctx: Context, what: String): String = when (ctx.app.target) {
    Target.IOS -> "$what needs input the iOS simulator does not take from the CLI (`simctl` injects no taps, swipes or keys)"
    else -> "$what needs input the CLI cannot send to a desktop window"
  }

  private fun dump(ctx: Context): UiTree {
    val shot = Capture.semantics(ctx.app.socket)
    val tree = shot.tree ?: throw CliFailure(ExitCode.FAILED, "Could not read the screen: ${shot.error}", if (shot.outdated) outdatedRemedy(ctx.app.target) else READ_REMEDY)
    if (!tree.available) {
      // The desktop runtime answers but reads no screen yet (2.4.3: "implemented for Android hosts only"), and
      // no foreground or retry changes that.
      if (ctx.app.target == Target.DESKTOP) {
        throw CliFailure(ExitCode.NOT_READY, "The desktop app does not publish its screen to HotSwan: ${tree.reason}", DESKTOP_UI_REMEDY)
      }
      throw CliFailure(ExitCode.NOT_READY, "The app has no readable screen: ${tree.reason}", "Bring the app to the foreground and retry.")
    }
    ctx.screen = tree.extent()
    return tree
  }

  private fun visible(node: UiNode, screen: Pair<Int, Int>?): Boolean = screen == null || UiTree.onScreen(node, screen)

  // ── tree / find ────────────────────────────────────────────────────────────

  private fun tree(): Int {
    args.requireKnown("ui tree", setOf("all", "app") + TARGET_OPTIONS)
    val ctx = context()
    val tree = dump(ctx)
    if (out.json) {
      val nodes = tree.nodes.filter { args.has("all") || it.meaningful }
      out.emit("ui tree", true, ExitCode.OK) {
        put("app", ctx.app.id)
        ctx.screen?.let { put("screen", JsonArray(listOf(it.first, it.second).map { v -> kotlinx.serialization.json.JsonPrimitive(v) })) }
        put("nodeCount", tree.nodes.size)
        put("nodes", JsonArray(nodes.map { it.toJson() }))
      }
    } else {
      val outline = tree.outline(all = args.has("all"), screen = ctx.screen)
      out.line(outline.ifEmpty { "(the screen publishes no semantics)" })
    }
    return ExitCode.OK
  }

  private fun find(rest: List<String>): Int {
    args.requireKnown("ui find", setOf("app") + TARGET_OPTIONS)
    val selector = Selector.parse(rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui find <selector>") })
    val ctx = context()
    val match = Matcher.find(dump(ctx), selector)
    if (out.json) {
      out.emit("ui find", match.nodes.isNotEmpty(), if (match.nodes.isNotEmpty()) ExitCode.OK else ExitCode.NOT_FOUND) {
        if (match.nodes.isEmpty()) {
          put("message", "Nothing on screen matches $selector.")
          put("remedy", "Run `hotswan ui tree` to see the screen.")
        }
        put("selector", selector.toString())
        put("tier", match.tier)
        put("nodes", JsonArray(match.nodes.map { it.toJson() }))
      }
    } else if (match.nodes.isEmpty()) {
      out.line("${out.failMark} nothing matches $selector")
    } else {
      match.nodes.forEach { out.line(UiTree.describe(it, ctx.screen)) }
    }
    return if (match.nodes.isEmpty()) ExitCode.NOT_FOUND else ExitCode.OK
  }

  // ── tap / long-tap ─────────────────────────────────────────────────────────

  private fun tap(rest: List<String>, long: Boolean): Int {
    args.requireKnown(if (long) "ui long-tap" else "ui tap", setOf("index", "app", "shot", "max-width", "no-record") + TARGET_OPTIONS)
    val raw = rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui tap <text | tag=… | desc=… | #id | @x,y>") }
    val ctx = context()
    val verb = if (long) "long-tap" else "tap"
    parsePoint(raw)?.let { (x, y) ->
      val input = ctx.app.input ?: throw CliFailure(ExitCode.USAGE, "A $verb at @$x,$y: ${noInput(ctx, "a point")}.", "Name the node instead: `hotswan ui $verb \"<text>\"` (see `hotswan ui tree`).")
      val ok = input.tap(x, y, long)
      return finishAction(ctx, ok, verb, "($x,$y)", method = "adb", node = null, message = if (ok) null else "adb input failed", step = Step.of(verb, positionals = listOf("@$x,$y")))
    }
    val tree = dump(ctx)
    val node = pick(tree, Selector.parse(raw), ctx.screen)
    val action = if (long) "OnLongClick" else "OnClick"
    val target = tree.actionTarget(node, action)
    if (target != null) {
      val reply = ctx.app.socket.action(target.id, if (long) "longClick" else "click")
      val (ok, error) = actionOutcome(reply)
      if (ok) return finishAction(ctx, true, verb, UiTree.describe(target), "semantics", target, null, step = Step.of(verb, positionals = listOf(Journeys.stableSelector(tree, target))))
      if (ctx.app.input == null) {
        return finishAction(ctx, false, verb, UiTree.describe(target), "semantics", target, "the app's $verb action failed: $error")
      }
      out.debug("in-app $verb failed ($error); falling back to an adb tap")
    }
    // No node on the path publishes the action (a raw pointerInput, for one): tap its centre instead. Where no tap
    // can be sent that is final (the iOS runtime publishes no long-click at all), so a replay does not retry it.
    val input = ctx.app.input
      ?: return finishAction(
        ctx,
        false,
        verb,
        UiTree.describe(node),
        "semantics",
        node,
        "no node on its path has a ${if (long) "long-click" else "click"} action, and ${noInput(ctx, "tapping it")}",
        failCode = ExitCode.USAGE,
      )
    val ok = input.tap(node.centerX, node.centerY, long)
    return finishAction(ctx, ok, verb, UiTree.describe(node), "adb", node, if (ok) null else "adb input failed", step = Step.of(verb, positionals = listOf(Journeys.stableSelector(tree, node))))
  }

  /** `@540,1200` as a raw point. The `@` is required: a label such as `1,000` is text, not a coordinate. */
  private fun parsePoint(raw: String): Pair<Int, Int>? {
    val m = Regex("^@\\s*(\\d+)\\s*,\\s*(\\d+)$").find(raw.trim()) ?: return null
    return m.groupValues[1].toInt() to m.groupValues[2].toInt()
  }

  /**
   * One node for [selector]. Several matches are only resolved when they are the same target (a label
   * inside its button); otherwise the caller must disambiguate with `--index`, never a silent guess.
   */
  private fun pick(tree: UiTree, selector: Selector, screen: Pair<Int, Int>?): UiNode {
    val match = Matcher.find(tree, selector)
    if (match.nodes.isEmpty()) {
      val near = tree.nodes.filter { it.label.isNotEmpty() }.map { it.label }.distinct()
        .sortedBy { Args.editDistance(it.lowercase(), selector.value.lowercase()) }.take(5)
      throw CliFailure(
        ExitCode.NOT_FOUND,
        "Nothing on screen matches $selector.",
        if (near.isEmpty()) "Run `hotswan ui tree` to see the screen." else "On screen: ${near.joinToString { "\"$it\"" }}. Run `hotswan ui tree` for all.",
      )
    }
    val visible = screen?.let { sc -> match.nodes.filter { UiTree.onScreen(it, sc) } }?.ifEmpty { null } ?: match.nodes
    args.int("index")?.let { i ->
      return visible.getOrNull(i - 1) ?: throw CliFailure(ExitCode.NOT_FOUND, "--index $i is out of range: $selector matches ${visible.size}.")
    }
    val targets = visible.groupBy { tree.actionTarget(it, "OnClick")?.id ?: it.id }
    if (targets.size == 1) return visible.first()
    throw CliFailure(
      ExitCode.NOT_FOUND,
      "$selector matches ${visible.size} nodes:\n" + visible.take(8).mapIndexed { i, n -> "  ${i + 1}. ${UiTree.describe(n, screen)}" }.joinToString("\n"),
      "Pick one with --index <n>, or use a more specific selector (text=…, tag=…, #id).",
    )
  }

  private fun actionOutcome(reply: FrameReply): Pair<Boolean, String?> = when (reply) {
    is FrameReply.Data -> {
      val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(reply.text) as JsonObject }.getOrNull()
      val ok = o?.get("success")?.jsonPrimitive?.booleanOrNull == true
      ok to (o?.get("errorMessage")?.jsonPrimitive?.contentOrNull ?: if (o == null) "unreadable reply" else null)
    }
    is FrameReply.Unsupported -> false to "the app's runtime predates input actions"
    is FrameReply.Unavailable -> false to reply.reason
  }

  /**
   * Reports one action. A successful one is also appended to the app session's trail as [step], unless it is
   * a replay (`--no-record`), so `hotswan journey save` can turn the path to this screen into a journey.
   */
  private fun finishAction(
    ctx: Context,
    ok: Boolean,
    verb: String,
    what: String,
    method: String,
    node: UiNode?,
    message: String?,
    step: Step? = null,
    failCode: Int = ExitCode.FAILED,
  ): Int {
    if (ok && step != null && !args.has("no-record")) {
      s.workspace?.let { ws -> runCatching { Journeys(ws).record(ctx.app.sessionId, ctx.app.trailSlot, step) } }
    }
    val shot = if (ok && args.has("shot")) {
      Thread.sleep(SETTLE_MS)
      saveShot(ctx.app.screenshot())
    } else {
      null
    }
    val code = if (ok) ExitCode.OK else failCode
    if (out.json) {
      out.emit("ui $verb", ok, code) {
        put("method", method)
        node?.let { put("node", it.toJson()) }
        message?.let { put("message", it) }
        shot?.file?.let { put("screenshot", it.absolutePath) }
        shot?.error?.let { put("screenshotError", it) }
      }
    } else {
      out.line(if (ok) "${out.okMark} $verb $what ${out.dim("($method)")}" else "${out.failMark} $verb $what failed: $message")
      shot?.let { printShot(it) }
    }
    return code
  }

  /** A `--shot` the user asked for: the file, or why there is none. Never silently nothing. */
  private class SavedShot(val file: File?, val error: String?)

  /** [shot] is null for a target the CLI cannot capture ([DrivenApp.screenshot]). */
  private fun saveShot(shot: Shot?): SavedShot {
    shot ?: return SavedShot(null, "the CLI does not capture a Compose Desktop window")
    val image = shot.image ?: return SavedShot(null, "the screenshot failed: ${shot.error}")
    val file = ScreenshotCommand.defaultFile(s)
    ImageDiff.writePng(ImageDiff.scaled(image.toBufferedImage(), args.int("max-width") ?: 720), file)
    return SavedShot(file, null)
  }

  private fun printShot(shot: SavedShot) {
    shot.file?.let { out.line(out.cyan("→ ${it.path}")) }
    shot.error?.let { out.line("${out.warnMark} --shot: $it") }
  }

  // ── type ───────────────────────────────────────────────────────────────────

  private fun type(rest: List<String>): Int {
    args.requireKnown("ui type", setOf("index", "app", "shot", "max-width", "no-record") + TARGET_OPTIONS)
    if (rest.isEmpty()) throw UsageException("usage: hotswan ui type [<field selector>] <text>")
    val ctx = context()
    val tree = dump(ctx)
    val (field, text) = if (rest.size >= 2) {
      pick(tree, Selector.parse(rest.dropLast(1).joinToString(" ")), ctx.screen) to rest.last()
    } else {
      val fields = tree.nodes.filter { "SetText" in it.actions && visible(it, ctx.screen) }
      // The iOS runtime (2.4.3) reads UIKit's accessibility mirror, which publishes taps only: no field there takes
      // text, so "no text field" would send the user looking for one that is on screen.
      if (fields.isEmpty() && ctx.app.input == null) {
        throw CliFailure(ExitCode.USAGE, "No field on screen takes text from the app's runtime, and ${noInput(ctx, "typing")}.", NO_TYPE_REMEDY)
      }
      val only = fields.singleOrNull() ?: throw CliFailure(
        ExitCode.NOT_FOUND,
        if (fields.isEmpty()) "No text field on screen." else "${fields.size} text fields on screen; name one: `hotswan ui type <field> <text>`.",
        fields.take(5).joinToString("; ") { UiTree.describe(it) }.ifEmpty { null },
      )
      only to rest.single()
    }
    val target = tree.actionTarget(field, "SetText")
    if (target != null) {
      val (ok, error) = actionOutcome(ctx.app.socket.action(target.id, "setText", mapOf("text" to text)))
      if (ok) return finishAction(ctx, true, "type", "\"$text\" into ${UiTree.describe(target)}", "semantics", target, null, step = Step.of("type", positionals = listOf(Journeys.stableSelector(tree, target), text)))
      if (ctx.app.input == null) return finishAction(ctx, false, "type", "\"$text\"", "semantics", target, "the field's setText action failed: $error")
      out.debug("in-app setText failed ($error); falling back to adb input")
    }
    val input = ctx.app.input
      ?: return finishAction(
        ctx,
        false,
        "type",
        "\"$text\"",
        "semantics",
        field,
        "${UiTree.describe(field)} takes no text through the app, and ${noInput(ctx, "typing into it")}. $NO_TYPE_REMEDY",
        failCode = ExitCode.USAGE,
      )
    // `adb shell input text` only types ASCII; anything else needs the in-app path that just failed.
    if (text.any { it.code !in 0x20..0x7E }) {
      throw CliFailure(
        ExitCode.FAILED,
        "The field does not accept typing through the app (${UiTree.describe(field)}), and adb input can only type ASCII.",
        "Type ASCII text, or tap the field and use the device keyboard.",
      )
    }
    input.tap(field.centerX, field.centerY, long = false)
    Thread.sleep(150)
    val ok = input.text(text)
    return finishAction(ctx, ok, "type", "\"$text\"", "adb", field, if (ok) null else "adb input text failed", step = Step.of("type", positionals = listOf(Journeys.stableSelector(tree, field), text)))
  }

  // ── scroll ─────────────────────────────────────────────────────────────────

  private fun scroll(rest: List<String>): Int {
    args.requireKnown("ui scroll", setOf("up", "down", "left", "right", "distance", "app", "shot", "index", "max-width", "no-record") + TARGET_OPTIONS)
    val ctx = context()
    val tree = dump(ctx)
    val direction = when {
      args.has("up") -> "up"
      args.has("left") -> "left"
      args.has("right") -> "right"
      else -> "down"
    }
    val vertical = direction == "up" || direction == "down"
    // A named container, or every scrollable on screen best first; the next one is tried when the first did
    // not move (a horizontal pager the size of the screen holding the vertical list, for one).
    val candidates = if (rest.isNotEmpty()) listOf(scrollContainer(ctx, tree, rest)) else scrollCandidates(ctx, tree, vertical, final = true)
    // "Nothing moved" (exit 6) is only an answer when every scroll was sent and the screen read back after it.
    var unconfirmed: String? = null
    var unconfirmedRemedy = READ_REMEDY
    // Only "nothing here takes a scroll" on every candidate is final; a failed read or in-app scroll may pass again.
    var retryable = false
    for (container in candidates) {
      val distance = args.int("distance") ?: (((if (vertical) container.height else container.width).takeIf { it > 0 } ?: 1600) * 6 / 10)
      val (dx, dy) = when (direction) {
        "up" -> 0 to -distance
        "left" -> -distance to 0
        "right" -> distance to 0
        else -> 0 to distance
      }
      val method = performScroll(ctx, container, dx, dy)
      if (method == null) {
        unconfirmed = "could not scroll ${UiTree.describe(container)}: " + when {
          ctx.app.input != null -> "the in-app scroll and the adb swipe both failed".also { retryable = true }
          "ScrollBy" in container.actions -> "its in-app scroll failed, and ${noInput(ctx, "a swipe")}".also { retryable = true }
          else -> "it publishes no scroll action, and ${noInput(ctx, "a swipe")}".also { unconfirmedRemedy = NO_SCROLL_REMEDY }
        }
        continue
      }
      Thread.sleep(SETTLE_MS)
      val after = try {
        dump(ctx)
      } catch (e: CliFailure) {
        unconfirmed = "${e.message} (after scrolling ${UiTree.describe(container)})"
        retryable = true
        continue
      }
      if (motionSignature(after) != motionSignature(tree)) {
        return finishAction(ctx, true, "scroll $direction", "${distance}px in ${UiTree.describe(container)}", method, container, null, step = scrollStep(tree, container, rest, direction, distance))
      }
    }
    unconfirmed?.let { why ->
      val failCode = if (retryable) ExitCode.FAILED else ExitCode.USAGE
      return finishAction(ctx, false, "scroll $direction", "", "semantics", null, "$why. $unconfirmedRemedy", failCode = failCode)
    }
    return finishAction(
      ctx,
      false,
      "scroll $direction",
      "",
      "semantics",
      null,
      "nothing moved: the list is already at its end, or nothing on screen scrolls $direction",
      failCode = ExitCode.NOT_FOUND,
    )
  }

  /**
   * Scrolls [container] in-app, falling back to an adb swipe where the target takes one; the method used, or
   * `null` when nothing worked.
   */
  private fun performScroll(ctx: Context, container: UiNode, dx: Int, dy: Int): String? {
    if ("ScrollBy" in container.actions) {
      val (ok, error) = actionOutcome(ctx.app.socket.action(container.id, "scroll", mapOf("dx" to "$dx.0", "dy" to "$dy.0")))
      if (ok) return "semantics"
      out.debug("in-app scroll failed ($error); falling back to an adb swipe")
    }
    val input = ctx.app.input ?: return null
    val cx = container.centerX
    val cy = container.centerY
    return if (input.swipe(cx + dx / 2, cy + dy / 2, cx - dx / 2, cy - dy / 2)) "adb" else null
  }

  private fun motionSignature(tree: UiTree): List<String> = tree.motionSignature()

  /** The container a selector names: the node itself, or its nearest scrollable ancestor. */
  private fun scrollContainer(ctx: Context, tree: UiTree, rest: List<String>): UiNode {
    if (rest.isEmpty()) return scrollCandidates(ctx, tree, vertical = true).first()
    val node = pick(tree, Selector.parse(rest.joinToString(" ")), ctx.screen)
    return tree.actionTarget(node, "ScrollBy") ?: node
  }

  /**
   * Scrollable nodes on screen, the ones shaped like the direction first, larger before smaller. [final]: with none
   * and no swipe to send, no retry helps (`ui scroll`); `scroll-to` keeps it retryable, since its node may still come.
   */
  private fun scrollCandidates(ctx: Context, tree: UiTree, vertical: Boolean, final: Boolean = false): List<UiNode> {
    val screen = ctx.screen
    val scrollables = tree.nodes.filter { "ScrollBy" in it.actions && visible(it, screen) }
    if (scrollables.isEmpty()) {
      // Naming a container cannot help where no swipe can be sent: the iOS runtime (2.4.3) reads UIKit's
      // accessibility mirror, which publishes taps only.
      if (ctx.app.input == null) {
        throw CliFailure(
          if (final) ExitCode.USAGE else ExitCode.NOT_FOUND,
          "Nothing on screen publishes a scroll action, and ${noInput(ctx, "a swipe")}.",
          NO_SCROLL_REMEDY,
        )
      }
      throw CliFailure(ExitCode.NOT_FOUND, "Nothing scrollable on screen.", "Name a container: `hotswan ui scroll <selector>`.")
    }
    return scrollables.sortedWith(
      compareByDescending<UiNode> { if (vertical) it.height >= it.width else it.width >= it.height }
        .thenByDescending { it.width.toLong() * it.height },
    )
  }

  private fun scrollStep(tree: UiTree, container: UiNode, rest: List<String>, direction: String, distance: Int): Step = Step.of(
    "scroll",
    options = listOf("--$direction", "--distance", "$distance"),
    positionals = if (rest.isNotEmpty()) listOf(Journeys.stableSelector(tree, container)) else emptyList(),
  )

  /**
   * `ui scroll-to <selector>`: scrolls the main list until the selector is on screen (or the list stops
   * moving); `--index N` instead asks the list itself to jump to item N.
   */
  private fun scrollTo(rest: List<String>): Int {
    args.requireKnown("ui scroll-to", setOf("index", "up", "app", "shot", "timeout", "max-width", "no-record") + TARGET_OPTIONS)
    val ctx = context()
    args.int("index")?.let { index ->
      val tree = dump(ctx)
      // No later read finds a list here when the runtime publishes no scroll actions (iOS): final, not retried.
      val final = ctx.app.input == null
      val container = if (rest.isEmpty()) scrollCandidates(ctx, tree, vertical = true, final = final).first() else scrollContainer(ctx, tree, rest)
      val list = tree.actionTarget(container, "ScrollToIndex") ?: throw CliFailure(
        if (final) ExitCode.USAGE else ExitCode.NOT_FOUND,
        "${UiTree.describe(container)} cannot scroll to an index (not a lazy list).",
      )
      val (ok, error) = actionOutcome(ctx.app.socket.action(list.id, "scrollToIndex", mapOf("index" to index.toString())))
      val step = Step.of("scroll-to", options = listOf("--index", "$index"), positionals = if (rest.isNotEmpty()) listOf(Journeys.stableSelector(tree, list)) else emptyList())
      return finishAction(ctx, ok, "scroll-to", "item $index of ${UiTree.describe(list)}", "semantics", list, error, step = step)
    }
    val raw = rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui scroll-to <selector>  or  --index <n> [list]") }
    val selector = Selector.parse(raw)
    val deadline = System.currentTimeMillis() + (args.durationMs("timeout") ?: 20_000)
    var swipes = 0
    while (System.currentTimeMillis() < deadline) {
      val tree = dump(ctx)
      val hit = Matcher.find(tree, selector).nodes.firstOrNull { visible(it, ctx.screen) }
      if (hit != null) {
        val step = Step.of("scroll-to", options = if (args.has("up")) listOf("--up") else emptyList(), positionals = listOf(Journeys.stableSelector(tree, hit)))
        return finishAction(ctx, true, "scroll-to", "${UiTree.describe(hit)} after $swipes scroll(s)", "semantics", hit, null, step = step)
      }

      // The best-shaped scrollable that actually moves; a full-screen horizontal pager is skipped this way.
      var moved = false
      for (container in scrollCandidates(ctx, tree, vertical = true)) {
        val step = (container.height * 6 / 10).coerceAtLeast(200) * if (args.has("up")) -1 else 1
        performScroll(ctx, container, 0, step) ?: continue
        swipes++
        Thread.sleep(SETTLE_MS)
        val after = runCatching { dump(ctx) }.getOrNull() ?: continue
        if (motionSignature(after) != motionSignature(tree)) {
          moved = true
          break
        }
      }
      if (!moved) {
        // At the bottom of a paged list the next page is still loading: give the screen a moment to change
        // (a spinner, then new items) before calling it the end.
        val baseline = motionSignature(tree)
        val waitUntil = minOf(deadline, System.currentTimeMillis() + PAGE_LOAD_WAIT_MS)
        var grew = false
        while (System.currentTimeMillis() < waitUntil) {
          Thread.sleep(POLL_MS)
          val now = runCatching { dump(ctx) }.getOrNull() ?: continue
          if (motionSignature(now) != baseline) {
            grew = true
            break
          }
        }
        if (!grew) {
          throw CliFailure(ExitCode.NOT_FOUND, "Scrolled to the end ($swipes scrolls) without finding $selector.", "Try --up, or check `hotswan ui tree`.")
        }
      }
    }
    throw CliFailure(ExitCode.NOT_FOUND, "Timed out scrolling for $selector.")
  }

  // ── wait / press ───────────────────────────────────────────────────────────

  private fun waitFor(rest: List<String>): Int {
    args.requireKnown("ui wait", setOf("timeout", "gone", "app") + TARGET_OPTIONS)
    val selector = Selector.parse(rest.joinToString(" ").ifEmpty { throw UsageException("usage: hotswan ui wait <selector> [--gone] [--timeout 10s]") })
    val gone = args.has("gone")
    val ctx = context()
    // A desktop runtime that reads no screen answers the same at every read: say so now, not after the timeout.
    if (ctx.app.target == Target.DESKTOP) dump(ctx)
    val waited = awaitScreen(
      timeoutMs = args.durationMs("timeout") ?: 10_000,
      read = { dump(ctx) },
      matched = { tree -> Matcher.find(tree, selector).nodes.any { visible(it, ctx.screen) } != gone },
      timedOut = { ms, failure -> waitTimeout(selector.toString(), gone, ms, failure) },
    )
    if (out.json) {
      out.emit("ui wait", true, ExitCode.OK) {
        put("waitedMs", waited)
      }
    } else {
      out.line("${out.okMark} $selector ${if (gone) "is gone" else "is on screen"} ${out.dim("(${formatMs(waited)})")}")
    }
    return ExitCode.OK
  }

  private fun press(rest: List<String>): Int {
    args.requireKnown("ui press", setOf("app", "shot", "max-width", "no-record") + TARGET_OPTIONS)
    val key = rest.firstOrNull()?.lowercase() ?: throw UsageException("usage: hotswan ui press <back|home|enter|tab|menu|KEYCODE_…>")
    val code = when (key) {
      "back" -> "KEYCODE_BACK"
      "home" -> "KEYCODE_HOME"
      "enter" -> "KEYCODE_ENTER"
      "tab" -> "KEYCODE_TAB"
      "menu" -> "KEYCODE_MENU"
      "recents", "apps" -> "KEYCODE_APP_SWITCH"
      else -> if (key.startsWith("keycode_")) key.uppercase() else throw UsageException("unknown key '$key'")
    }
    if (s.target() != Target.ANDROID) {
      throw CliFailure(
        ExitCode.USAGE,
        "`ui press $key` sends an Android key event; the iOS simulator and a desktop window take none from the CLI.",
        "Tap the app's own control instead, such as its back button: `hotswan ui tap \"Back\"` (see `hotswan ui tree`).",
      )
    }
    val adb = s.requireAdb()
    val device = s.device()
    val ok = adb.keyEvent(device.serial, code).ok
    if (ok && !args.has("no-record")) {
      s.workspace?.let { ws ->
        runCatching { s.androidApp(device.serial) }.getOrNull()?.let { app ->
          runCatching { Journeys(ws).record(app.heartbeat.sessionId, Journeys.androidSlot(device.serial, app.packageName), Step.of("press", positionals = listOf(key))) }
        }
      }
    }
    val shot = if (ok && args.has("shot")) {
      Thread.sleep(SETTLE_MS)
      saveShot(Capture.android(adb, device.serial))
    } else {
      null
    }
    out.emit("ui press", ok, if (ok) ExitCode.OK else ExitCode.FAILED) {
      put("key", code)
      shot?.file?.let { put("screenshot", it.absolutePath) }
      shot?.error?.let { put("screenshotError", it) }
    }
    out.line(if (ok) "${out.okMark} pressed $key" else "${out.failMark} could not press $key")
    shot?.let { printShot(it) }
    return if (ok) ExitCode.OK else ExitCode.FAILED
  }

  companion object {
    /** Every `ui` subcommand takes these, to act on an app on another target. */
    val TARGET_OPTIONS: Set<String> = setOf("target", "udid", "bundle-id")

    const val SETTLE_MS: Long = 350
    const val POLL_MS: Long = 250

    /** How long the end of a list may take to show its next page before `scroll-to` calls it the end. */
    const val PAGE_LOAD_WAIT_MS: Long = 3_000

    const val READ_REMEDY: String = "Check that the app is still running (`hotswan status`); `hotswan logs --crash` shows a crash."

    const val NO_SCROLL_REMEDY: String =
      "Reach the node by tapping what leads to it (`hotswan ui tree`), or scroll the app yourself and try again."

    const val NO_TYPE_REMEDY: String = "Type it in the app yourself, then go on with `hotswan ui tap` (see `hotswan ui tree`)."

    const val DESKTOP_UI_REMEDY: String =
      "`hotswan ui` and `journey` need an app runtime that reads its screen: Android and the iOS simulator today. Look at the window instead."

    /** The CLI rebuilds an Android app; Xcode builds the iOS one. */
    fun outdatedRemedy(target: Target): String = when (target) {
      Target.IOS -> "Rebuild and run it from Xcode with the HotSwan this project applies."
      else -> "`hotswan run` rebuilds and relaunches it with the HotSwan this project applies."
    }

    /**
     * `ui wait`'s loop: [read] until [matched], and at the deadline the answer from [timedOut]. A failed read is kept
     * only until a read succeeds: one failure is a transition (a recreate, a dialog), but still failing at the deadline
     * is the answer, not "the node never came". Returns how long it waited.
     */
    fun <T : Any> awaitScreen(
      timeoutMs: Long,
      read: () -> T,
      matched: (T) -> Boolean,
      timedOut: (waitedMs: Long, lastReadFailure: CliFailure?) -> CliFailure,
      clock: () -> Long = System::currentTimeMillis,
      pause: () -> Unit = { Thread.sleep(POLL_MS) },
    ): Long {
      val started = clock()
      var readFailure: CliFailure? = null
      while (true) {
        val value = try {
          read().also { readFailure = null }
        } catch (e: CliFailure) {
          readFailure = e
          null
        } catch (e: InterruptedException) {
          throw e
        } catch (e: Exception) {
          readFailure = CliFailure(ExitCode.FAILED, "Could not read the screen: ${e.message ?: e.javaClass.simpleName}", READ_REMEDY)
          null
        }
        if (value != null && matched(value)) return clock() - started
        if (clock() - started > timeoutMs) throw timedOut(clock() - started, readFailure)
        pause()
      }
    }

    /**
     * How `ui wait` ends at its deadline. A crashed or backgrounded app is not "the node never came": when the last
     * read of the screen failed, that failure is the answer, with its own code and remedy.
     */
    fun waitTimeout(selector: String, gone: Boolean, waitedMs: Long, lastReadFailure: CliFailure?): CliFailure {
      val waited = formatMs(waitedMs)
      lastReadFailure?.let { e ->
        val why = e.message.orEmpty().removePrefix("Could not read the screen: ")
        return CliFailure(e.code, "Waited $waited for $selector, but the screen could not be read: $why", e.remedy ?: READ_REMEDY)
      }
      return CliFailure(
        ExitCode.NOT_FOUND,
        "Timed out after $waited waiting for $selector${if (gone) " to disappear" else ""}.",
        "`hotswan ui tree` shows what is on screen; --timeout waits longer.",
      )
    }
  }
}
