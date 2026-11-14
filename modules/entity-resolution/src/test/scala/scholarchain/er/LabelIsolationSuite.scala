package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** The bytecode rules of the label-isolation check (M4, extended by code-review finding 4).
  *
  * Open, not closable by a bytecode scan (finding 4 i and v): a labeling-file path supplied at run
  * time (an argument, a configuration value, or a directory listing), and a label read by column
  * index or by a column name built at run time. Both need no literal and no listed call. The real
  * fix is to move `eval` into its own sbt project so the boundary is a compile error; that is a
  * recommendation to build-engineer only, and the build is not changed here.
  */
object LabelIsolationSuite:
  val EvalPrefix = "scholarchain/er/eval/"
  val Labeling = "review-queue-v1-labeling.tsv"
  val LabelLiterals: Set[String] = Set("label", "label_notes")

  /** The queue writers: the only classes outside eval that may name queue files or label columns. */
  def isWriter(name: String): Boolean =
    name.startsWith("scholarchain/er/review/") ||
      name.startsWith("scholarchain/er/pipeline/QueueStaging")

  /** A literal naming a frozen-queue file (the labeling guide resource is not one). */
  def isQueuePath(s: String): Boolean =
    s.contains("labeling.tsv") ||
      (s.contains("review-queue-v1-") && !s.endsWith("-labeling-guide.md"))

  private val ReadOwners = Set(
    "java/io/FileInputStream",
    "java/io/FileReader",
    "java/io/RandomAccessFile",
    "java/io/BufferedReader",
    "java/io/InputStreamReader",
    "java/util/Scanner",
    "scala/io/Source",
    "scala/io/Source$",
    "java/nio/channels/FileChannel",
    "java/nio/channels/AsynchronousFileChannel"
  )
  private val ReadCalls = Set(
    "java/nio/file/Files" -> "readAllBytes",
    "java/nio/file/Files" -> "readAllLines",
    "java/nio/file/Files" -> "readString",
    "java/nio/file/Files" -> "lines",
    "java/nio/file/Files" -> "newInputStream",
    "java/nio/file/Files" -> "newBufferedReader",
    "java/nio/file/Files" -> "newByteChannel",
    "java/io/InputStream" -> "read",
    "java/io/InputStream" -> "readAllBytes",
    "java/io/InputStream" -> "readNBytes",
    "java/io/InputStream" -> "transferTo",
    "java/lang/Class" -> "getResourceAsStream",
    "java/lang/ClassLoader" -> "getResourceAsStream",
    "scholarchain/er/io/JsonLines$" -> "reader",
    "scholarchain/er/io/JsonLines$" -> "foreachLine",
    "scholarchain/er/io/Tsv$" -> "parse"
  )

  /** `Files.copy(Path, OutputStream)` streams a file's bytes into the program (finding 4 iii);
    * `Files.copy(Path, Path)` and `Files.copy(InputStream, Path)` do not.
    */
  private val CopyToStream = "(Ljava/nio/file/Path;Ljava/io/OutputStream;)J"

  private val QueueNameAccessors = Set(
    "scholarchain/er/pipeline/QueueStaging$" -> "Labeling",
    "scholarchain/er/pipeline/QueueStaging$" -> "QueueFiles",
    "scholarchain/er/pipeline/QueueStaging$" -> "QueueChecksums",
    "scholarchain/er/review/ReviewQueue$" -> "LabelingColumns"
  )
  private val Reflection = Set(
    "java/lang/Class" -> "forName",
    "java/lang/Class" -> "getMethod",
    "java/lang/Class" -> "getDeclaredMethod",
    "java/lang/Class" -> "getConstructor",
    "java/lang/Class" -> "getDeclaredConstructor",
    "java/lang/reflect/Method" -> "invoke",
    "java/lang/reflect/Constructor" -> "newInstance"
  )

  /** Member names that load a class by name on any owner (finding 4 iv: `URLClassLoader`, custom
    * loaders, and `MethodHandles.Lookup.findClass`).
    */
  private val LoadByName = Set("forName", "loadClass", "findClass", "findSystemClass")

  /** Classes whose mere use is reflection by name (finding 4 iv). */
  private val ReflectionClasses = Set(
    "java/util/ServiceLoader",
    "scala/reflect/Selectable",
    "scala/reflect/Selectable$"
  )

  /** `MethodHandles.Lookup` members that resolve a member or class by name or by a reflected
    * object (`find*`, including `findVarHandle`, and `unreflect*`).
    */
  private def lookupByName(owner: String, name: String): Boolean =
    owner == "java/lang/invoke/MethodHandles$Lookup" &&
      (name.startsWith("find") || name.startsWith("unreflect"))

  /** Members of main-output helper classes that writers may call although the helper reads files:
    * each returns no file content. `Digest` returns only a SHA-256 digest; `Tsv.row` and
    * `Tsv.clean` format cells. Every other member of a reading helper counts as a read (iii).
    */
  val ContentFreeHelperMembers: Set[(String, String)] = Set(
    "scholarchain/er/io/Digest$" -> "MODULE$",
    "scholarchain/er/io/Digest$" -> "sha256File",
    "scholarchain/er/io/Digest$" -> "sha256Bytes",
    "scholarchain/er/io/Digest" -> "sha256File",
    "scholarchain/er/io/Digest" -> "sha256Bytes",
    "scholarchain/er/io/Tsv$" -> "MODULE$",
    "scholarchain/er/io/Tsv$" -> "row",
    "scholarchain/er/io/Tsv$" -> "clean"
  )

  /** The writer members that classes outside the writers may use (finding 4 ii). A writer class
    * that names a queue file, a label column, or a queue-name accessor is "tainted": a member of
    * it that is not listed here is reported, so a new accessor such as a hypothetical
    * `ReviewQueue.labelingPath` fails the check until it is reviewed and listed. Default-argument
    * getters of a listed member (`m$default$N`) are allowed with it.
    */
  val WriterApi: Set[(String, String)] = Set(
    "scholarchain/er/pipeline/QueueStaging$" -> "MODULE$",
    "scholarchain/er/pipeline/QueueStaging$" -> "write",
    "scholarchain/er/pipeline/QueueStaging$" -> "freezeInto",
    "scholarchain/er/review/ReviewQueue$" -> "MODULE$",
    "scholarchain/er/review/ReviewQueue$" -> "Version",
    "scholarchain/er/review/ReviewQueue$" -> "SplitSeed",
    "scholarchain/er/review/ReviewQueue$" -> "CalibrationShare",
    "scholarchain/er/review/ReviewQueue$" -> "CommonSurnameMin",
    "scholarchain/er/review/ReviewQueue$" -> "Labels",
    "scholarchain/er/review/ReviewQueue$" -> "priority",
    "scholarchain/er/review/ReviewQueue$" -> "format",
    "scholarchain/er/review/ReviewQueue$" -> "featuresJson",
    "scholarchain/er/review/ReviewQueue$" -> "assign",
    "scholarchain/er/review/ReviewQueue$" -> "renderDecisions",
    "scholarchain/er/review/ReviewQueue$" -> "renderStrata",
    "scholarchain/er/review/LabelingTemplate$" -> "MODULE$",
    "scholarchain/er/review/LabelingTemplate$" -> "render"
  )

  private def listed(api: Set[(String, String)], owner: String, name: String): Boolean =
    api.contains(owner -> name) || api.contains(owner -> name.replaceAll("\\$default\\$\\d+$", ""))

  /** What the whole main output tells about each class: which writer classes are tainted, and
    * which classes read files directly or through another reading class (iii).
    */
  final case class ScanContext(tainted: Set[String], readers: Set[String])

  object ScanContext:
    val empty: ScanContext = ScanContext(Set.empty, Set.empty)

    def of(classes: Seq[ClassFileScan]): ScanContext =
      val tainted = classes
        .filter(s => isWriter(s.name))
        .filter(s =>
          s.strings.exists(x => LabelLiterals(x) || isQueuePath(x)) ||
            QueueNameAccessors.exists(p => s.calls(p._1, p._2))
        )
        .map(_.name)
        .toSet
      // Readers: a fixpoint over the main output. A class reads when it calls a read API, or a
      // member (other than a content-free one) of another reading class.
      var readers = classes.filter(s => directReads(s).nonEmpty).map(_.name).toSet
      var grown = true
      while grown do
        val more = classes
          .filterNot(s => readers(s.name))
          .filter(s => helperReads(s, readers).nonEmpty)
          .map(_.name)
        grown = more.nonEmpty
        readers ++= more
      ScanContext(tainted, readers)

  private def directReads(s: ClassFileScan): Seq[String] =
    ReadOwners.toSeq.sorted.filter(s.refersToClass).map(o => s"read API $o") ++
      ReadCalls.toSeq.sorted.filter(p => s.calls(p._1, p._2)).map((o, m) => s"read API $o.$m") ++
      s.members
        .filter((o, n, d) => o == "java/nio/file/Files" && n == "copy" && d == CopyToStream)
        .distinct
        .map(_ => "read API java/nio/file/Files.copy(Path, OutputStream)")

  /** Calls to members of other reading classes, other than the content-free helper members. The
    * class's own members (and its companion's) do not count.
    */
  private def helperReads(s: ClassFileScan, readers: Set[String]): Seq[String] =
    val self = s.name.stripSuffix("$")
    s.members
      .filter((o, n, _) =>
        readers(o) && o.stripSuffix("$") != self && !listed(ContentFreeHelperMembers, o, n)
      )
      .map((o, n, _) => s"read via helper $o.$n")
      .distinct
      .sorted

  /** File-read APIs a class calls or names, directly or (with a context) through a helper. */
  def readApis(s: ClassFileScan, ctx: ScanContext = ScanContext.empty): Seq[String] =
    directReads(s) ++ helperReads(s, ctx.readers)

  /** Reflection by name: listed calls, class loading by name on any owner, `Lookup.find*` and
    * `unreflect*`, `ServiceLoader`, and `scala.reflect.Selectable` (structural calls).
    */
  def reflection(s: ClassFileScan): Seq[String] =
    val listedCalls = Reflection.toSeq.sorted.filter(p => s.calls(p._1, p._2))
    val byName =
      s.members.filter((o, n, _) => LoadByName(n) || lookupByName(o, n)).map(m => m._1 -> m._2)
    (listedCalls ++ byName).distinct.sorted.map((o, m) => s"reflection $o.$m") ++
      ReflectionClasses.toSeq.sorted.filter(s.refersToClass).map(c => s"reflection class $c")

  /** Violations of one class outside eval. Writers may name queue files and label columns but may
    * call no read API, directly or through a reading helper; every other class may read files but
    * may name no queue file, no label column, no queue-name accessor, and no member of a tainted
    * writer outside [[WriterApi]]. No class may refer to eval or use reflection by name.
    */
  def violations(s: ClassFileScan, ctx: ScanContext = ScanContext.empty): Seq[String] =
    val eval = Seq("scholarchain/er/eval", "scholarchain.er.eval")
      .filter(s.mentions)
      .map(m => s"refers to eval ($m)")
    val own =
      if isWriter(s.name) then readApis(s, ctx)
      else
        s.strings.filter(LabelLiterals).map(l => s"label literal \"$l\"") ++
          s.strings.filter(isQueuePath).map(p => s"queue path literal \"$p\"") ++
          QueueNameAccessors.toSeq.sorted
            .filter(p => s.calls(p._1, p._2))
            .map((o, m) => s"queue path accessor $o.$m") ++
          s.members
            .filter((o, n, _) =>
              ctx.tainted(o) && !listed(WriterApi, o, n) && !QueueNameAccessors(o -> n)
            )
            .map((o, n, _) => s"queue writer member outside the writer API $o.$n")
            .distinct
            .sorted
    eval ++ reflection(s) ++ own

  /** The compiled classes under `root` (a main output directory), parsed, in every package except
    * `eval` (finding 4 vi: not only `scholarchain/er/`).
    */
  def mainClasses(root: Path): Seq[ClassFileScan] =
    val walk = Files.walk(root)
    try
      walk.iterator.asScala
        .filter(_.toString.endsWith(".class"))
        .filterNot(p => root.relativize(p).toString.replace('\\', '/').startsWith(EvalPrefix))
        .toSeq
        .sortBy(_.toString)
        .map(p => ClassFileScan.parse(Files.readAllBytes(p)))
    finally walk.close()

/** Structural check: no matching logic, threshold, feature, scoring, prompt, exact-identifier,
  * review-sampling, or pipeline code may depend on the label loader. Only `scholarchain.er.eval`
  * reads labels, and nothing outside it refers to that package.
  *
  * The source-text checks below are kept; the M4 checks repeat them on the compiled classes, which
  * also see aliased and wildcard imports, label-column and queue-file literals, file reads, and
  * reflection by name. Limits: a literal assembled at run time from pieces, or a queue path passed
  * from a writer into another class's reader, is not seen; moving `eval` into its own sbt project
  * (build-engineer) would make the boundary a compile error instead.
  */
class LabelIsolationSuite extends munit.FunSuite:
  private val sourceRoot: Path =
    Seq(
      Paths.get("src/main/scala/scholarchain/er"),
      Paths.get("modules/entity-resolution/src/main/scala/scholarchain/er")
    ).find(Files.isDirectory(_)).getOrElse(fail("cannot locate entity-resolution main sources"))

  private def sources: Seq[Path] =
    val walk = Files.walk(sourceRoot)
    try walk.iterator.asScala.filter(_.toString.endsWith(".scala")).toSeq
    finally walk.close()

  private val labelSymbols =
    Seq("scholarchain.er.eval", "LabelLoader", "LabeledRow", "Label.", "Rethreshold", "Confusion")

  test("the decision path does not refer to the label loader or the evaluation package") {
    val outside = sources.filterNot(p => sourceRoot.relativize(p).toString.startsWith("eval"))
    assert(outside.size >= 15, s"expected the decision sources, found ${outside.size}")
    val offenders = for
      p <- outside
      text = String(Files.readAllBytes(p), UTF_8)
      sym <- labelSymbols
      if text.contains(sym)
    yield s"${sourceRoot.relativize(p)} refers to $sym"
    assertEquals(offenders, Nil)
  }

  test("only the evaluation package parses review-queue tables") {
    val readers = sources.filter { p =>
      val text = String(Files.readAllBytes(p), UTF_8)
      text.contains("Tsv.parse(")
    }
    assertEquals(
      readers.map(sourceRoot.relativize(_).toString.takeWhile(_ != '/')).distinct,
      Seq("eval")
    )
  }

  test("the label loader's classes are not reachable from the decision classes at run time") {
    // The pipeline and engine classes load without the evaluation package being initialised.
    val loader = getClass.getClassLoader
    val engine = loader.loadClass("scholarchain.er.decision.DecisionEngine")
    val pipeline = loader.loadClass("scholarchain.er.pipeline.DecisionPipeline$")
    val referenced = (engine.getDeclaredMethods ++ pipeline.getDeclaredMethods).flatMap(m =>
      m.getParameterTypes.toSeq :+ m.getReturnType
    )
    assert(!referenced.exists(_.getName.startsWith("scholarchain.er.eval")))
  }

  test("no policy resource holds label or gold data") {
    scholarchain.er.policy.PolicyConfig.Versions.foreach { v =>
      val in = getClass.getClassLoader.getResourceAsStream(s"er-policy/$v.json")
      val text = String(in.readAllBytes(), UTF_8).toLowerCase
      assert(!text.contains("label"), v)
      assert(!text.contains("gold"), v)
    }
  }

  test("the review sampler and queue writer never read a label column back") {
    val review = sources.filter(p => sourceRoot.relativize(p).toString.startsWith("review"))
    assert(review.nonEmpty)
    review.foreach { p =>
      val text = String(Files.readAllBytes(p), UTF_8)
      assert(!text.contains("Tsv.parse("), p.toString)
      assert(!text.contains("LabelLoader"), p.toString)
    }
  }

  // ---- M4: the same isolation, checked on the compiled classes ----
  import LabelIsolationSuite.*

  /** The compiled main classes of this module (`target/.../classes`), parsed: the whole output
    * directory, every package except `eval`.
    */
  private lazy val compiled: Seq[ClassFileScan] =
    val marker = "scholarchain/er/pipeline/DecisionPipeline.class"
    val url = Option(getClass.getClassLoader.getResource(marker))
      .getOrElse(fail(s"cannot locate compiled $marker"))
    assertEquals(url.getProtocol, "file", "main classes must be a directory on the test classpath")
    mainClasses(Paths.get(url.toURI).getParent.getParent.getParent.getParent)

  private lazy val ctx: ScanContext = ScanContext.of(compiled)

  test("M4: no compiled class outside eval refers to the eval package, labels, or queue paths") {
    assert(compiled.size >= 40, s"expected the compiled decision classes, found ${compiled.size}")
    assert(compiled.exists(_.name == "scholarchain/er/pipeline/DecisionPipeline$"))
    assert(compiled.exists(_.name == "scholarchain/er/pipeline/QueueStaging$"))
    val offenders = compiled.flatMap(s => violations(s, ctx).map(v => s"${s.name}: $v"))
    assertEquals(offenders, Nil)
  }

  test("M4: the queue writers name the labeling file and label columns but call no read API") {
    val writers = compiled.filter(s => isWriter(s.name))
    assert(writers.exists(_.strings.contains(Labeling)), "QueueStaging should name the file")
    assert(writers.exists(_.strings.contains("label")), "ReviewQueue should name the column")
    writers.foreach(s => assertEquals(readApis(s, ctx), Nil, s.name))
  }

  test("finding 4: the scan context marks the tainted writers and the reading helpers") {
    assert(ctx.tainted("scholarchain/er/pipeline/QueueStaging$"), ctx.tainted.toString)
    assert(ctx.tainted("scholarchain/er/review/ReviewQueue$"), ctx.tainted.toString)
    assert(ctx.tainted("scholarchain/er/review/LabelingTemplate$"), ctx.tainted.toString)
    // Digest reads files but returns only a digest; Inspect reads decision files.
    assert(ctx.readers("scholarchain/er/io/Digest$"))
    assert(ctx.readers("scholarchain/er/pipeline/Inspect$"))
    assert(ctx.readers("scholarchain/er/pipeline/DecisionPipeline$"))
    assert(!ctx.readers("scholarchain/er/pipeline/QueueStaging$"))
    assert(!ctx.readers("scholarchain/er/review/ReviewQueue$"))
  }

  private def probeScan: ClassFileScan =
    val in =
      getClass.getClassLoader.getResourceAsStream("scholarchain/er/probe/LabelLeakProbe$.class")
    try ClassFileScan.parse(in.readAllBytes())
    finally in.close()

  test("finding 4 (ii): a writer member other than the four listed accessors is reported") {
    val found = violations(probeScan, ctx)
    // Without the context (the old rule set) the stand-in accessor is not seen.
    val old = violations(probeScan)
    val member = "scholarchain/er/review/ReviewQueue$.DecisionColumns"
    assert(
      found.exists(v => v.startsWith("queue writer member") && v.endsWith(member)),
      found.toString
    )
    assert(!old.exists(_.endsWith(member)), old.toString)
  }

  test("finding 4 (iii): a writer reading through a helper or into a stream is reported") {
    val asWriter = probeScan.copy(name = "scholarchain/er/pipeline/QueueStaging$")
    val found = readApis(asWriter, ctx)
    assert(
      found.contains("read via helper scholarchain/er/pipeline/Inspect$.conflictParts"),
      found.toString
    )
    assert(found.contains("read API java/nio/file/Files.copy(Path, OutputStream)"), found.toString)
    // The probe also calls Digest.sha256File: the digest-only members stay allowed for writers.
    assert(probeScan.calls("scholarchain/er/io/Digest$", "sha256File"))
    assert(!found.exists(_.contains("io/Digest")), found.toString)
  }

  test("finding 4 (iv): more reflection owners are reported") {
    val found = violations(probeScan, ctx)
    Seq(
      "reflection java/net/URLClassLoader.loadClass",
      "reflection java/lang/invoke/MethodHandles$Lookup.findVarHandle",
      "reflection java/lang/invoke/MethodHandles$Lookup.findGetter",
      "reflection class java/util/ServiceLoader"
    ).foreach(v => assert(found.contains(v), s"$v not in $found"))
    assert(found.exists(_.startsWith("reflection class scala/reflect/Selectable")), found.toString)
  }

  test("finding 4 (vi): classes outside scholarchain/er in the main output are scanned") {
    val tmp = Files.createTempDirectory("er-main-output")
    val bytes =
      val in =
        getClass.getClassLoader.getResourceAsStream("scholarchain/er/probe/LabelLeakProbe$.class")
      try in.readAllBytes()
      finally in.close()
    val outside = tmp.resolve("other/pkg/Leak.class")
    Files.createDirectories(outside.getParent)
    Files.write(outside, bytes)
    val inEval = tmp.resolve(EvalPrefix + "Skipped.class")
    Files.createDirectories(inEval.getParent)
    Files.write(inEval, bytes)
    // The old walk started at <root>/scholarchain/er and so found only the (skipped) eval copy.
    val scanned = mainClasses(tmp)
    assertEquals(scanned.size, 1) // the eval copy is skipped, the class in other/pkg is not
    assert(violations(scanned.head, ctx).nonEmpty)
  }

  test("M4: the bytecode scan catches the bypasses that the source-text scan misses") {
    def scan(cls: String) =
      val in = getClass.getClassLoader.getResourceAsStream(cls.replace('.', '/') + ".class")
      try ClassFileScan.parse(in.readAllBytes())
      finally in.close()
    val probe = scan("scholarchain.er.probe.LabelLeakProbe$")
    val found = violations(probe)
    assert(found.exists(_.startsWith("refers to eval")), found.toString) // aliased import
    assert(found.exists(_.startsWith("reflection")), found.toString) // built-up Class.forName
    assert(found.exists(_.contains("\"label\"")), found.toString) // label column read
    assert(found.exists(_.contains("\"label_notes\"")), found.toString)
    assert(found.exists(_.startsWith("queue path")), found.toString) // readAllLines + split
    // The source-text scan of the first test does not see the aliased import of eval.
    val probeSource = Seq(
      Paths.get("src/test/scala/scholarchain/er/probe/LabelLeakProbe.scala"),
      Paths.get(
        "modules/entity-resolution/src/test/scala/scholarchain/er/probe/LabelLeakProbe.scala"
      )
    ).find(Files.isRegularFile(_)).map(p => String(Files.readAllBytes(p), UTF_8))
    probeSource.foreach { text =>
      val aliasLine = text.linesIterator.find(_.contains("ev.WeightedEstimate")).getOrElse("")
      assert(aliasLine.nonEmpty)
      assert(!labelSymbols.exists(aliasLine.contains), "the old scan would have seen the alias")
    }
    // A writer class that read a file would be reported too.
    val reader = probe.copy(name = "scholarchain/er/pipeline/QueueStaging$")
    assert(readApis(reader).nonEmpty)
  }
