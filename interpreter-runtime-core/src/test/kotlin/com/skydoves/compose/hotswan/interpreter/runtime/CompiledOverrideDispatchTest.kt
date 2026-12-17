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
package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.interpreter.runtime.copkg.CoPkgBase
import com.skydoves.compose.hotswan.interpreter.runtime.copkg.CoPkgSameSub
import com.skydoves.compose.hotswan.interpreter.runtime.copkg.other.CoPkgOtherSub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

// Real compiled fixtures. A test installs the bytes of the classes it treats as interpreted, with
// every string constant tagged [INTERPRETED], so each result names the body that produced it: an
// untagged string came from a compiled body, a tagged one from the interpreter.

internal open class CoGreeter {
  fun greet(): String = name()

  protected open fun name(): String = "base"
}

internal open class CoPlainGreeter : CoGreeter()

internal open class CoOverridingGreeter : CoGreeter() {
  override fun name(): String = "compiled"
}

internal class CoGreeterGrandchild : CoOverridingGreeter()

internal class CoTitledGreeter : CoGreeter() {
  fun title(): String = "titled"
}

internal class CoWideGreeter : CoGreeter() {
  override fun name(): String = "wide"

  fun title(): String = "wide title"

  fun count(n: Int): Int = n

  private fun secret(): String = "secret"
}

/** Defines one class from [bytes], so dropping this loader is what drops the class. */
private class OneClassLoader(parent: ClassLoader, binaryName: String, bytes: ByteArray) : ClassLoader(parent) {
  val defined: Class<*> = defineClass(binaryName, bytes, 0, bytes.size)
}

internal open class CoBase {
  fun greet(): String = name()

  protected open fun name(): String = "base"
}

internal open class CoMid : CoBase() {
  override fun name(): String = "mid"
}

internal open class CoLeaf : CoMid()

internal class CoLeafOverride : CoMid() {
  override fun name(): String = "leaf"
}

internal class CoLeafChild : CoLeaf()

internal open class CoLazyMid : CoBase() {
  override fun name(): String = "lazy"
}

internal class CoLazyChild : CoLazyMid()

internal interface CoNamed {
  fun label(): String = "default"

  fun describe(): String = label()
}

internal class CoNamedPlain : CoNamed

internal class CoNamedOverride : CoNamed {
  override fun label(): String = "impl"
}

internal fun interface CoAction {
  fun run(): String

  fun runTwice(): String = run()
}

internal class CoOverloadGreeter : CoGreeter() {
  // Same name, another descriptor: an overload, not an override.
  fun name(suffix: String): String = "overload$suffix"
}

internal open class CoPublicGreeter {
  fun greet(): String = name()

  open fun name(): String = "base"
}

@JvmInline
internal value class CoUserId(val value: String)

internal open class CoRepo {
  fun run(id: String): String = load(id)

  open fun load(id: String): String = "repo"
}

internal open class CoUserRepo : CoRepo() {
  // An overload: Kotlin names it `load-<hash>`, with the same descriptor as `load(String)`.
  fun load(id: CoUserId): String = "user"
}

internal class CoUserRepoChild : CoUserRepo()

internal abstract class CoSource<T> {
  fun read(): Any? = value()

  abstract fun value(): T
}

/**
 * Issue #88: an interpreted call must select along the receiver's superclass chain as the JVM
 * does (JVMS 5.4.6, superinterfaces aside) when the receiver's runtime class, or a class between it
 * and the declared owner, is one HotSwan does not interpret and overrides the method. Such classes
 * are test classes in local unit tests, and on a device a class excluded with
 * `hotSwanCompiler { exclude(...) }`, a nested or anonymous class, generated Java, or a module built
 * without HotSwan.
 */
class CompiledOverrideDispatchTest {

  // ── the defect ──────────────────────────────────────────────────────────────────────────────

  @Test
  fun `an override declared in a test class is called`() {
    val greeter = object : CoGreeter() {
      override fun name() = "test"
    }
    assertEquals("the compiled program", "test", greeter.greet())
    assertEquals("test", call(CoGreeter::class.java, GREET, greeter, CoGreeter::class.java))
  }

  @Test
  fun `an override of a public method declared in a test class is called`() {
    val greeter = object : CoPublicGreeter() {
      override fun name() = "test"
    }
    assertEquals("test", call(CoPublicGreeter::class.java, GREET, greeter, CoPublicGreeter::class.java))
  }

  @Test
  fun `a compiled override above a compiled receiver class is called`() {
    assertEquals("compiled", CoGreeterGrandchild().greet())
    assertEquals("compiled", call(CoGreeter::class.java, GREET, CoGreeterGrandchild(), CoGreeter::class.java))
  }

  @Test
  fun `an interpreted class without the override reaches a compiled override above it`() {
    assertEquals("mid", CoLeaf().greet())
    assertEquals("mid", call(CoBase::class.java, GREET, CoLeaf(), *BASE_AND_LEAVES))
  }

  @Test
  fun `a compiled receiver below an interpreted class reaches a compiled override above both`() {
    assertEquals("mid", CoLeafChild().greet())
    assertEquals("mid", call(CoBase::class.java, GREET, CoLeafChild(), *BASE_AND_LEAVES))
  }

  @Test
  fun `a compiled override of an interface default is called`() {
    assertEquals("impl", CoNamedOverride().describe())
    assertEquals("impl", call(CoNamed::class.java, DESCRIBE, CoNamedOverride(), CoNamed::class.java))
  }

  @Test
  fun `a compiled superclass method wins over an interpreted interface default`() {
    assertEquals("class", CoJavaNamedViaSuper().describe())
    assertEquals("class", call(CoNamed::class.java, DESCRIBE, CoJavaNamedViaSuper(), CoNamed::class.java))
  }

  /** A SAM-converted lambda is a hidden class on this JVM: no class loader can load it by name. */
  @Test
  fun `a lambda implementing an interpreted fun interface is called`() {
    val action = CoAction { "lambda" }
    assertTrue("the shape under test is a hidden class", action.javaClass.isHidden)
    assertEquals("lambda", action.runTwice())
    assertEquals("lambda", call(CoAction::class.java, "runTwice()Ljava/lang/String;", action, CoAction::class.java))
  }

  @Test
  fun `a proxy implementing an interpreted interface answers through its handler`() {
    val proxy = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CoNamed::class.java)) { _, m, _ ->
      if (m.name == "label") "proxied" else error("unexpected ${m.name}")
    }
    assertEquals("proxied", call(CoNamed::class.java, DESCRIBE, proxy, CoNamed::class.java))
  }

  @Test
  fun `a same-package override of a package-private method is called`() {
    assertEquals("same", CoPkgSameSub().call())
    assertEquals("same", call(CoPkgBase::class.java, CALL, CoPkgSameSub(), CoPkgBase::class.java))
  }

  /** The base is abstract and the override is reached through the bridge `value()Object`. */
  @Test
  fun `a generic override reached through its bridge is called`() {
    val source = object : CoSource<String>() {
      override fun value() = "bridged"
    }
    assertTrue(
      "the shape under test declares the bridge value()Object",
      source.javaClass.declaredMethods.any { it.name == "value" && it.returnType == Any::class.java && it.isBridge },
    )
    assertEquals("bridged", source.read())
    assertEquals("bridged", call(CoSource::class.java, "read()Ljava/lang/Object;", source, CoSource::class.java))
  }

  @Test
  fun `an interpreted override between a compiled receiver and the owner is interpreted`() {
    assertEquals("lazy$INTERPRETED", call(CoBase::class.java, GREET, CoLazyChild(), CoBase::class.java, CoLazyMid::class.java))
  }

  /**
   * The overriding class is in the baseline but not registered yet (issue 63 made baseline
   * registration lazy): it counts as interpreted, so its interpreted body runs, not ART's.
   */
  @Test
  fun `an override in a lazily registered baseline class is interpreted`() {
    val table = tableOf(CoBase::class.java)
    val lazyName = internalName(CoLazyMid::class.java)
    val asked = mutableListOf<String>()
    table.setLazyBaselineProbe { name ->
      asked += name
      if (name == lazyName) table.installIfAbsentFromBytecode(interpretedBytes(CoLazyMid::class.java)) else null
    }
    assertEquals("lazy", CoLazyChild().greet())
    assertEquals("lazy$INTERPRETED", call(table, CoBase::class.java, GREET, CoLazyChild()))
    assertTrue("the probe registered $lazyName; asked $asked", lazyName in table.listInternalNames())
  }

  /**
   * A reload added `title()` to the interpreted owner, and a compiled subclass already declared one.
   * ART's owner has no `title()`, so the call resolves on the overriding class itself.
   */
  @Test
  fun `a compiled method matching a method a reload added to the owner is called`() {
    val owner = internalName(CoGreeter::class.java)
    assertTrue("ART's owner must lack title()", CoGreeter::class.java.declaredMethods.none { it.name == "title" })
    val node = ClassNode().also { ClassReader(interpretedBytes(CoGreeter::class.java)).accept(it, 0) }
    node.methods.add(
      method(Opcodes.ACC_PUBLIC, "title") {
        add(LdcInsnNode("base title$INTERPRETED"))
        add(InsnNode(Opcodes.ARETURN))
      },
    )
    node.methods.add(
      method(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "showTitle") {
        add(VarInsnNode(Opcodes.ALOAD, 0))
        add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, owner, "title", "()Ljava/lang/String;", false))
        add(InsnNode(Opcodes.ARETURN))
      },
    )
    val table = ClassTable().apply { installNew(InterpretedClass(node)) }
    assertEquals("titled", call(table, CoGreeter::class.java, "showTitle()Ljava/lang/String;", CoTitledGreeter()))
  }

  // ── what must not change ────────────────────────────────────────────────────────────────────

  @Test
  fun `a compiled subclass without an override runs the interpreted base`() {
    assertEquals("base$INTERPRETED", call(CoGreeter::class.java, GREET, CoPlainGreeter(), CoGreeter::class.java))
  }

  @Test
  fun `the base class receiver runs the interpreted base`() {
    assertEquals("base$INTERPRETED", call(CoGreeter::class.java, GREET, CoGreeter(), CoGreeter::class.java))
  }

  @Test
  fun `an interpreted override still wins over a compiled override above it`() {
    assertEquals("leaf$INTERPRETED", call(CoBase::class.java, GREET, CoLeafOverride(), *BASE_AND_LEAVES))
  }

  @Test
  fun `an interface default the compiled class does not override runs interpreted`() {
    assertEquals("default$INTERPRETED", call(CoNamed::class.java, DESCRIBE, CoJavaNamedPlain(), CoNamed::class.java))
  }

  @Test
  fun `a same-named overload is not an override`() {
    assertEquals("base$INTERPRETED", call(CoGreeter::class.java, GREET, CoOverloadGreeter(), CoGreeter::class.java))
  }

  /**
   * An interpreted class's value-class overload `load-<hash>(String)` shares the overridden method's
   * descriptor; only an exact name and descriptor make an override.
   */
  @Test
  fun `an interpreted value-class overload is not an override`() {
    assertTrue(
      "the shape under test is a mangled overload with the same descriptor",
      CoUserRepo::class.java.declaredMethods.any { it.name.startsWith("load-") && Type.getMethodDescriptor(it) == LOAD.substring(4) },
    )
    assertEquals("the compiled program", "repo", CoUserRepoChild().run("id"))
    val table = tableOf(CoRepo::class.java, CoUserRepo::class.java)
    assertEquals(
      "repo$INTERPRETED",
      call(table, CoRepo::class.java, "run(Ljava/lang/String;)Ljava/lang/String;", CoUserRepoChild(), "id"),
    )
  }

  @Test
  fun `a same-named method in another package does not override a package-private one`() {
    assertEquals("the compiled program", "base", CoPkgOtherSub().call())
    assertEquals("base$INTERPRETED", call(CoPkgBase::class.java, CALL, CoPkgOtherSub(), CoPkgBase::class.java))
  }

  /**
   * javac calls a nestmate's private method with INVOKEVIRTUAL. A private method is selected as
   * resolved (JVMS 5.4.6), so a subclass method of the same name and descriptor never runs.
   */
  @Test
  fun `a private method is never routed to a same-named subclass method`() {
    val owner = internalName(CoJavaSecretive::class.java)
    val callerBytes = interpretedBytes(CoJavaSecretive.Caller::class.java)
    val callNode = ClassNode().also { ClassReader(callerBytes).accept(it, 0) }.methods.single { it.name == "call" }
    assertTrue(
      "the shape under test is javac's INVOKEVIRTUAL of the private secret()",
      callNode.instructions.any { it is MethodInsnNode && it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == owner && it.name == "secret" },
    )
    assertEquals("the compiled program", "private", CoJavaSecretive.Caller.call(CoJavaSecretive.Sub()))
    val table = tableOf(CoJavaSecretive::class.java, CoJavaSecretive.Caller::class.java)
    assertEquals(
      "private$INTERPRETED",
      call(table, CoJavaSecretive.Caller::class.java, "call(L$owner;)Ljava/lang/String;", CoJavaSecretive.Sub()),
    )
  }

  /** One interpreter, so per-class caches cannot leak one receiver's answer into another's. */
  @Test
  fun `one interpreter answers each receiver class on its own`() {
    val table = tableOf(CoGreeter::class.java)
    val greeter = object : CoGreeter() {
      override fun name() = "test"
    }
    val expected = listOf(
      CoGreeterGrandchild() to "compiled",
      CoPlainGreeter() to "base$INTERPRETED",
      greeter to "test",
      CoOverloadGreeter() to "base$INTERPRETED",
      CoGreeter() to "base$INTERPRETED",
    )
    val interpreter = StackInterpreter(table, ReflectionArtBridge(javaClass.classLoader!!))
    val ic = checkNotNull(table.findInterpretedClass(internalName(CoGreeter::class.java)))
    val greet = checkNotNull(ic.findDeclaredMethod(GREET))
    for ((receiver, want) in expected + expected.reversed()) {
      assertEquals(receiver.javaClass.name, want, interpreter.interpret(ic, greet, arrayOf(receiver)))
    }
  }

  // ── decided on purpose ──────────────────────────────────────────────────────────────────────

  /**
   * A Kotlin class declares a forwarder for each interface default it inherits (`label()`, flagged
   * bridge, calling `CoNamed.super.label()`), and the JVM selects that forwarder, so the compiled
   * default runs. Skipping such forwarders would need a flag heuristic that Kotlin's other
   * non-synthetic bridges (`size()` forwarding to `getSize()`) break. The shape needs an interpreted
   * interface implemented by a compiled class, which a device does not produce: the build siblings
   * only classes and objects (`ClassSplitter.structuralIneligibilityOf`), interfaces stay out of the
   * install-time baseline (`BytecodeExtractorTask`), and an interface a reload adds is in no DEX.
   */
  @Test
  fun `a Kotlin implementer's default forwarder is the method the JVM selects`() {
    val forwarder = CoNamedPlain::class.java.getDeclaredMethod("label")
    assertTrue("the shape under test is Kotlin's non-synthetic forwarder", forwarder.isBridge && !forwarder.isSynthetic)
    assertEquals("default", call(CoNamed::class.java, DESCRIBE, CoNamedPlain(), CoNamed::class.java))
  }

  /**
   * A signature naming a class this process cannot load makes the class's declarations unreadable.
   * The walk then keeps the declared owner's method, as before #88, and says so once.
   */
  @Test
  fun `a class whose methods cannot be read keeps the declared owner's method`() {
    val unreadable = "com/skydoves/compose/hotswan/interpreter/runtime/CoUnreadableGreeter"
    val bytes = greeterSubclass(unreadable, "unreadable") {
      visitMethod(Opcodes.ACC_PUBLIC, "take", "(Lcom/skydoves/nowhere/Missing;)V", null, null).apply {
        visitCode()
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    val loader = OneClassLoader(javaClass.classLoader!!, unreadable.replace('/', '.'), bytes)
    assertTrue(
      "the shape under test cannot list its methods",
      runCatching { loader.defined.declaredMethods }.exceptionOrNull() is NoClassDefFoundError,
    )
    val receiver = loader.defined.getDeclaredConstructor().newInstance()
    val report = "cannot read the methods of ${loader.defined.name}"
    val lines = captureLog {
      assertEquals("base$INTERPRETED", call(CoGreeter::class.java, GREET, receiver, CoGreeter::class.java))
    }
    assertEquals(lines.toString(), 1, lines.count { report in it })

    // Read once per class: a second method asked of it neither reads nor reports again.
    val table = tableOf(CoGreeter::class.java)
    val selector = CompiledOverrideSelector(table, ReflectionArtBridge(javaClass.classLoader!!))
    val owner = internalName(CoGreeter::class.java)
    val twice = captureLog {
      for (key in listOf(NAME, GREET)) {
        assertNull(key, selector.select(loader.defined, owner, key, resolvedOn(table, CoGreeter::class.java, key)))
      }
    }
    assertEquals(twice.toString(), 1, twice.count { report in it })
    assertEquals(emptyMap<String, Int>(), selector.declaredAccessForTest(loader.defined))
  }

  /** The only trace of the route on a device: one line per overriding class and method. */
  @Test
  fun `running a compiled override is reported once`() {
    val table = tableOf(CoGreeter::class.java)
    val ic = checkNotNull(table.findInterpretedClass(internalName(CoGreeter::class.java)))
    val greet = checkNotNull(ic.findDeclaredMethod(GREET))
    val interpreter = StackInterpreter(table, ReflectionArtBridge(javaClass.classLoader!!))
    val lines = captureLog {
      repeat(3) { assertEquals("compiled", interpreter.interpret(ic, greet, arrayOf(CoGreeterGrandchild()))) }
    }
    val reports = lines.filter { "running the override compiled in ${CoOverridingGreeter::class.java.name}" in it }
    assertEquals(lines.toString(), 1, reports.size)
  }

  // ── what it keeps ───────────────────────────────────────────────────────────────────────────

  /**
   * The selector caches per receiver class. A class from a loader that is later dropped (a test's own
   * loader, Robolectric, a long-lived Compose Desktop process) must stay collectable while the
   * interpreter that called it lives on.
   */
  @Test
  fun `a receiver class from a dropped class loader stays collectable`() {
    val table = tableOf(CoGreeter::class.java)
    val interpreter = StackInterpreter(table, ReflectionArtBridge(javaClass.classLoader!!))
    val selector = selectorOf(interpreter)
    val throwaway = greetThrowawayDetached(table, interpreter)
    assertEquals("the selector must hold the class, else this proves nothing", 1, selector.cachedClassCountForTest())
    assertTrue(
      "a class whose loader was dropped is still reachable $AWAIT_MS ms and repeated System.gc() later",
      awaitCollected(throwaway),
    )
    assertEquals("its entry goes with it", 0, selector.cachedClassCountForTest())
    java.lang.ref.Reference.reachabilityFence(interpreter)
  }

  /** Control for the test above: the same harness must report a class that is still held as kept. */
  @Test
  fun `control - a class still held strongly is reported as kept`() {
    val table = tableOf(CoGreeter::class.java)
    val interpreter = StackInterpreter(table, ReflectionArtBridge(javaClass.classLoader!!))
    val selector = selectorOf(interpreter)
    // The shape the selector's cache had before weak keys: a strong map keyed by the class.
    val strong = ConcurrentHashMap<Class<*>, Any>()
    val held = greetThrowawayDetached(table, interpreter, alsoInto = strong)
    assertFalse("the harness must see a class that is still reachable", awaitCollected(held))
    assertEquals(1, selector.cachedClassCountForTest())
    // Read after the poll: an unread holder may be dead to the JIT, which would void this control.
    assertSame(held.get(), strong.keys.single())
    java.lang.ref.Reference.reachabilityFence(interpreter)
  }

  /**
   * A compiled class's declarations are read once, whole, and answer every later method: a deep
   * compiled chain would otherwise be reflected again for each new method name asked of it.
   */
  @Test
  fun `a compiled class's declarations are read once for every method asked of it`() {
    val table = tableOf(CoGreeter::class.java)
    val selector = CompiledOverrideSelector(table, ReflectionArtBridge(javaClass.classLoader!!))
    val owner = internalName(CoGreeter::class.java)
    val wide = CoWideGreeter::class.java
    assertNull(selector.select(wide, owner, GREET, resolvedOn(table, CoGreeter::class.java, GREET)))
    val first = checkNotNull(selector.declaredAccessForTest(wide)) { "the walk through ${wide.name} must read it" }
    assertEquals(
      "every method the class declares, not only the one asked for",
      setOf(NAME, "title()Ljava/lang/String;", "count(I)I", SECRET),
      first.keys,
    )
    assertTrue("its own access flags", first.getValue(SECRET) and Opcodes.ACC_PRIVATE != 0)
    val selected = selector.select(wide, owner, NAME, resolvedOn(table, CoGreeter::class.java, NAME))
    assertTrue("name() is overridden in the compiled class: $selected", selected is CompiledOverrideSelector.Selection.Compiled)
    assertSame("a later method is answered from the same read", first, selector.declaredAccessForTest(wide))
  }

  // ── the kill switch ─────────────────────────────────────────────────────────────────────────

  @Test
  fun `the kill switch restores the declared owner's method`() {
    val greeter = object : CoGreeter() {
      override fun name() = "test"
    }
    val saved = CompiledOverrideSelector.enabled
    try {
      CompiledOverrideSelector.enabled = false
      assertEquals("base$INTERPRETED", call(CoGreeter::class.java, GREET, greeter, CoGreeter::class.java))
      assertEquals("base$INTERPRETED", call(CoBase::class.java, GREET, CoLeaf(), *BASE_AND_LEAVES))
      // Set explicitly rather than trusting the ambient default.
      CompiledOverrideSelector.enabled = true
      assertEquals("test", call(CoGreeter::class.java, GREET, greeter, CoGreeter::class.java))
    } finally {
      CompiledOverrideSelector.enabled = saved
    }
  }

  /** What a user types into `adb shell setprop`; a typo would make the switch silently do nothing. */
  @Test
  fun `the kill switch property names and parsing are exactly what we tell users to type`() {
    assertEquals("debug.hotswan.compiledOverrides", CompiledOverrideSelector.SYSTEM_PROPERTY)
    assertEquals("hotswan.compiledOverrides", CompiledOverrideSelector.JVM_PROPERTY)
    // The Android property-name limit before API 26.
    assertTrue(CompiledOverrideSelector.SYSTEM_PROPERTY.length <= 31)
    // Read first: the constants above are inlined, so this initializes the class while the property
    // is still unset. Initializing it under "false" below would switch the route off for every later
    // test in this JVM.
    val savedEnabled = CompiledOverrideSelector.enabled
    val saved = System.getProperty(CompiledOverrideSelector.JVM_PROPERTY)
    try {
      for (off in listOf("false", "FALSE", "0", "off", "no")) {
        System.setProperty(CompiledOverrideSelector.JVM_PROPERTY, off)
        assertEquals("'$off' must turn the route off", false, CompiledOverrideSelector.readFlagForTest())
      }
      for (on in listOf("true", "", "  ", "1", "anything")) {
        System.setProperty(CompiledOverrideSelector.JVM_PROPERTY, on)
        assertEquals("'$on' must leave the route on", true, CompiledOverrideSelector.readFlagForTest())
      }
      System.clearProperty(CompiledOverrideSelector.JVM_PROPERTY)
      assertEquals("unset must default on", true, CompiledOverrideSelector.readFlagForTest())
    } finally {
      CompiledOverrideSelector.enabled = savedEnabled
      if (saved == null) {
        System.clearProperty(CompiledOverrideSelector.JVM_PROPERTY)
      } else {
        System.setProperty(CompiledOverrideSelector.JVM_PROPERTY, saved)
      }
    }
  }

  // ── harness ─────────────────────────────────────────────────────────────────────────────────

  private fun internalName(c: Class<*>): String = c.name.replace('.', '/')

  /** [c]'s own bytes from the test classpath, every string constant tagged [INTERPRETED]. */
  private fun interpretedBytes(c: Class<*>): ByteArray {
    val path = internalName(c) + ".class"
    val bytes = checkNotNull(c.classLoader.getResourceAsStream(path)) { "fixture not on the test classpath: $path" }
      .use { it.readBytes() }
    val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    for (m in node.methods) {
      for (insn in m.instructions) {
        if (insn is LdcInsnNode && insn.cst is String) insn.cst = "${insn.cst}$INTERPRETED"
      }
    }
    return ClassWriter(0).also { node.accept(it) }.toByteArray()
  }

  /** An instance method `()String` with [body] (receiver in slot 0). */
  private fun method(access: Int, name: String, body: InsnList.() -> Unit): MethodNode =
    MethodNode(Opcodes.ASM9, access, name, "()Ljava/lang/String;", null, null).apply {
      maxStack = 1
      maxLocals = 1
      instructions = InsnList().apply(body)
      tryCatchBlocks = mutableListOf()
    }

  /** Every [HotLog] line written while [block] runs. */
  private fun captureLog(block: () -> Unit): List<String> {
    val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
    val saved = HotLog.sink
    HotLog.sink = HotLog.Sink { level, tag, msg, _ -> lines += "$level/$tag: $msg" }
    try {
      block()
    } finally {
      HotLog.sink = saved
    }
    return lines.toList()
  }

  /**
   * The bytes of a compiled [CoGreeter] subclass named [name] whose `name()` returns [nameResult];
   * [extra] adds members.
   */
  private fun greeterSubclass(name: String, nameResult: String, extra: ClassWriter.() -> Unit = {}): ByteArray {
    val greeterName = internalName(CoGreeter::class.java)
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, greeterName, null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, greeterName, "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PROTECTED, "name", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      visitLdcInsn(nameResult)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.extra()
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * Interprets `CoGreeter.greet()` on an instance of a compiled subclass that a fresh [OneClassLoader]
   * defines, so the call goes through the selector. Runs in its own frame, so no local of the caller
   * keeps the class alive, and hands back only a weak reference. [alsoInto] keeps the class strongly.
   */
  private fun greetThrowawayDetached(
    table: ClassTable,
    interpreter: StackInterpreter,
    alsoInto: MutableMap<Class<*>, Any>? = null,
  ): WeakReference<Class<*>> {
    val name = "com/skydoves/compose/hotswan/interpreter/runtime/CoThrowawayGreeter"
    val loader = OneClassLoader(javaClass.classLoader!!, name.replace('/', '.'), greeterSubclass(name, "throwaway"))
    val receiver = loader.defined.getDeclaredConstructor().newInstance()
    val ic = checkNotNull(table.findInterpretedClass(internalName(CoGreeter::class.java)))
    val greet = checkNotNull(ic.findDeclaredMethod(GREET))
    // Untagged: the compiled override ran, which only the selector reaches.
    assertEquals("throwaway", interpreter.interpret(ic, greet, arrayOf(receiver)))
    alsoInto?.put(loader.defined, Unit)
    return WeakReference(loader.defined)
  }

  /** The interpreter's own selector, the one its calls fill. */
  private fun selectorOf(interpreter: StackInterpreter): CompiledOverrideSelector =
    StackInterpreter::class.java.getDeclaredField("compiledOverrides").apply { isAccessible = true }.get(interpreter)
      as CompiledOverrideSelector

  /** Bounded poll: true once [ref] is cleared, false after [AWAIT_MS] of `System.gc()`. */
  private fun awaitCollected(ref: WeakReference<*>): Boolean {
    val deadline = System.nanoTime() + AWAIT_MS * 1_000_000L
    while (System.nanoTime() < deadline) {
      if (ref.get() == null) return true
      System.gc()
      Thread.sleep(10L)
    }
    return ref.get() == null
  }

  /** What [owner]'s interpreted class declares as [nameAndDesc], as the interpreter resolves it. */
  private fun resolvedOn(table: ClassTable, owner: Class<*>, nameAndDesc: String): Pair<InterpretedClass, MethodNode> {
    val ic = checkNotNull(table.findInterpretedClass(internalName(owner)))
    return ic to checkNotNull(ic.findDeclaredMethod(nameAndDesc))
  }

  private fun tableOf(vararg interpreted: Class<*>): ClassTable =
    ClassTable().apply { interpreted.forEach { installNewFromBytecode(interpretedBytes(it)) } }

  /** Interprets [owner]'s [nameAndDesc] on [receiver] with only [interpreted] in the class table. */
  private fun call(owner: Class<*>, nameAndDesc: String, receiver: Any, vararg interpreted: Class<*>): Any? =
    call(tableOf(*interpreted), owner, nameAndDesc, receiver)

  private fun call(table: ClassTable, owner: Class<*>, nameAndDesc: String, receiver: Any, vararg args: Any?): Any? {
    val ic = checkNotNull(table.findInterpretedClass(internalName(owner))) { "${owner.name} is not interpreted" }
    val method = checkNotNull(ic.findDeclaredMethod(nameAndDesc)) { "${owner.name}.$nameAndDesc not found" }
    return StackInterpreter(table, ReflectionArtBridge(javaClass.classLoader!!)).interpret(ic, method, arrayOf(receiver, *args))
  }

  private companion object {
    const val INTERPRETED = " (interpreted)"
    const val GREET = "greet()Ljava/lang/String;"
    const val NAME = "name()Ljava/lang/String;"
    const val SECRET = "secret()Ljava/lang/String;"
    const val DESCRIBE = "describe()Ljava/lang/String;"
    const val CALL = "call()Ljava/lang/String;"
    const val LOAD = "load(Ljava/lang/String;)Ljava/lang/String;"

    /** Upper bound of [awaitCollected], which returns as soon as the class is gone. */
    const val AWAIT_MS = 2_000L
    val BASE_AND_LEAVES = arrayOf(CoBase::class.java, CoLeaf::class.java, CoLeafOverride::class.java)
  }
}
