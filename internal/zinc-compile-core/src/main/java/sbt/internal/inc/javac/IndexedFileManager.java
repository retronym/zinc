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

import java.io.*;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.tools.*;
import javax.tools.JavaFileObject.Kind;

/** javac's file manager, with the JARs and directories of the class path served from JAR indexes.
 *
 *  javac's own file manager reads the central directory of every class path JAR, through zipfs, each time one is
 *  created, and Zinc creates one per compilation. Here a JAR is not opened until one of its files is read, and
 *  then only at the offset its index recorded. Everything but listing and reading the class path is forwarded.
 *
 *  JARs that have no index (multi-release and zip64) are read by javac's file manager. Results from both are merged
 *  in class path order, since the first entry with a class wins.
 */
public final class IndexedFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {
  private final List<Object> classPath = new ArrayList<>(); // JarIndex, the Path of a directory, or Forwarded
  private final Map<String, Path> unindexedByUri = new HashMap<>();
  private final List<JarIndex> indexes = new ArrayList<>();
  private final List<File> unindexed = new ArrayList<>();
  private final List<Path> entries;
  private final JarIndexPack pack;
  private ClassLoader loader;

  /** @param entries  the class path
   *  @param cacheDir where the indexes are kept
   */
  public IndexedFileManager(StandardJavaFileManager delegate, List<Path> entries, Path cacheDir) throws IOException {
    this(delegate, entries, cacheDir, null);
  }

  /** @param pack the one file that holds the indexes of `cacheDir`, or null if each index is a file of its own */
  public IndexedFileManager(StandardJavaFileManager delegate, List<Path> entries, Path cacheDir, JarIndexPack pack) throws IOException {
    super(delegate);
    this.entries = entries;
    this.pack = pack;
    Set<Path> seen = new HashSet<>();
    for (Path entry : entries) addClassPathEntry(entry, cacheDir, seen, true);
    delegate.setLocation(StandardLocation.CLASS_PATH, unindexed);
  }

  /** Adds an entry of the class path and, after it, the entries that its manifest lists, as javac does. An entry
   *  is added once, where it is first met.
   *
   *  @param given whether the entry is one that the class path was given with: one that a manifest lists is left
   *               out if it does not exist
   */
  private void addClassPathEntry(Path entry, Path cacheDir, Set<Path> seen, boolean given) throws IOException {
    if (!seen.add(entry.toAbsolutePath().normalize())) return;
    List<Path> listed = Collections.emptyList();
    JarIndex index = null;
    // One look at the file says what kind of entry it is and whether an index is of it.
    java.nio.file.attribute.BasicFileAttributes attrs = null;
    try { attrs = Files.readAttributes(entry, java.nio.file.attribute.BasicFileAttributes.class); } catch (IOException e) { /* no such file */ }
    if (attrs != null && attrs.isRegularFile()) {
      index = pack != null ? pack.index(entry, attrs) : JarIndex.open(entry, cacheDir, false, attrs);
      if (index != null) {
        listed = index.classPath();
        if ((index.flags & JarIndex.MULTI_RELEASE) != 0) { index.close(); index = null; }
      }
    }
    if (index != null) { classPath.add(index); indexes.add(index); }
    else if (attrs != null && attrs.isDirectory()) classPath.add(entry);
    else if (given || attrs != null) {
      classPath.add(new Forwarded(entry));
      unindexed.add(entry.toFile());
      unindexedByUri.put(entry.toUri().normalize().toString(), entry);
    }
    for (Path next : listed) addClassPathEntry(next, cacheDir, seen, false);
  }

  /** A class path entry that javac's file manager reads. */
  private static final class Forwarded {
    final Path path;
    Forwarded(Path path) { this.path = path; }
  }

  /** The class path entry that a file of javac's file manager came from, or null if it can't be told. */
  private Path entryOf(FileObject file) {
    String uri = file.toUri().normalize().toString();
    int bang = uri.startsWith("jar:") ? uri.indexOf("!/") : -1;
    return bang < 0 ? null : unindexedByUri.get(uri.substring(4, bang));
  }

  @Override public Iterable<JavaFileObject> list(Location location, String packageName, Set<Kind> kinds, boolean recurse) throws IOException {
    if (location != StandardLocation.CLASS_PATH) return super.list(location, packageName, kinds, recurse);
    List<JavaFileObject> result = new ArrayList<>(), unplaced = new ArrayList<>();
    Map<Path, List<JavaFileObject>> forwarded = new HashMap<>();
    if (!unindexed.isEmpty())
      for (JavaFileObject file : super.list(location, packageName, kinds, recurse)) {
        Path entry = entryOf(file);
        if (entry == null) unplaced.add(file);
        else forwarded.computeIfAbsent(entry, k -> new ArrayList<>()).add(file);
      }
    for (Object entry : classPath) {
      if (entry instanceof JarIndex) {
        JarIndex index = (JarIndex) entry;
        int pkg = index.packageIndex(packageName);
        if (pkg >= 0) list(index, pkg, kinds, recurse, result);
      } else if (entry instanceof Forwarded) {
        List<JavaFileObject> files = forwarded.get(((Forwarded) entry).path);
        if (files != null) result.addAll(files);
      } else list((Path) entry, packageName, kinds, recurse, result);
    }
    result.addAll(unplaced);
    return result;
  }

  private void list(JarIndex index, int pkg, Set<Kind> kinds, boolean recurse, List<JavaFileObject> result) {
    int first = index.firstEntry(pkg), n = index.entryCount(pkg);
    // javac asks for dotted names: the one of this package is put together when one of its files is listed.
    String pkgName = null;
    for (int e = first; e < first + n; e++) {
      Kind kind = kindOf(index.kind(e));
      if (kinds.contains(kind)) {
        if (pkgName == null) pkgName = index.packageName(pkg);
        result.add(new Entry(index, e, pkgName, index.fileName(e), kind));
      }
    }
    if (recurse) for (int sub = index.firstSubpackage(pkg), end = sub + index.subpackageCount(pkg); sub < end; sub++) list(index, sub, kinds, true, result);
  }

  private void list(Path dir, String packageName, Set<Kind> kinds, boolean recurse, List<JavaFileObject> result) throws IOException {
    Path p = packageName.isEmpty() ? dir : dir.resolve(packageName.replace('.', '/'));
    if (!Files.isDirectory(p)) return;
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(p)) {
      for (Path f : stream) {
        String name = f.getFileName().toString();
        if (Files.isDirectory(f)) {
          if (recurse) list(dir, packageName.isEmpty() ? name : packageName + "." + name, kinds, true, result);
        } else {
          Kind kind = name.endsWith(".class") ? Kind.CLASS : name.endsWith(".java") ? Kind.SOURCE : name.endsWith(".html") ? Kind.HTML : Kind.OTHER;
          if (kinds.contains(kind)) result.add(new Entry(f, packageName, name, kind));
        }
      }
    }
  }

  private static Kind kindOf(byte k) {
    switch (k) {
      case JarIndex.OTHER: case JarIndex.TASTY_FILE: case JarIndex.SIG_FILE: return Kind.OTHER;
      case JarIndex.JAVA_SOURCE: return Kind.SOURCE;
      default: return Kind.CLASS;
    }
  }

  @Override public String inferBinaryName(Location location, JavaFileObject file) {
    if (file instanceof Entry) return ((Entry) file).binaryName();
    return super.inferBinaryName(location, file);
  }

  @Override public boolean isSameFile(FileObject a, FileObject b) {
    if (a instanceof Entry || b instanceof Entry) return a.equals(b);
    return super.isSameFile(a, b);
  }

  @Override public boolean hasLocation(Location location) {
    return location == StandardLocation.CLASS_PATH || super.hasLocation(location);
  }

  // An override on Java 9 and later, where JavaFileManager has this method.
  public boolean contains(Location location, FileObject file) throws IOException {
    if (file instanceof Entry) return location == StandardLocation.CLASS_PATH;
    try {
      return (Boolean) JavaFileManager.class.getMethod("contains", Location.class, FileObject.class).invoke(fileManager, location, file);
    } catch (ReflectiveOperationException e) {
      throw new IOException(e);
    }
  }

  /** Annotation processors and plugins are loaded from the whole class path, which javac's file manager no longer has. */
  @Override public ClassLoader getClassLoader(Location location) {
    if (location != StandardLocation.CLASS_PATH) return super.getClassLoader(location);
    if (loader == null) {
      // The parent that javac's file manager gives its class loaders: the loader of javac itself, which has the
      // processing and plugin APIs.
      ClassLoader javac = fileManager.getClass().getClassLoader();
      loader = new IndexedClassLoader(classPath, javac != null ? javac : ClassLoader.getSystemClassLoader());
    }
    return loader;
  }

  /** Loads from the class path by its indexes.
   *
   *  javac looks on the class path for plugins and annotation processors in every compilation, as service files
   *  under `META-INF`. A `URLClassLoader` opens every JAR to see whether it has one. An index answers that, so a
   *  JAR is opened only to read a file that it has.
   */
  static final class IndexedClassLoader extends java.security.SecureClassLoader implements Closeable {
    private final List<Object> classPath;
    // For the entries that have no index, each on its own so that the order of the class path holds.
    private final Map<Object, URLClassLoader> unindexed = new HashMap<>();

    IndexedClassLoader(List<Object> classPath, ClassLoader parent) {
      super(parent);
      this.classPath = classPath;
    }

    private synchronized URLClassLoader unindexed(Object entry) {
      URLClassLoader l = unindexed.get(entry);
      if (l == null) {
        Path path = entry instanceof Forwarded ? ((Forwarded) entry).path : (Path) entry;
        try {
          l = new URLClassLoader(new URL[] { path.toUri().toURL() }, null);
        } catch (java.net.MalformedURLException e) {
          throw new IllegalArgumentException(e);
        }
        unindexed.put(entry, l);
      }
      return l;
    }

    // The entry of an index for a resource name, or -1.
    private static int find(JarIndex index, String name) {
      int slash = name.lastIndexOf('/');
      int pkg = slash < 0 ? JarIndex.ROOT : index.packageIndex(name.substring(0, slash).replace('/', '.'));
      return pkg < 0 ? -1 : index.findEntry(pkg, name.substring(slash + 1));
    }

    private static URL url(JarIndex index, String name) {
      try {
        return new URL("jar:" + index.jar.toUri() + "!/" + name);
      } catch (java.net.MalformedURLException e) {
        throw new IllegalArgumentException(e);
      }
    }

    @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
      String file = name.replace('.', '/') + ".class";
      try {
        for (Object entry : classPath) {
          byte[] bytes = null;
          URL source;
          if (entry instanceof JarIndex) {
            JarIndex index = (JarIndex) entry;
            int e = find(index, file);
            if (e >= 0) bytes = index.read(e);
            source = index.jar.toUri().toURL();
          } else {
            URLClassLoader l = unindexed(entry);
            try (InputStream in = l.getResourceAsStream(file)) {
              if (in != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) out.write(buffer, 0, n);
                bytes = out.toByteArray();
              }
            }
            source = l.getURLs()[0];
          }
          if (bytes != null) {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && getPackage(name.substring(0, dot)) == null)
              try { definePackage(name.substring(0, dot), null, null, null, null, null, null, null); } catch (IllegalArgumentException raced) { /* defined meanwhile */ }
            return defineClass(name, bytes, 0, bytes.length, new java.security.CodeSource(source, (java.security.cert.Certificate[]) null));
          }
        }
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
      throw new ClassNotFoundException(name);
    }

    @Override protected URL findResource(String name) {
      for (Object entry : classPath) {
        URL found = entry instanceof JarIndex ? (find((JarIndex) entry, name) >= 0 ? url((JarIndex) entry, name) : null) : unindexed(entry).findResource(name);
        if (found != null) return found;
      }
      return null;
    }

    @Override protected Enumeration<URL> findResources(String name) throws IOException {
      List<URL> found = new ArrayList<>();
      for (Object entry : classPath) {
        if (entry instanceof JarIndex) {
          if (find((JarIndex) entry, name) >= 0) found.add(url((JarIndex) entry, name));
        } else found.addAll(Collections.list(unindexed(entry).findResources(name)));
      }
      return Collections.enumeration(found);
    }

    @Override public synchronized void close() throws IOException {
      for (URLClassLoader l : unindexed.values()) l.close();
      unindexed.clear();
    }

    static { ClassLoader.registerAsParallelCapable(); }
  }

  @Override public JavaFileObject getJavaFileForInput(Location location, String className, Kind kind) throws IOException {
    if (location != StandardLocation.CLASS_PATH) return super.getJavaFileForInput(location, className, kind);
    int dot = className.lastIndexOf('.');
    String pkgName = dot < 0 ? "" : className.substring(0, dot);
    String fileName = className.substring(dot + 1) + kind.extension;
    // javac's file manager returns the file of the first of its entries that has the class.
    JavaFileObject forwarded = unindexed.isEmpty() ? null : super.getJavaFileForInput(location, className, kind);
    Path forwardedEntry = forwarded == null ? null : entryOf(forwarded);
    for (Object entry : classPath) {
      if (entry instanceof JarIndex) {
        JarIndex index = (JarIndex) entry;
        int pkg = index.packageIndex(pkgName);
        int e = pkg < 0 ? -1 : index.findEntry(pkg, fileName);
        if (e >= 0) return new Entry(index, e, pkgName, fileName, kind);
      } else if (entry instanceof Forwarded) {
        if (((Forwarded) entry).path.equals(forwardedEntry)) return forwarded;
      } else {
        Path f = ((Path) entry).resolve(className.replace('.', '/') + kind.extension);
        if (Files.isRegularFile(f)) return new Entry(f, pkgName, fileName, kind);
      }
    }
    return forwarded;
  }

  @Override public void close() throws IOException {
    for (JarIndex index : indexes) index.close();
    if (loader instanceof Closeable) ((Closeable) loader).close();
    super.close();
  }

  /** A file of the class path: an entry of an indexed JAR, or a file of a directory. */
  static final class Entry implements JavaFileObject {
    private final JarIndex index;
    private final int entry;
    private final Path path;
    private final String pkg, fileName;
    private final Kind kind;

    Entry(JarIndex index, int entry, String pkg, String fileName, Kind kind) {
      this.index = index; this.entry = entry; this.path = null; this.pkg = pkg; this.fileName = fileName; this.kind = kind;
    }
    Entry(Path path, String pkg, String fileName, Kind kind) {
      this.index = null; this.entry = -1; this.path = path; this.pkg = pkg; this.fileName = fileName; this.kind = kind;
    }

    String binaryName() {
      String simple = fileName.substring(0, fileName.length() - kind.extension.length());
      return pkg.isEmpty() ? simple : pkg + "." + simple;
    }

    @Override public Kind getKind() { return kind; }
    @Override public boolean isNameCompatible(String simpleName, Kind k) { return k == kind && fileName.equals(simpleName + k.extension); }
    @Override public NestingKind getNestingKind() { return null; }
    @Override public Modifier getAccessLevel() { return null; }
    @Override public URI toUri() {
      if (path != null) return path.toUri();
      String inner = pkg.isEmpty() ? fileName : pkg.replace('.', '/') + "/" + fileName;
      return URI.create("jar:" + index.jar.toUri() + "!/" + inner);
    }
    @Override public String getName() { return path != null ? path.toString() : index.jar + "(" + fileName + ")"; }
    @Override public InputStream openInputStream() throws IOException {
      return path != null ? Files.newInputStream(path) : new ByteArrayInputStream(index.read(entry));
    }
    @Override public OutputStream openOutputStream() { throw new UnsupportedOperationException(); }
    @Override public Reader openReader(boolean ignoreEncodingErrors) throws IOException { return new StringReader(getCharContent(ignoreEncodingErrors).toString()); }
    @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) throws IOException {
      return new String(path != null ? Files.readAllBytes(path) : index.read(entry), StandardCharsets.UTF_8);
    }
    @Override public Writer openWriter() { throw new UnsupportedOperationException(); }
    @Override public long getLastModified() { return 0; }
    @Override public boolean delete() { return false; }
    @Override public boolean equals(Object o) {
      if (!(o instanceof Entry)) return false;
      Entry e = (Entry) o;
      return e.index == index && e.entry == entry && Objects.equals(e.path, path);
    }
    @Override public int hashCode() { return path != null ? path.hashCode() : System.identityHashCode(index) * 31 + entry; }
    @Override public String toString() { return getName(); }
  }
}
