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

package sbt.internal.inc.javac;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Function;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import xsbti.compile.CompilerResources.Lease;

/** javac's file manager, reading the JARs of the class path through zip file systems that the build tool's
 *  resources keep open and share between compilations.
 *
 *  javac's own file manager opens every class path JAR for each compilation. Here the class path it is given is
 *  the root directory of each JAR's file system, which it lists and reads as it does a directory, and which it
 *  does not close. Needs the `setLocationFromPaths` of Java 9.
 */
public final class SharedZipFsFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
  private final List<Path> roots = new ArrayList<>();
  private final List<Lease<FileSystem>> leases = new ArrayList<>();
  private ClassLoader loader;

  /** Whether javac's file manager takes a class path of paths that are not files. */
  public static boolean isSupported() { return SET_LOCATION != null; }

  private static final java.lang.reflect.Method SET_LOCATION = setLocationFromPaths();
  private static java.lang.reflect.Method setLocationFromPaths() {
    try { return StandardJavaFileManager.class.getMethod("setLocationFromPaths", javax.tools.JavaFileManager.Location.class, Collection.class); }
    catch (NoSuchMethodException e) { return null; }
  }

  /** @param entries the class path
   *  @param lease   the open zip file system of a JAR, to be released when this file manager is closed
   */
  public SharedZipFsFileManager(StandardJavaFileManager delegate, List<Path> entries, Function<Path, Lease<FileSystem>> lease) throws IOException {
    super(delegate);
    boolean done = false;
    try {
      Set<Path> seen = new HashSet<>();
      for (Path entry : entries) add(entry, lease, seen);
      try { SET_LOCATION.invoke(delegate, StandardLocation.CLASS_PATH, roots); }
      catch (ReflectiveOperationException e) { throw new IOException(e); }
      done = true;
    } finally {
      if (!done) release();
    }
  }

  /** Adds an entry of the class path and, after it, the entries that its manifest lists, as javac does. An entry
   *  is added once, where it is first met.
   */
  private void add(Path entry, Function<Path, Lease<FileSystem>> lease, Set<Path> seen) throws IOException {
    if (!seen.add(entry.toAbsolutePath().normalize())) return;
    BasicFileAttributes attrs;
    try { attrs = Files.readAttributes(entry, BasicFileAttributes.class); } catch (IOException e) { return; }
    if (attrs.isDirectory()) { roots.add(entry); return; }
    Lease<FileSystem> leased = lease.apply(entry);
    leases.add(leased);
    FileSystem fs = leased.value();
    roots.add(fs.getPath("/"));
    Path manifest = fs.getPath("/META-INF/MANIFEST.MF");
    if (Files.exists(manifest)) {
      String listed;
      try (InputStream in = Files.newInputStream(manifest)) {
        listed = new java.util.jar.Manifest(in).getMainAttributes().getValue(java.util.jar.Attributes.Name.CLASS_PATH);
      }
      if (listed != null)
        for (String element : listed.trim().split("\\s+")) {
          Path next = resolve(entry, element);
          if (next != null) add(next, lease, seen);
        }
    }
  }

  private static Path resolve(Path jar, String element) {
    if (element.isEmpty()) return null;
    try {
      URI uri = new URI(element);
      if (uri.isAbsolute()) return "file".equals(uri.getScheme()) ? Paths.get(uri) : null;
      Path parent = jar.toAbsolutePath().getParent();
      return parent.resolve(uri.getPath());
    } catch (Exception e) { return null; }
  }

  /** Plugins and annotation processors are loaded from the class path. javac's file manager makes its class
   *  loader from the class path as files, which the root of a zip file system is not.
   */
  @Override public ClassLoader getClassLoader(Location location) {
    if (location != StandardLocation.CLASS_PATH) return super.getClassLoader(location);
    synchronized (this) {
      if (loader == null) {
        ClassLoader javac = fileManager.getClass().getClassLoader();
        loader = new RootsClassLoader(roots, javac != null ? javac : ClassLoader.getSystemClassLoader());
      }
      return loader;
    }
  }

  @Override public void close() throws IOException {
    try { super.close(); } finally { release(); }
  }

  private void release() {
    for (Lease<FileSystem> lease : leases) lease.close();
    leases.clear();
  }

  /** Loads from directories of any file system, in order. */
  static final class RootsClassLoader extends java.security.SecureClassLoader {
    private final List<Path> roots;
    RootsClassLoader(List<Path> roots, ClassLoader parent) { super(parent); this.roots = roots; }

    @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
      String file = name.replace('.', '/') + ".class";
      for (Path root : roots) {
        Path path = root.resolve(file);
        try {
          byte[] bytes = Files.readAllBytes(path);
          return defineClass(name, bytes, 0, bytes.length);
        } catch (IOException e) { /* not in this entry */ }
      }
      throw new ClassNotFoundException(name);
    }

    @Override protected URL findResource(String name) {
      for (Path root : roots) {
        URL url = url(root.resolve(name));
        if (url != null) return url;
      }
      return null;
    }

    @Override protected Enumeration<URL> findResources(String name) {
      List<URL> urls = new ArrayList<>();
      for (Path root : roots) {
        URL url = url(root.resolve(name));
        if (url != null) urls.add(url);
      }
      return Collections.enumeration(urls);
    }

    private static URL url(Path path) {
      if (!Files.exists(path)) return null;
      try { return path.toUri().toURL(); } catch (MalformedURLException e) { return null; }
    }

    static { ClassLoader.registerAsParallelCapable(); }
  }
}
