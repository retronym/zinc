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

package xsbti.compile;

import java.util.List;
import java.util.function.Supplier;

import xsbti.VirtualFile;

/** The build tool's say over what a compiler reuses between runs and where its files come from.
 *
 *  A compiler holds JARs open, indexes them, and loads macros and plugins into class loaders. How
 *  long those live and which compilers share them is for the build tool to decide: it knows when a
 *  build ends, which files it is about to overwrite, and the hash of every input. It may also hold
 *  class path entries that are not files on disk.
 *
 *  A bridge that implements `CompilerInterface3` is given one of these, and adapts it to what its
 *  compiler offers. The values are internal to one version of the compiler: an implementation
 *  stores and closes them but must not otherwise use them. Keys from different compilers never
 *  compare equal, so one instance can serve several compiler versions.
 *
 *  Implementations must be thread-safe.
 */
public interface CompilerResources {
  /** A value of the given kind for `key`, derived from the files `inputs`.
   *
   *  Returns a value created earlier for an equal kind, key and inputs if the implementation still
   *  holds one and considers it valid for the current content of `inputs`. Otherwise it calls `create`.
   *
   *  A value must not be closed while a lease on it is open.
   *
   *  @param kind   Names what the value is, such as "classpath-jar" or "macro-class-loader".
   *  @param key    Distinguishes values of one kind derived from the same inputs. Has value equality.
   *  @param inputs The files that the value is derived from, in an order that is part of its identity.
   *  @param create Creates the value.
   */
  <V extends AutoCloseable> Lease<V> acquire(String kind, Object key, List<VirtualFile> inputs, Supplier<V> create);

  /** Whether a class path entry may be part of a class loader that is shared between compilers. */
  boolean isStable(VirtualFile classpathEntry);

  /** The file behind a class path entry given in the compiler's options, or `null` if the compiler
   *  is to look on disk.
   */
  VirtualFile resolve(String path);

  /** The directory of JAR indexes, or `null` if compilers are not to read JARs through them.
   *
   *  An index is a file per JAR that holds its package tree and where each of its files is, so that the central
   *  directory of a JAR is read once per machine and not once per JVM or per javac file manager. The build tool
   *  owns the directory: scalac and javac both read and write it.
   */
  default java.nio.file.Path jarIndexDirectory() { return null; }

  /** Whether the indexes of `jarIndexDirectory` are kept in one file, which a compiler maps once, and not in a
   *  file per JAR. For a class path of many JARs.
   */
  default boolean jarIndexPack() { return false; }

  /** One compiler's hold on a value. */
  interface Lease<V> extends AutoCloseable {
    V value();

    /** Ends this hold. Does not close the value, which the implementation does when it sees fit. Idempotent. */
    @Override void close();
  }
}
