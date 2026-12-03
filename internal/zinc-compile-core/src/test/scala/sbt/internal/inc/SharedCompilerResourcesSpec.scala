/*
 * Zinc - The incremental compiler for Scala.
 * Copyright Scala Center, Lightbend, and Mark Harrah
 *
 * Licensed under Apache License 2.0
 * SPDX-License-Identifier: Apache-2.0
 *
 * See the NOTICE file distributed with this work for
 * additional information regarding copyright ownership.
 */

package sbt.internal.inc

import java.nio.file.{ Files, Path, Paths }
import java.util.Collections

import org.scalatest.flatspec.AnyFlatSpec
import xsbti.VirtualFile
import xsbti.compile.CompilerResources

class SharedCompilerResourcesSpec extends AnyFlatSpec {
  private final class Value extends AutoCloseable {
    var closed = false
    def close(): Unit = closed = true
  }

  private def toPath(file: VirtualFile): Path = file match {
    case onDisk: xsbti.PathBasedFile => onDisk.toPath
    case other                       => Paths.get(other.id)
  }

  private def run(shared: SharedCompilerResources, classpath: VirtualFile*): CompilerResources =
    shared.forRun(classpath, toPath)

  private def lease(resources: CompilerResources, input: VirtualFile, key: String = "k") =
    resources.acquire[Value]("kind", key, Collections.singletonList(input), () => new Value)

  private def withJar[A](f: VirtualFile => A): A = {
    val jar = Files.createTempFile("shared-resources", ".jar")
    try f(PlainVirtualFile(jar))
    finally Files.delete(jar)
  }

  "A value" should "be shared by runs and kept until released when closing is not timed" in withJar {
    jar =>
      val shared = new SharedCompilerResources(-1)
      val first = lease(run(shared, jar), jar)
      val second = lease(run(shared, jar), jar)
      assert(first.value eq second.value)
      first.close()
      second.close()
      assert(!first.value.closed)

      val third = lease(run(shared, jar), jar)
      assert(third.value eq first.value)
      shared.releaseUnused()
      assert(!third.value.closed, "a leased value is not released")
      third.close()
      shared.releaseUnused()
      assert(third.value.closed)
      assert(shared.size == 0)
  }

  it should "be closed with its last lease when closing is immediate" in withJar { jar =>
    val shared = new SharedCompilerResources(0)
    val first = lease(run(shared, jar), jar)
    val second = lease(run(shared, jar), jar)
    first.close()
    first.close()
    assert(!first.value.closed)
    second.close()
    assert(first.value.closed)
  }

  it should "not be shared between keys" in withJar { jar =>
    val shared = new SharedCompilerResources(-1)
    val resources = run(shared, jar)
    assert(lease(resources, jar, "a").value ne lease(resources, jar, "b").value)
  }

  it should "be replaced when its input file changes" in withJar { jar =>
    val shared = new SharedCompilerResources(-1)
    val first = lease(run(shared, jar), jar)
    Files.write(toPath(jar), Array[Byte](1, 2, 3))
    val second = lease(run(shared, jar), jar)
    assert(first.value ne second.value)
    assert(!first.value.closed, "the stale value stays open for the run that leases it")
    first.close()
    assert(first.value.closed)
  }

  it should "be replaced when an in-memory input changes" in {
    val shared = new SharedCompilerResources(-1)
    val before = StringVirtualFile("mem/a.jar", "one")
    val after = StringVirtualFile("mem/a.jar", "two")
    val first = lease(run(shared, before), before)
    assert(lease(run(shared, before), before).value eq first.value)
    assert(lease(run(shared, after), after).value ne first.value)
  }

  it should "stop being shared once its file is invalidated by path" in withJar { jar =>
    val shared = new SharedCompilerResources(-1)
    val first = lease(run(shared, jar), jar)
    first.close()
    shared.invalidate(toPath(jar))
    assert(first.value.closed)
    assert(shared.size == 0)
  }

  it should "stop being shared once invalidated" in withJar { jar =>
    val shared = new SharedCompilerResources(-1)
    val first = lease(run(shared, jar), jar)
    shared.invalidate(jar.id)
    assert(!first.value.closed)
    assert(lease(run(shared, jar), jar).value ne first.value)
    first.close()
    assert(first.value.closed)
  }

  "A failed creation" should "not be handed to the next run" in withJar { jar =>
    val shared = new SharedCompilerResources(-1)
    val resources = run(shared, jar)
    intercept[IllegalStateException] {
      resources.acquire[Value](
        "kind",
        "k",
        Collections.singletonList(jar),
        () => throw new IllegalStateException
      )
    }
    assert(shared.size == 0)
    assert(lease(resources, jar).value != null)
  }

  "A run" should "resolve the paths of its class path to the tool's files" in withJar { jar =>
    val inMemory = StringVirtualFile("/mem/b.jar", "")
    val resources = run(new SharedCompilerResources(-1), jar, inMemory)
    assert(resources.resolve(toPath(jar).toString) eq jar)
    assert(resources.resolve("/mem/b.jar") eq inMemory)
    assert(resources.resolve("/elsewhere.jar") == null)
    assert(resources.isStable(jar))
    assert(resources.isStable(inMemory))
    assert(!resources.isStable(PlainVirtualFile(toPath(jar).getParent)))
  }
}
