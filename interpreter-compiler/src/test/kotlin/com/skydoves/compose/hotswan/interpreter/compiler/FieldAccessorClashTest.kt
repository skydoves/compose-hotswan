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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * [SkipReasonCode.FIELD_ACCESSOR_CLASH]: a class whose copy reaches a private field from outside, when another field
 * of its class or file would get the same synthetic accessor (`isOpen` and `open` both get `access$setOpen$p`), stays
 * native instead of failing the build with a platform declaration clash.
 *
 * Every row compiles alone, so one failure cannot hide another. The oracle is the compiler's verdict and the class
 * files: every row builds without HotSwan, and with the guard off exactly the [refused] rows break, each on the
 * accessor its row names, either as a platform declaration clash or as two methods of one signature in one class file,
 * which kotlinc emits without a word for an accessor it generates late (`isInitialized`) and the JVM refuses to load.
 * The [conservative] rows build with the guard off too, yet are refused: what tells them apart lies in code that stays
 * native, or in erasure, which the guard does not model so that it never misses the [refused] ones.
 */
class FieldAccessorClashTest {

  @get:Rule val tmp = TemporaryFolder()

  @After fun guardBackOn() {
    System.clearProperty(GUARD)
  }

  private val interpreterStub = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """.trimIndent()

  private val helpers = """
    package demo
    import kotlin.reflect.KProperty
    class Box<T>(var v: T) {
      operator fun getValue(r: Any?, p: KProperty<*>): T = v
      operator fun setValue(r: Any?, p: KProperty<*>, n: T) { v = n }
    }
    @JvmInline value class Meters(val v: Int)
    fun interface SuspendAction { suspend fun run() }
    fun take(a: SuspendAction) {}
    inline fun later(crossinline f: () -> Unit): Runnable = object : Runnable { override fun run() = f() }
  """.trimIndent()

  private class Row(
    val body: String,
    val accessor: String = "",
    val file: String = "Demo.kt",
    val alsoRefused: List<String> = emptyList(),
  )

  /** Shapes HotSwan's copy turns into a clash, by the owner the refusal names, with the clashing accessor. */
  private val refused = linkedMapOf(
    // The constructor helper writes both initialized fields.
    "demo.Toggle" to Row(
      "class Toggle { private var isOpen = false; private var open = false; fun flip() { isOpen = !open } }",
      "access\$setOpen\$p(Ldemo/Toggle;Z)V",
    ),
    // Delegate fields `isPressed${'$'}delegate` and `pressed${'$'}delegate` share the delegate's type.
    "demo.PressState" to Row(
      "class PressState { var isPressed by Box(false); var pressed: Int? by Box<Int?>(null) }",
      "access\$setPressed\$delegate\$p(Ldemo/PressState;Ldemo/Box;)V",
    ),
    // An object's constant initializers stay in its static init; a copied method writing both is enough.
    "demo.ToggleObj" to Row(
      "object ToggleObj { private var isOpen = false; private var open = false; fun flip() { isOpen = !open; open = isOpen } }",
      "access\$setOpen\$p(Z)V",
    ),
    "demo.TopKt" to Row(
      "private var isOpen = false\nprivate var open = false\nfun flip() { isOpen = !open; open = isOpen }",
      "access\$setOpen\$p(Z)V",
      file = "Top.kt",
    ),
    // `Gate` stays native for its own pair, and its `f` writes `open` from outside the file facade; the facade's copy
    // then writes `isOpen` from outside.
    "demo.GateKt" to Row(
      "private var isOpen = false\nprivate var open = false\nfun flip() { isOpen = !isOpen }\n" +
        "class Gate { private var isShut = false; private var shut = false; fun f() { open = true; isShut = true; shut = true } }",
      "access\$setOpen\$p(Z)V",
      file = "Gate.kt",
      alsoRefused = listOf("demo.Gate"),
    ),
    // The companion's custom getter reads `Accent` from the companion; the copy of `sum` reads `accent` from outside.
    "demo.Tint" to Row(
      "class Tint { fun sum() = accent\ncompanion object { private val Accent: Int = \"a\".length\nget() = field + 1\n" +
        "private val accent: Int = \"b\".length\nfun touch() = Accent } }",
      "access\$getAccent\$cp()I",
    ),
    // The copy writes only `isOpen`; the inner class's own write of `open` needs the second accessor.
    "demo.Mixed" to Row(
      "class Mixed { private var isOpen = \"a\"; private lateinit var open: String; inner class In { fun set() { open = \"b\" } } }",
      "access\$setOpen\$p(Ldemo/Mixed;Ljava/lang/String;)V",
    ),
    // A companion's fields move into the outer class, whose own code reaches them directly.
    "demo.Panel" to Row(
      "class Panel { fun reset() { isOpen = false; open = false }\n" +
        "companion object { private var isOpen = \"a\".isEmpty(); private var open = \"b\".isEmpty() } }",
      "access\$setOpen\$cp(Z)V",
    ),
    // The companion's own write already needs one accessor.
    "demo.Panel2" to Row(
      "class Panel2 { fun reset() { isOpen = false }\n" +
        "companion object { private var isOpen = \"a\".isEmpty(); private var open = \"b\".isEmpty(); fun touch() { open = false } } }",
      "access\$setOpen\$cp(Z)V",
    ),
    // Read accessors capitalize too.
    "demo.Swatch" to Row(
      "class Swatch { private val Accent = \"a\".length; private val accent = \"b\".length; fun sum() = Accent + accent }",
      "access\$getAccent\$p(Ldemo/Swatch;)I",
    ),
    // A value class is its underlying type on the JVM.
    "demo.Ruler" to Row(
      "class Ruler { private var isOpen = Meters(\"a\".length); private var open = \"b\".length; fun flip() { isOpen = Meters(1); open = 1 } }",
      "access\$setOpen\$p(Ldemo/Ruler;I)V",
    ),
    // The copy writes `open`; the reference, which compiles to a class of its own, sets `isOpen` through the accessor.
    "demo.Form" to Row(
      "class Form { private lateinit var isOpen: String; private var open = \"b\".trim()\n" +
        "fun ref(): kotlin.reflect.KMutableProperty0<String> = ::isOpen; fun set() { open = \"x\" } }",
      "access\$setOpen\$p(Ldemo/Form;Ljava/lang/String;)V",
    ),
    // A type parameter erases to its bound.
    "demo.Bound" to Row(
      "class Bound<T : CharSequence> { private var isOpen: T? = null; private var open: CharSequence? = null; fun flip(t: T) { isOpen = t; open = t } }",
      "access\$setOpen\$p(Ldemo/Bound;Ljava/lang/CharSequence;)V",
    ),
    // ...to its class bound, wherever it is listed.
    "demo.Rep" to Row(
      "class Rep<T> where T : Comparable<T>, T : Number { private var isOpen: T? = null; private var open: Number? = null\n" +
        "fun flip(t: T) { isOpen = t; open = t } }",
      "access\$setOpen\$p(Ldemo/Rep;Ljava/lang/Number;)V",
    ),
    "demo.Lists" to Row(
      "class Lists { private var isItems: List<String> = listOf(\"a\"); private var items: MutableList<String> = mutableListOf(\"b\")\n" +
        "fun f() { isItems = listOf(); items = mutableListOf() } }",
      "access\$setItems\$p(Ldemo/Lists;Ljava/util/List;)V",
    ),
    "demo.ArrN" to Row(
      "class ArrN { private var isItems: Array<String> = arrayOf(); private var items: Array<String>? = null\n" +
        "fun f() { isItems = arrayOf(\"a\"); items = null } }",
      "access\$setItems\$p(Ldemo/ArrN;[Ljava/lang/String;)V",
    ),
    // A suspend function type is a function of one more parameter.
    "demo.Fn" to Row(
      "class Fn { private var isRun: suspend () -> Unit = {}; private var run: (Any?) -> Unit = {}; fun f() { isRun = {}; run = {} } }",
      "access\$setRun\$p(Ldemo/Fn;Lkotlin/jvm/functions/Function1;)V",
    ),
    // Only the nested class, which stays native, writes `open`.
    "demo.Outer" to Row(
      "class Outer { private lateinit var isOpen: String; private lateinit var open: String; fun f() { isOpen = \"x\" }\n" +
        "class Nested { fun g(o: Outer) { o.open = \"y\" } } }",
      "access\$setOpen\$p(Ldemo/Outer;Ljava/lang/String;)V",
    ),
    // Native code whose lambda compiles to a class of its own: a suspend lambda converted to a `fun interface`, and a
    // `crossinline` one the inline function captures. A suspend or generic function stays native.
    "demo.Sam" to Row(
      "class Sam { private lateinit var isOpen: String; private lateinit var open: String\n" +
        "suspend fun s() { take { open = \"x\" } }\nfun flip() { isOpen = \"y\" } }",
      "access\$setOpen\$p(Ldemo/Sam;Ljava/lang/String;)V",
    ),
    "demo.Later" to Row(
      "class Later { private lateinit var isOpen: String; private lateinit var open: String\n" +
        "fun <T> g(t: T) = later { open = \"x\" }\nfun flip() { isOpen = \"y\" } }",
      "access\$setOpen\$p(Ldemo/Later;Ljava/lang/String;)V",
    ),
    // The copy reaches `open` only through the body of an inline function it calls.
    "demo.InlOnly" to Row(
      "class InlOnly { private lateinit var isOpen: String; private lateinit var open: String\n" +
        "private inline fun touch() { open = \"x\" }\nfun flip() { touch() }\nsuspend fun s() { take { isOpen = \"y\" } } }",
      "access\$setOpen\$p(Ldemo/InlOnly;Ljava/lang/String;)V",
    ),
    // `isInitialized` on a reference reads the field directly; the copies read both fields that way, through two
    // accessors kotlinc puts in the sibling after its clash check, so the class file holds both.
    "demo.Init2" to Row(
      "class Init2 { private lateinit var open: String; private lateinit var Open: String\n" +
        "fun ready() = this::open.isInitialized\nfun readyToo() = this::Open.isInitialized }",
      "access\$getOpen\$p(Ldemo/Init2_INTERP;)Ljava/lang/String;",
    ),
    // An object's fields are static: the copy of `accent`'s getter reads it through an accessor in the object.
    "demo.ObjOwn" to Row(
      "object ObjOwn { private val Accent: Int = \"a\".length; private val accent: Int = \"b\".length\nget() = field + 1\n" +
        "fun g() = accent\nclass N { fun h() = Accent } }",
      "access\$getAccent\$p()I",
    ),
    // The copy's bound reference on the sibling becomes a getter call whose receiver the backend casts back to
    // `RunRef`, so its accessor lands next to the one the inner class needs for `accent`.
    "demo.RunRef" to Row(
      "class RunRef { private val Accent: Int = \"a\".length; private val accent: Int = \"b\".length\n" +
        "fun f() = run(::Accent)\ninner class In { fun g() = accent } }",
      "access\$getAccent\$p(Ldemo/RunRef;)I",
    ),
    // A local property delegated to a reference writes the field directly.
    "demo.Expander" to Row(
      "class Expander { private lateinit var isExpanded: String; private lateinit var expanded: String\n" +
        "fun f() { var v by this::isExpanded; v = \"x\" }\ninner class In { fun g() { expanded = \"y\" } } }",
      "access\$setExpanded\$p(Ldemo/Expander;Ljava/lang/String;)V",
    ),
    // A public property with a private default setter has no setter method.
    "demo.Pub" to Row(
      "class Pub { var isOpen = \"a\".isEmpty(); private set\nvar open = \"b\".isEmpty(); private set\nfun flip() { isOpen = true; open = true } }",
      "access\$setOpen\$p(Ldemo/Pub;Z)V",
    ),
  )

  /**
   * Refused although they build: the twin never gets its accessor, the two land in different classes, or the two types
   * erase apart.
   */
  private val conservative = linkedMapOf(
    // Only `sum`'s copy reads `accent`'s field from outside, and its custom getter's copy reads it in the sibling.
    "demo.Custom" to Row(
      "class Custom { private val Accent: Int = \"a\".length; private val accent: Int = \"b\".length\nget() = field + 1\nfun sum() = Accent + accent }",
    ),
    // A companion's private default setters are never emitted, so nothing else reaches `open`.
    "demo.Quiet" to Row(
      "class Quiet { fun reset() { isOpen = false }\ncompanion object { private var isOpen = \"a\".isEmpty(); private var open = \"b\".isEmpty() } }",
    ),
    // `by this::open` compiles to direct field reads, not a reference class.
    "demo.DelL" to Row(
      "class DelL { private lateinit var open: String; private lateinit var isOpen: String; var shown: String by this::open; fun flip() { isOpen = \"y\" } }",
    ),
    // The copy of `accent`'s getter reads it through the sibling's own accessor; nothing else reaches it from outside.
    "demo.CustomOwn" to Row(
      "class CustomOwn { private val Accent: Int = \"a\".length; private val accent: Int = \"b\".length\nget() = field + 1\nfun one() = accent }",
    ),
    // The copy's `isInitialized` reads the sibling's copy of `open` through an accessor in the sibling.
    "demo.Init" to Row(
      "class Init { private lateinit var open: String; private lateinit var Open: String\n" +
        "fun ready() = this::open.isInitialized\ninner class In { fun get() = Open.length } }",
    ),
    // The copy's reference needs the accessor the original's already has.
    "demo.RefOnly" to Row(
      "class RefOnly { private lateinit var isOpen: String; private lateinit var open: String\n" +
        "fun ref(): kotlin.reflect.KMutableProperty0<String> = ::isOpen; fun get() = open.length }",
    ),
    // Two reference types that erase apart: `Number` and `Comparable`, two array types, `String` and `URI`.
    "demo.RepK" to Row(
      "class RepK<T> where T : Comparable<T>, T : Number { private var isOpen: T? = null; private var open: Comparable<*>? = null\n" +
        "fun flip(t: T) { isOpen = t; open = t } }",
    ),
    "demo.ArrS" to Row(
      "class ArrS { private var isItems: Array<String>? = null; private var items: Array<Int>? = null; fun f() { isItems = null; items = null } }",
    ),
    "demo.Url" to Row(
      "class Url { private var URL: String = \"a\".trim(); private var uRL: java.net.URI? = null; fun f() { URL = \"x\"; uRL = null } }",
    ),
  )

  /** Near misses that must keep their sibling. */
  private val kept = linkedMapOf(
    "demo.Different" to Row("class Different { private var isOpen = false; private var open = 0 }"),
    "demo.VarVal" to Row("class VarVal { private var isOpen = false; private val open = false; fun flip() { isOpen = !open } }"),
    "demo.Plain" to Row("class Plain { private var opened = false; private var open = false; fun flip() { opened = !open } }"),
    "demo.NullBool" to Row(
      "class NullBool { private var isOpen = \"a\".isEmpty(); private var open: Boolean? = null; fun flip() { isOpen = true; open = true } }",
    ),
    // A nullable value class over a primitive stays boxed.
    "demo.MaybeMeters" to Row(
      "class MaybeMeters { private var isOpen = Meters(\"a\".length); private var open: Meters? = null; fun flip() { isOpen = Meters(1); open = Meters(2) } }",
    ),
    // A public `lateinit` field needs no accessor, and the copy sets it through `setOpen`.
    "demo.PubLate" to Row(
      "class PubLate { private var isOpen = \"a\".trim(); lateinit var open: String; fun flip() { isOpen = \"x\"; open = \"y\" } }",
    ),
    // A `@JvmField` field is public: the copy writes it directly.
    "demo.JvmF" to Row(
      "class JvmF { private var isOpen = \"a\".trim(); @JvmField var open = \"b\".trim(); fun flip() { isOpen = \"x\"; open = \"y\" } }",
    ),
    // The copy reads `Accent` through its public getter, and writing a `val`'s field needs no accessor.
    "demo.PubG" to Row(
      "class PubG { val Accent: Int = \"a\".length; private val accent: Int = \"b\".length; fun f() = Accent }",
    ),
    // A pair no copy touches.
    "demo.Idle" to Row("class Idle { private lateinit var isOpen: String; private lateinit var open: String; fun f() = 1 }"),
    // A `const` is inlined, so only `accent` gets an accessor.
    "demo.Konst" to Row(
      "class Konst { fun f() = Accent + accent\ncompanion object { private const val Accent = 1; private val accent = \"b\".length } }",
    ),
    // `access${'$'}setOpen${'$'}cp` for the companion's field, `access${'$'}setOpen${'$'}p` for the instance one.
    "demo.Split" to Row(
      "class Split { private var open = \"b\".isEmpty(); fun f() { isOpen = true; open = true }\ncompanion object { private var isOpen = \"a\".isEmpty() } }",
    ),
  )

  private fun compile(row: Row, hotswan: Boolean = true, skips: MutableList<SkipRecord>? = null) =
    InProcessKotlinCompiler.compile(
      workDir = tmp.newFolder(),
      sources = mapOf("Interpreter.kt" to interpreterStub, "Helpers.kt" to helpers, row.file to "package demo\n${row.body}"),
      dispatchRewriteEnabled = hotswan,
      instrumentObjects = true,
      skipSink = skips,
    )

  private fun errorsOf(r: InProcessKotlinCompiler.Result) = r.messages.filter { it.startsWith("ERROR") }

  /** `Class.method(descriptor)` for each method declared twice in one emitted class file. */
  private fun duplicateMethodsOf(r: InProcessKotlinCompiler.Result): List<String> =
    r.classesDir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.flatMap { file ->
      val seen = mutableListOf<String>()
      var owner = ""
      ClassReader(file.readBytes()).accept(
        object : ClassVisitor(Opcodes.ASM9) {
          override fun visit(v: Int, a: Int, name: String, s: String?, sup: String?, i: Array<out String>?) {
            owner = name
          }
          override fun visitMethod(a: Int, name: String, desc: String, s: String?, e: Array<out String>?): MethodVisitor? {
            seen += "$name$desc"
            return null
          }
        },
        ClassReader.SKIP_CODE,
      )
      seen.groupBy { it }.filterValues { it.size > 1 }.keys.map { "$owner.$it" }
    }.toList()

  /** The build's breakage: its compile errors, and any method a class file declares twice. */
  private fun breakageOf(r: InProcessKotlinCompiler.Result) = errorsOf(r) + duplicateMethodsOf(r).map { "DUPLICATE $it" }

  private fun siblingOf(owner: String) = owner.replace('.', '/') + "_INTERP"

  private fun clashRefusals(skips: List<SkipRecord>) = skips.filter { it.reasonCode == SkipReasonCode.FIELD_ACCESSOR_CLASH }

  @Test fun `every row compiles without HotSwan`() {
    for ((owner, row) in refused + conservative + kept) {
      val r = compile(row, hotswan = false)
      assertTrue("$owner must build without HotSwan:\n${breakageOf(r).joinToString("\n")}", r.success && breakageOf(r).isEmpty())
    }
  }

  @Test fun `a clashing pair keeps the owner native and the build green`() {
    for ((owner, row) in refused + conservative) {
      val skips = mutableListOf<SkipRecord>()
      val r = compile(row, skips = skips)
      assertTrue("$owner must build:\n${breakageOf(r).joinToString("\n")}", r.success && breakageOf(r).isEmpty())
      assertEquals("$owner: the refusals", (row.alsoRefused + owner).sorted(), clashRefusals(skips).map { it.fqClassName }.sorted())
      if (row.accessor.isNotEmpty()) {
        val accessorName = row.accessor.substringBefore('(')
        val detail = clashRefusals(skips).single { it.fqClassName == owner }.detail
        assertTrue("$owner: the detail names '$accessorName': $detail", "'$accessorName'" in detail)
      }
      for (native in row.alsoRefused + owner) {
        assertFalse("$native: no sibling is emitted", siblingOf(native) in r.emittedClassInternalNames())
      }
    }
  }

  @Test fun `a near miss keeps its sibling`() {
    for ((owner, row) in kept) {
      val skips = mutableListOf<SkipRecord>()
      val r = compile(row, skips = skips)
      assertTrue("$owner must build:\n${breakageOf(r).joinToString("\n")}", r.success && breakageOf(r).isEmpty())
      assertEquals("$owner: no clash refusal", emptyList<SkipRecord>(), clashRefusals(skips))
      assertTrue("$owner: the sibling is emitted", siblingOf(owner) in r.emittedClassInternalNames())
    }
  }

  @Test fun `with the guard off exactly the refused rows fail, each on its own accessor`() {
    System.setProperty(GUARD, "false")
    val failing = (refused + conservative + kept).filter { (owner, row) ->
      val breakage = breakageOf(compile(row))
      breakage.isNotEmpty().also { failed ->
        if (failed) {
          assertTrue(
            "$owner breaks on ${row.accessor}: $breakage",
            breakage.any {
              ("Platform declaration clash" in it && "(${row.accessor})" in it) ||
                (it.startsWith("DUPLICATE ") && it.endsWith(".${row.accessor}"))
            },
          )
        }
      }
    }.keys
    assertEquals(refused.keys, failing)
  }

  private companion object {
    const val GUARD = "hotswan.test.fieldAccessorClashGuard"
  }
}
