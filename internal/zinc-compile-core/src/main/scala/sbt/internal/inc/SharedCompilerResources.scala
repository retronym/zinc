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

package sbt
package internal
package inc

import java.nio.file.{ FileSystem, Files, NoSuchFileException, Path }
import java.nio.file.attribute.BasicFileAttributes
import java.util.{ Timer, TimerTask }
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

import scala.collection.JavaConverters._
import scala.collection.mutable
import scala.util.{ Success, Try }
import scala.util.control.NonFatal

import xsbti.{ PathBasedFile, VirtualFile }
import xsbti.compile.CompilerResources
import xsbti.compile.CompilerResources.Lease

/**
 * Shares what compilers lease between every compiler in the JVM, whatever its Scala version, and
 * closes a value once no compiler leases it.
 *
 * @param deferCloseMillis How long a value that is no longer leased stays available for reuse.
 *                         Zero closes it at once. A negative value keeps it until `releaseUnused`,
 *                         `invalidate` or `close` is called.
 * @param jarIndexDirectory Where the indexes of JARs are kept, if scalac and javac are to read JARs
 *                          through them. Give the same resources to `JavaCompiler.local`.
 * @param jarIndexPack Whether those indexes are kept in one file and not in a file per JAR.
 * @param javacZipFileSystems Whether javac reads class path JARs through zip file systems leased here,
 *                            and not through ones it opens for each compilation.
 */
final class SharedCompilerResources(
    deferCloseMillis: Long,
    val jarIndexDirectory: Option[Path] = None,
    val jarIndexPack: Boolean = false,
    val javacZipFileSystems: Boolean = false
) extends java.io.Closeable {
  import SharedCompilerResources._

  /** The one file of indexes, as javac's file managers read it. scalac maps the same file for itself. */
  private[inc] lazy val javacJarIndexPack: Option[javac.JarIndexPack] =
    if (jarIndexPack) jarIndexDirectory.map(javac.JarIndexPack.open(_)) else None

  /** The open zip file system of a JAR, shared by every compiler that leases it for this `releaseVersion`:
   *  javac here, and scalac through its bridge, under the same kind and key (`CacheManager.ZipFileSystem`).
   */
  private[inc] def zipFileSystem(jar: Path, release: String): Lease[FileSystem] =
    acquire[FileSystem](
      "zipfs",
      release,
      List(new PlainVirtualFile(jar)),
      () => openZipFileSystem(jar, release)
    )

  private case class Key(kind: String, key: Object, inputs: List[String])
  private final class Entry(
      val key: Key,
      val versions: List[Object],
      val paths: List[Path],
      val ids: List[String],
      create: Supplier[? <: AutoCloseable]
  ) {
    var leases = 0
    var deferredClose: TimerTask = null

    // Created on first use under the monitor of the entry, so that compilers creating different
    // values do not wait for each other.
    private[this] var created: Try[AutoCloseable] = null
    def value: AutoCloseable = synchronized {
      if (created == null) created = Try(create.get())
      created.get
    }
    def closeValue(): Unit = synchronized {
      created match {
        case Success(v) =>
          try v.close()
          catch { case NonFatal(_) => }
        case _ =>
      }
    }
  }

  // All other state, including that of the entries, is guarded by the monitor of `entries`.
  private val entries = mutable.Map.empty[Key, Entry]

  /** The resources for one compiler run, whose class path is `classpath`. */
  def forRun(classpath: Seq[VirtualFile], toPath: VirtualFile => Path): CompilerResources =
    new CompilerResources {
      private val byPath: Map[String, VirtualFile] =
        classpath.iterator.map(file => toPath(file).toString -> file).toMap

      def acquire[V <: AutoCloseable](
          kind: String,
          key: Object,
          inputs: java.util.List[VirtualFile],
          create: Supplier[V]
      ): Lease[V] = SharedCompilerResources.this.acquire(kind, key, inputs.asScala.toList, create)

      def isStable(entry: VirtualFile): Boolean = {
        val id = entry.id
        (id.endsWith(".jar") || id.endsWith(".zip")) && (entry match {
          case file: PathBasedFile => Files.isRegularFile(file.toPath)
          case _                   => true
        })
      }

      def resolve(path: String): VirtualFile = byPath.getOrElse(path, null)

      override def jarIndexDirectory(): Path = SharedCompilerResources.this.jarIndexDirectory.orNull
      override def jarIndexPack(): Boolean = SharedCompilerResources.this.jarIndexPack
    }

  private def acquire[V <: AutoCloseable](
      kind: String,
      key: Object,
      inputs: List[VirtualFile],
      create: Supplier[V]
  ): Lease[V] = {
    val entry = entries.synchronized {
      val k = Key(kind, key, inputs.map(name))
      val versions = inputs.map(version)
      val entry = entries.get(k) match {
        case Some(e) if e.versions == versions => e
        case stale =>
          stale.foreach(retire)
          val paths = inputs.collect { case onDisk: PathBasedFile => onDisk.toPath }
          val e = new Entry(k, versions, paths, inputs.map(_.id), create)
          entries(k) = e
          e
      }
      entry.leases += 1
      cancelDeferredClose(entry)
      entry
    }
    val lease = new EntryLease[V](entry)
    var created = false
    try {
      entry.value
      created = true
    } finally {
      if (!created) {
        // Not to be handed to the next compiler, which gets to try again.
        entries.synchronized(if (isCurrent(entry)) entries.remove(entry.key))
        lease.close()
      }
    }
    lease
  }

  /** Stops sharing every value derived from the file with this id, and closes those that are not leased.
   *  To be called before overwriting or deleting the file.
   */
  def invalidate(id: String): Unit = entries.synchronized {
    entries.values.filter(_.ids.contains(id)).toList.foreach(retire)
  }

  /** As `invalidate(id)`, for the file at this path. */
  def invalidate(path: Path): Unit = entries.synchronized {
    entries.values.filter(_.paths.contains(path)).toList.foreach(retire)
  }

  /** Closes every value that is not leased. */
  def releaseUnused(): Unit = entries.synchronized {
    // Closing a value ends the leases that it holds, as scalac's class path entry does that of its file system.
    def unused = entries.values.filter(_.leases == 0).toList
    var closing = unused
    while (closing.nonEmpty) {
      closing.foreach(retire)
      closing = unused
    }
  }

  /** Stops sharing every value. Those still leased are closed when their last lease ends. */
  def close(): Unit = entries.synchronized {
    entries.values.toList.foreach(retire)
  }

  /** The number of values available for sharing. */
  def size: Int = entries.synchronized(entries.size)

  /** The kind, input file ids and number of leases of each value available for sharing. */
  def contents: Seq[(String, List[String], Int)] = entries.synchronized {
    entries.values.map(e => (e.key.kind, e.ids, e.leases)).toList
  }

  private final class EntryLease[V](entry: Entry) extends Lease[V] {
    private[this] val ended = new AtomicBoolean(false)
    def value(): V = entry.value.asInstanceOf[V]
    def close(): Unit = if (ended.compareAndSet(false, true)) entries.synchronized {
      entry.leases -= 1
      if (entry.leases == 0) {
        if (!isCurrent(entry) || deferCloseMillis == 0) retire(entry)
        else if (deferCloseMillis > 0) deferClose(entry)
      }
    }
  }

  private def isCurrent(entry: Entry): Boolean = entries.get(entry.key).exists(_ eq entry)

  private def retire(entry: Entry): Unit = {
    cancelDeferredClose(entry)
    if (isCurrent(entry)) entries.remove(entry.key)
    if (entry.leases == 0) entry.closeValue()
  }

  private def deferClose(entry: Entry): Unit = {
    val task: TimerTask = new TimerTask {
      override def run(): Unit = entries.synchronized {
        if (entry.deferredClose eq this) retire(entry)
      }
    }
    entry.deferredClose = task
    timer.schedule(task, deferCloseMillis)
  }

  private def cancelDeferredClose(entry: Entry): Unit =
    if (entry.deferredClose != null) {
      entry.deferredClose.cancel()
      entry.deferredClose = null
    }
}

object SharedCompilerResources {
  private lazy val timer = new Timer("zinc-compiler-resources-close", true)

  /** Used by every `AnalyzingCompiler` in the JVM. */
  val global: SharedCompilerResources =
    new SharedCompilerResources(
      java.lang.Long.getLong("zinc.compiler.resources.defer.close.ms", 1000L),
      Option(System.getProperty("zinc.jarindex")).filter(_.nonEmpty).map(
        java.nio.file.Paths.get(_)
      ),
      java.lang.Boolean.getBoolean("zinc.jarindex.pack"),
      java.lang.Boolean.getBoolean("zinc.javac.zipfs")
    )

  private lazy val zipProvider = java.nio.file.spi.FileSystemProvider.installedProviders().asScala
    .find(_.getScheme == "jar").get

  private def openZipFileSystem(jar: Path, release: String): FileSystem = {
    // As scalac opens it (retronym/scala#806), since whichever compiler asks first opens it for both.
    val env = new java.util.HashMap[String, Any]
    env.put("releaseVersion", release)
    env.put("zipinfo-time", "false")
    zipProvider.newFileSystem(jar, env)
  }

  // A file on disk is the same input whatever id a compiler knows it by: scalac leases with the id that the build
  // tool gave the class path entry, javac with the path of its class path option.
  private def name(file: VirtualFile): String = file match {
    case onDisk: PathBasedFile => onDisk.toPath.toAbsolutePath.normalize.toString
    case _                     => file.id
  }

  private case class Attributes(lastModified: Object, size: Long, fileKey: Object)

  // A file on disk is versioned by its attributes, which are cheap to read. Anything else by its content hash.
  private def version(file: VirtualFile): Object = file match {
    case onDisk: PathBasedFile =>
      try {
        val attrs = Files.readAttributes(onDisk.toPath, classOf[BasicFileAttributes])
        Attributes(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey())
      } catch {
        // Equal to no other version, so that a value created from a missing file is never reused.
        case _: NoSuchFileException => new Object
      }
    case _ => java.lang.Long.valueOf(file.contentHash())
  }
}
