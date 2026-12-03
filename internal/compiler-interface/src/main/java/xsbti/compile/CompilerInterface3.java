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

import xsbti.AnalysisCallback;
import xsbti.Logger;
import xsbti.Reporter;
import xsbti.VirtualFile;

/** Interface for running compilation with resources managed by the build tool.
 * An implementation is loaded using java.util.ServiceLoader, as a service of this interface. A bridge
 * that must also run under a Zinc without this interface implements it in a class of its own, apart
 * from the one it registers for CompilerInterface2.
 */
public interface CompilerInterface3 extends CompilerInterface2 {
  void run(
    VirtualFile[] sources,
    DependencyChanges changes,
    String[] options,
    Output output,
    AnalysisCallback callback,
    Reporter delegate,
    CompileProgress progress,
    Logger log,
    CompilerResources resources
  );
}
