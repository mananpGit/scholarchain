package scholarchain.er.probe

import scholarchain.er.{eval as ev}

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** A deliberate label leak, compiled in the test tree only and never called. `LabelIsolationSuite`
  * checks that its bytecode scan reports each bypass below, which the source-text scan misses.
  */
object LabelLeakProbe:
  /** Aliased import of the evaluation package (no "scholarchain.er.eval" text, no known symbol). */
  def viaAlias(): Any = ev.WeightedEstimate

  /** A plain line read of the labeling file, split by hand (no `Tsv.parse`). */
  def viaReadLines(dir: Path): Seq[String] =
    Files
      .readAllLines(dir.resolve("review-queue-v1-labeling.tsv"))
      .asScala
      .toSeq
      .map(_.split('\t').last)

  /** Reflection through a name built at run time. */
  def viaReflection(pkg: String): Class[?] = Class.forName(pkg + ".LabelLoader")

  /** A label column read from a row map. */
  def viaColumn(row: Map[String, String]): (String, String) = (row("label"), row("label_notes"))

  // ---- code-review finding 4: bypasses the first scan missed ----

  /** (ii) A queue-writer member that is not one of the four listed accessors. It stands for any new
    * accessor (for example a hypothetical `ReviewQueue.labelingPath`).
    */
  def viaOtherAccessor(): Seq[String] = scholarchain.er.review.ReviewQueue.DecisionColumns

  /** (iii) A read through a main-output helper that is not a listed read call. */
  def viaHelper(p: Path): Seq[String] = scholarchain.er.pipeline.Inspect.conflictParts(p, p)

  /** (iii) A file streamed into the program by `Files.copy(Path, OutputStream)`. */
  def viaStreamCopy(p: Path, out: java.io.OutputStream): Long = Files.copy(p, out)

  /** (iii) Allowed for writers: a digest reveals no content. */
  def viaDigest(p: Path): String = scholarchain.er.io.Digest.sha256File(p)

  /** (iv) Class loading by name through `URLClassLoader`. */
  def viaUrlLoader(name: String): Class[?] =
    new java.net.URLClassLoader(Array.empty[java.net.URL]).loadClass(name)

  /** (iv) Member lookup by name through `MethodHandles.Lookup`. */
  def viaLookup(c: Class[?], name: String): (java.lang.invoke.VarHandle, Any) =
    val l = java.lang.invoke.MethodHandles.lookup()
    (l.findVarHandle(c, name, classOf[String]), l.findGetter(c, name, classOf[String]))

  /** (iv) Implementations found by name through `ServiceLoader`. */
  def viaServiceLoader(): java.util.ServiceLoader[Runnable] =
    java.util.ServiceLoader.load(classOf[Runnable])

  /** (iv) A structural (reflective) call through `scala.reflect.Selectable`. */
  def viaSelectable(x: Any): Int =
    import scala.reflect.Selectable.reflectiveSelectable
    x.asInstanceOf[{ def rowCount: Int }].rowCount
