package scholarchain.er.pipeline

import scholarchain.er.io.Digest
import scholarchain.er.review.ReviewQueue

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileAlreadyExistsException, Files, Path, StandardOpenOption}

/** Writes the frozen review queue and stages it into the evidence folder.
  *
  * This is the only class outside the evaluation package (with the `review` writers) that names
  * the queue files. It writes them and learns about existing files only through SHA-256 digests: it
  * calls no file-read API, which `LabelIsolationSuite` checks on the compiled classes. The decision
  * pipeline hands it bytes and directories and never sees a queue file name.
  */
object QueueStaging:
  val Labeling: String = "review-queue-v1-labeling.tsv"

  /** Files of the frozen review queue, in the order their checksums are listed. */
  val QueueFiles: Seq[String] = Seq(
    Labeling,
    "review-queue-v1-decisions.tsv",
    "review-queue-v1-strata.tsv",
    "review-queue-v1-manifest.json",
    "review-queue-v1-labeling-guide.md"
  )
  val QueueChecksums: String = "review-queue-v1-checksums.txt"

  /** What happened to one frozen-queue file when a run staged its queue into the evidence folder. */
  enum QueueCopy(val wire: String):
    case Created extends QueueCopy("created")
    case Identical extends QueueCopy("identical-left-untouched")
    case KeptDiffers extends QueueCopy("existing-differs-kept")
    case SkippedOtherQueue extends QueueCopy("other-frozen-queue-present-skipped")

  private def sumLines(dir: Path): Seq[String] =
    QueueFiles.map(f => s"${Digest.sha256File(dir.resolve(f))}  $f")

  private def text(lines: Seq[String]): Array[Byte] = lines.map(_ + "\n").mkString.getBytes(UTF_8)

  /** Writes the five queue files and their checksum list into the run's `reviewDir`. The manifest
    * gets the labeling-template columns and the labeler note appended as its last two fields.
    */
  def write(
      reviewDir: Path,
      labeling: Array[Byte],
      decisions: Array[Byte],
      strata: Array[Byte],
      manifest: ujson.Obj,
      guide: Array[Byte]
  ): Unit =
    Files.createDirectories(reviewDir)
    val m = ujson.Obj.from(
      manifest.value.toSeq ++ Seq(
        "labelingTemplateColumns" -> ujson.Arr.from(ReviewQueue.LabelingColumns.map(ujson.Str(_))),
        "note" -> ujson.Str(
          s"labels go only into $Labeling; the decisions file is keyed by row_id and must not be shown to the labeler"
        )
      )
    )
    val bytes = Seq(labeling, decisions, strata, ujson.write(m, indent = 2).getBytes(UTF_8), guide)
    QueueFiles.zip(bytes).foreach((f, b) => Files.write(reviewDir.resolve(f), b))
    Files.write(reviewDir.resolve(QueueChecksums), text(sumLines(reviewDir)))

  /** Creates `dst` as a copy of `src` only if `dst` does not exist, in one step (`Files.copy`
    * without `REPLACE_EXISTING` fails atomically on an existing target). When `dst` exists, or a
    * racing writer creates it first, nothing is written and the digests decide the outcome:
    * [[QueueCopy.Identical]] or [[QueueCopy.KeptDiffers]]. There is no exists-then-write window.
    */
  def copyNew(src: Path, dst: Path): QueueCopy =
    try
      Files.copy(src, dst)
      QueueCopy.Created
    catch
      case _: FileAlreadyExistsException =>
        if Digest.sha256File(dst) == Digest.sha256File(src) then QueueCopy.Identical
        else QueueCopy.KeptDiffers

  /** Writes `bytes` to `dst` with `CREATE_NEW`, so an existing or racing file is never written.
    * When `dst` exists the digests decide: [[QueueCopy.Identical]] or [[QueueCopy.KeptDiffers]].
    */
  def writeNew(dst: Path, bytes: Array[Byte]): QueueCopy =
    try
      Files.write(dst, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
      QueueCopy.Created
    catch
      case _: FileAlreadyExistsException =>
        if Digest.sha256File(dst) == Digest.sha256Bytes(bytes) then QueueCopy.Identical
        else QueueCopy.KeptDiffers

  /** Stages the queue of `reviewDir` into `evidenceDir` without ever overwriting a file there.
    *
    *   - When the evidence folder already holds a checksum list that differs from this run's queue,
    *     a different queue was frozen earlier: nothing is copied.
    *   - When the checksum list is absent but some queue files exist, they are compared file by
    *     file (by digest). If an existing file other than the labeling template differs from this
    *     run's, or the labeling template differs (it may hold labels) and no other existing file
    *     confirms that it belongs to this queue, a different queue was frozen earlier: nothing is
    *     copied and no checksum list is written (every file is [[QueueCopy.SkippedOtherQueue]]).
    *   - Otherwise each queue file is created only when absent ([[copyNew]]). An existing file is
    *     never written: when its digest equals the new file's it is left as is; when it differs
    *     (for example a human has filled in labels) it is kept and the difference is logged.
    *   - The checksum list (of this run's queue as generated) is written only when absent, with
    *     `CREATE_NEW` ([[writeNew]]), and only when every staged file other than the labeling
    *     template equals this run's file.
    *
    * Returns the outcome per queue file, in [[QueueFiles]] order.
    */
  def freezeInto(
      reviewDir: Path,
      evidenceDir: Path,
      log: String => Unit
  ): Seq[(String, QueueCopy)] =
    Files.createDirectories(evidenceDir)
    val frozenSums = evidenceDir.resolve(QueueChecksums)
    val newSums = text(sumLines(reviewDir))
    def skip(why: String): Seq[(String, QueueCopy)] =
      log(s"review queue: $why in $evidenceDir; nothing copied, no checksum list written")
      QueueFiles.map(_ -> QueueCopy.SkippedOtherQueue)
    val listPresent = Files.isRegularFile(frozenSums)
    if listPresent && Digest.sha256File(frozenSums) != Digest.sha256Bytes(newSums) then
      skip("a different frozen queue exists (its checksum list differs)")
    else
      val present = QueueFiles.filter(f => Files.exists(evidenceDir.resolve(f)))
      val differing = present.filter(f =>
        Digest.sha256File(evidenceDir.resolve(f)) != Digest.sha256File(reviewDir.resolve(f))
      )
      val otherDiffers = differing.filterNot(_ == Labeling)
      val labelsUnconfirmed = differing.contains(Labeling) &&
        !present.exists(f => f != Labeling && !differing.contains(f))
      if !listPresent && otherDiffers.nonEmpty then
        skip(
          "no checksum list, and existing queue files differ from this run's (" +
            otherDiffers.mkString(", ") + ")"
        )
      else if !listPresent && labelsUnconfirmed then
        skip(
          s"no checksum list, and an existing $Labeling differs from this run's with no other " +
            "queue file to confirm that it belongs to this queue"
        )
      else
        val outcomes = QueueFiles.map { f =>
          val src = reviewDir.resolve(f)
          val dst = evidenceDir.resolve(f)
          val o = copyNew(src, dst)
          if o == QueueCopy.KeptDiffers then
            log(
              s"review queue: $dst differs from this run's $f (evidence sha256 " +
                s"${Digest.sha256File(dst)}, run sha256 ${Digest.sha256File(src)}); the existing " +
                "file is kept, not overwritten"
            )
          f -> o
        }
        val consistent = outcomes.forall((f, o) => f == Labeling || o != QueueCopy.KeptDiffers)
        if !consistent then
          log("review queue: staged queue files differ from this run's; no checksum list written")
        else if writeNew(frozenSums, newSums) == QueueCopy.KeptDiffers then
          log(s"review queue: $frozenSums appeared with other content; the existing file is kept")
        outcomes
