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

import java.io.{ ByteArrayInputStream, File, InputStream }
import java.net.URLClassLoader
import java.nio.file.{ Files, Path, Paths }
import java.util.Optional
import java.util.jar.{ JarEntry, JarOutputStream }

import scala.collection.JavaConverters._
import scala.sys.process._

import sbt.internal.util.ConsoleLogger
import xsbti.{ BasicVirtualFileRef, Logger, TestCallback, VirtualFile }
import xsbti.compile.{ CompilerBridgeProvider, DependencyChanges, ScalaInstance => XScalaInstance }

/**
 * A manual integration test: compilers of two Scala versions, each built from a branch whose bridge
 * implements `CompilerInterface3`, run by `AnalyzingCompiler` against one `SharedCompilerResources`.
 *
 * Arguments: a scratch directory, then one or more compilers as `name=library:compiler:bridge`, where
 * each of the three is a class path whose entries are separated by commas. The first compiler builds
 * the library JAR that all of them then compile against.
 */
object SharedResourcesAcrossCompilers {
  private final case class Compiler(
      name: String,
      library: Seq[Path],
      compiler: Seq[Path],
      bridge: Path
  )

  private final class InMemory(id: String, content: Array[Byte]) extends BasicVirtualFileRef(id)
      with VirtualFile {
    def contentHash: Long = java.util.Arrays.hashCode(content).toLong
    def input: InputStream = new ByteArrayInputStream(content)
  }

  private val log: Logger = ConsoleLogger()

  // What a compiler sees besides itself: the JDK, and the interfaces it shares with Zinc.
  private val interfaces: ClassLoader =
    new ClassLoader(ClassLoader.getSystemClassLoader.getParent) {
      override def loadClass(name: String, resolve: Boolean): Class[?] =
        if (name.startsWith("xsbti.")) getClass.getClassLoader.loadClass(name)
        else super.loadClass(name, resolve)
    }

  private val noChanges: DependencyChanges = new DependencyChanges {
    def isEmpty = true
    def modifiedBinaries = Array.empty
    def modifiedLibraries = Array.empty
    def modifiedClasses = Array.empty
  }

  private def analyzingCompiler(c: Compiler, shared: SharedCompilerResources): AnalyzingCompiler = {
    def loader(paths: Seq[Path]) = new URLClassLoader(paths.map(_.toUri.toURL).toArray, interfaces)
    val all = c.library ++ c.compiler
    val instance = new ScalaInstance(
      c.name,
      loader(all),
      loader(all),
      loader(c.library),
      c.library.map(_.toFile).toArray,
      all.map(_.toFile).toArray,
      all.map(_.toFile).toArray,
      None
    )
    val provider = new CompilerBridgeProvider {
      def fetchCompiledBridge(scalaInstance: XScalaInstance, logger: Logger): File = c.bridge.toFile
      def fetchScalaInstance(scalaVersion: String, logger: Logger): XScalaInstance = instance
    }
    new AnalyzingCompiler(
      instance,
      provider,
      xsbti.compile.ClasspathOptionsUtil.manual,
      _ => (),
      None
    )
      .withResources(shared)
  }

  private def compile(
      scalac: AnalyzingCompiler,
      c: Compiler,
      out: Path,
      name: String,
      source: String,
      classpath: Seq[VirtualFile]
  ): Unit = {
    Files.createDirectories(out)
    val cp = c.library.map(PlainVirtualFile(_): VirtualFile) ++ classpath
    scalac.compile(
      Array[VirtualFile](StringVirtualFile(s"$name.scala", source)),
      cp.toArray,
      PlainVirtualFileConverter.converter,
      noChanges,
      Array.empty[String],
      CompileOutput(out),
      new TestCallback,
      new LoggedReporter(10, log),
      Optional.empty[xsbti.compile.CompileProgress],
      log
    )
  }

  private def jar(classes: Path, target: Path): Path = {
    val out = new JarOutputStream(Files.newOutputStream(target))
    try
      for (file <- Files.walk(classes).iterator.asScala if Files.isRegularFile(file)) {
        out.putNextEntry(new JarEntry(classes.relativize(file).iterator.asScala.mkString("/")))
        out.write(Files.readAllBytes(file))
      }
    finally out.close()
    target
  }

  private def openHandles(file: Path): Int =
    Seq(
      "lsof",
      "-p",
      java.lang.management.ManagementFactory.getRuntimeMXBean.getName.takeWhile(_ != '@')
    ).!!.linesIterator.count(_.endsWith(file.toString))

  private def report(what: String, shared: SharedCompilerResources, library: Path): Unit = {
    println(
      s"\n== $what: ${openHandles(library)} open handle(s) on ${library.getFileName}, ${shared.size} shared value(s)"
    )
    for ((kind, inputs, leases) <- shared.contents.sortBy(e => (e._1, e._2.mkString)))
      println(
        f"   $kind%-20s leases=$leases  ${inputs.map(i => i.substring(i.lastIndexOf('/') + 1)).mkString(", ")}"
      )
  }

  def main(args: Array[String]): Unit = {
    val dir = Files.createDirectories(Paths.get(args.head))
    def paths(s: String) = s.split(',').toSeq.filter(_.nonEmpty).map(Paths.get(_))
    val compilers = args.tail.toSeq.map { arg =>
      val Array(name, rest) = arg.split("=", 2)
      val Array(library, compiler, bridge) = rest.split(":")
      Compiler(name, paths(library), paths(compiler), paths(bridge).head)
    }
    // Kept until this tool says otherwise.
    val shared = new SharedCompilerResources(-1, javacZipFileSystems = true)
    val scalacs = compilers.map(c => c -> analyzingCompiler(c, shared))

    val (first, firstScalac) = scalacs.head
    compile(
      firstScalac,
      first,
      dir.resolve("lib-classes"),
      "Lib",
      "package lib\nobject Lib { def answer: Int = 42 }",
      Nil
    )
    val library = jar(dir.resolve("lib-classes"), dir.resolve("lib.jar"))
    val libraryFile: VirtualFile = PlainVirtualFile(library)
    shared.releaseUnused()
    report("before", shared, library)

    val use = "object Use { val x: Int = lib.Lib.answer }"
    for (round <- 1 to 2; (c, scalac) <- scalacs)
      compile(scalac, c, dir.resolve(s"out-${c.name}-$round"), "Use", use, Seq(libraryFile))
    report("after two compiles by each compiler", shared, library)

    // javac reads the JAR through the file system that the compilers above lease, if they lease one.
    val javaSource =
      Files.write(
        dir.resolve("UseJ.java"),
        "public class UseJ { int x = lib.Lib.answer(); }".getBytes
      )
    val javacOk = javac.JavaCompiler.local(shared).get.run(
      Array[VirtualFile](PlainVirtualFile(javaSource)),
      Array("-classpath", (first.library :+ library).mkString(File.pathSeparator)),
      CompileOutput(Files.createDirectories(dir.resolve("out-javac"))),
      xsbti.compile.IncToolOptionsUtil.defaultIncToolOptions(),
      new LoggedReporter(10, log),
      log
    )
    report(s"after a javac compile (ok=$javacOk)", shared, library)
    val fileSystems = shared.contents.count { case (kind, inputs, _) =>
      kind == "zipfs" && inputs.exists(_.endsWith("lib.jar"))
    }
    println(s"   zip file systems of lib.jar: $fileSystems")

    val inMemory =
      new InMemory(dir.resolve("not-on-disk.jar").toString, Files.readAllBytes(library))
    for ((c, scalac) <- scalacs)
      compile(scalac, c, dir.resolve(s"out-${c.name}-memory"), "Use", use, Seq(inMemory))
    report("after a compile by each against the same JAR held in memory", shared, library)

    shared.invalidate(libraryFile.id)
    report("after invalidating the JAR on disk", shared, library)

    shared.releaseUnused()
    report("after releasing what is unused", shared, library)
    shared.close()
  }
}
