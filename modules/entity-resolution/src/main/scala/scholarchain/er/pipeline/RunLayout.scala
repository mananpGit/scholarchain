package scholarchain.er.pipeline

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** The core-typed artifacts entity resolution reads from one Hadoop run directory (for example
  * `modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/run2`). Files are found on disk under
  * `<stage>/dataset=X/snapshot=Y/run=Z/<output>/part-N`; URIs written inside records are ignored.
  *
  * Every file read is a core contract: `MatchCandidate` (J06b), `ExactIdentifierMatch` (J04b),
  * `OversizeBlock` and `BlockingKeyRecord` (J05b, J05c), and the J09 export of `WorkRecord`,
  * `AuthorMention`, `Venue`, `GraphEdge` (CITES), and `SourceAttributeRecord` (repository URLs).
  * No hadoop-internal format is read.
  */
final case class RunLayout(root: Path):
  private def parts(stage: String, output: String): Seq[Path] =
    val stageDir = root.resolve(stage)
    if !Files.isDirectory(stageDir) then Nil
    else
      val walk = Files.walk(stageDir, 6)
      try
        walk.iterator.asScala
          .filter(Files.isRegularFile(_))
          .filter { p =>
            val name = p.getFileName.toString
            name.startsWith("part-") && p.getParent.getFileName.toString == output
          }
          .toSeq
          .sortBy(root.relativize(_).toString)
      finally walk.close()

  def candidates: Seq[Path] = parts("J06b-CandidateJoin", "match-candidates")
  def exactMatches: Seq[Path] = parts("J04b-ExactIdentifierJoin", "exact-matches")
  def works: Seq[Path] = parts("J09-GraphCandidateExport", "work")
  def mentions: Seq[Path] = parts("J09-GraphCandidateExport", "author-mention")
  def venues: Seq[Path] = parts("J09-GraphCandidateExport", "venue")
  def citations: Seq[Path] = parts("J09-GraphCandidateExport", "citation")
  def attributes: Seq[Path] = parts("J09-GraphCandidateExport", "enrichment-attribute")
  def primaryOversize: Seq[Path] = parts("J05b-BlockingKey", "oversize-blocks")
  def fallbackOversize: Seq[Path] = parts("J05c-BlockingKeyFallback", "oversize-blocks")
  def primaryBlockKeys: Seq[Path] = parts("J05b-BlockingKey", "block-keys")
  def fallbackBlockKeys: Seq[Path] = parts("J05c-BlockingKeyFallback", "block-keys")

  /** The run-level provenance sidecar of the directory holding `part`, if present. */
  def sidecar(part: Path): Option[Path] =
    Option(part.getParent.resolve("_provenance.json")).filter(Files.isRegularFile(_))

  def relative(p: Path): String = root.relativize(p).toString

object RunLayout:
  /** `file://` URI of an absolute path, as core's URI check expects (percent-encoded). */
  def uri(p: Path): String = p.toAbsolutePath.normalize.toUri.toString.stripSuffix("/")
