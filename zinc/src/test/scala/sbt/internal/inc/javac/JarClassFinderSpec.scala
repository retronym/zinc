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

package sbt.internal.inc.javac

import sbt.io.IO
import sbt.io.IO.{ withTemporaryDirectory => withTmpDir }
import sbt.internal.inc.UnitSpec

class JarClassFinderSpec extends UnitSpec {
  "JarClassFinder" should "list the class files of a JAR" in withTmpDir { dir =>
    val classes = List("A.class", "p/B.class", "p/B$C.class")
    val files = (classes :+ "p/notes.txt").map { name =>
      val file = new java.io.File(dir, s"in/$name")
      IO.write(file, name)
      file -> name
    }
    val jar = new java.io.File(dir, "out.jar")
    IO.jar(files, jar, new java.util.jar.Manifest, None)

    val found = new JarClassFinder(jar.toPath).classes.pathsAndClose().map(_.toString)
    assert(found.sorted == classes.map("/" + _).sorted)
  }

  it should "list nothing for a JAR that does not exist" in withTmpDir { dir =>
    assert(new JarClassFinder(dir.toPath.resolve("absent.jar")).classes.pathsAndClose().isEmpty)
  }
}
