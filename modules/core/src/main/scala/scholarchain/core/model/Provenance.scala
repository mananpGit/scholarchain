package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.{RunId, StableHash, StableIds}
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** A named counter reported by a stage (for example a Hadoop counter). Versioned by
  * [[Provenance]].
  */
final case class ProvenanceCounter(group: String, name: String, value: Long) derives ReadWriter

/** Provenance of one data transformation, as required by CLAUDE.md.
  *
  * The count fields, `rejectedRecordUris`, and `counters` mean different things at two levels:
  *
  *   - '''Run-level sidecar''' (`_provenance.json`, a plain `Provenance` decoded on its own): the
  *     run's totals and counters, written after the stage finishes.
  *   - '''Embedded in a record''': that one record's own transformation, because a running task
  *     cannot know run totals. `inputRecordCount` is the source records consumed for it (at least
  *     1), `outputRecordCount` is 1, `rejectedRecordCount` is 0, and `rejectedRecordUris` and
  *     `counters` are empty. Never sum or read these as run totals.
  *
  * Validation enforces the embedded form on the records Hadoop writes today: `WorkRecord`,
  * `AuthorMention`, `Venue`, `Institution`, `Topic`, `GraphEdge` of type `CITES`, `MatchCandidate`,
  * `BlockingKeyRecord`, `OversizeBlock`, `ExactIdentifierEntry`, `ExactIdentifierMatch`,
  * `MentionTeamRecord`, `AuthorPaperRecord`, `MentionPairCandidate`, `SourceAttributeRecord`,
  * `MentionInstitutionRecord`, and `AbstractTextRecord`. Spark and entity-resolution outputs
  * (`MatchDecision`, `CanonicalResearcher`, `AuthorshipRecord`, `PublicationTeam`,
  * `CoauthorPairCandidate`, `CoauthorEdge`, `ResearcherMetrics`, `GraphNode`, other `GraphEdge`
  * types, `EvidenceItem`) mean the same by convention and are not checked yet. The counts, output
  * URIs, and rejected URIs are not inputs of the run ID, so the two levels of one run share a run ID.
  *
  * @param runId
  *   stable run ID, recomputed and checked on validation ([[StableIds.runId]])
  * @param datasetId
  *   input dataset identifier from the dataset manifest. A stage over several datasets states the
  *   sorted, distinct participating IDs joined with `+` (`crossref+dblp+openalex`). The join is a
  *   convention, which validation does not check; it is an input of the run ID
  * @param manifestVersion
  *   dataset manifest version; at least one of this and `manifestChecksum` is required
  * @param manifestChecksum
  *   dataset manifest checksum, `sha256:<64 lowercase hex>`
  * @param configHash
  *   hash of the run's thresholds and parameters, `sha256:<64 lowercase hex>`
  *   ([[StableIds.runConfigHash]]); an input of the run ID
  * @param stage
  *   job or stage name
  * @param gitCommit
  *   full 40-character lowercase git commit of the code that ran
  * @param inputUris
  *   absolute input URIs (at least one)
  * @param outputUris
  *   absolute output URIs (at least one)
  * @param inputRecordCount
  *   records consumed: the run's total in a sidecar, this record's own in an embedded provenance
  * @param outputRecordCount
  *   records written: the run's total in a sidecar, 1 in an embedded provenance
  * @param rejectedRecordCount
  *   records refused: the run's total in a sidecar, 0 in an embedded provenance
  * @param rejectedRecordUris
  *   rejected-record files; required when `rejectedRecordCount > 0`
  * @param counters
  *   stage counters (for example Hadoop counters), unique by `(group, name)`; run-level only
  */
final case class Provenance(
    schemaVersion: Int,
    runId: RunId,
    datasetId: String,
    manifestVersion: Option[String],
    manifestChecksum: Option[String],
    configHash: String,
    stage: String,
    gitCommit: String,
    inputUris: Seq[String],
    outputUris: Seq[String],
    inputRecordCount: Long,
    outputRecordCount: Long,
    rejectedRecordCount: Long,
    rejectedRecordUris: Seq[String],
    counters: Seq[ProvenanceCounter]
) derives ReadWriter

object Provenance:
  private val Sha256Checksum = "^sha256:[0-9a-f]{64}$".r

  /** Never returned: [[create]] uses it only while collecting validation errors. */
  private val UnmintedRunId: RunId =
    RunId.parse("run:" + "0" * 32).fold(e => throw IllegalStateException(e.toString), identity)

  /** Builds a current-version provenance with its run ID computed from the identifying fields. */
  def create(
      datasetId: String,
      manifestVersion: Option[String],
      manifestChecksum: Option[String],
      configHash: String,
      stage: String,
      gitCommit: String,
      inputUris: Seq[String],
      outputUris: Seq[String],
      inputRecordCount: Long,
      outputRecordCount: Long,
      rejectedRecordCount: Long,
      rejectedRecordUris: Seq[String],
      counters: Seq[ProvenanceCounter]
  ): Either[List[CoreError], Provenance] =
    // When the run ID cannot be minted (bad commit or config hash), the record is still built
    // with an unminted placeholder so that validation reports every fault at once; the rules
    // report the commit / config-hash error and skip the run-ID comparison, so it never leaks.
    val runId = StableIds
      .runId(stage, gitCommit, datasetId, manifestVersion, manifestChecksum, configHash, inputUris)
      .getOrElse(UnmintedRunId)
    val p = Provenance(
      SchemaVersions.Provenance.current,
      runId,
      datasetId,
      manifestVersion,
      manifestChecksum,
      configHash,
      stage,
      gitCommit,
      inputUris,
      outputUris,
      inputRecordCount,
      outputRecordCount,
      rejectedRecordCount,
      rejectedRecordUris,
      counters
    )
    contract.validate(p) match
      case Nil => Right(p)
      case errors => Left(errors)

  private def rules(p: Provenance): List[CoreError] =
    val manifest =
      (p.manifestVersion, p.manifestChecksum) match
        case (None, None) =>
          List(CoreError.InvalidField("manifestVersion", "manifest version or checksum required"))
        case (v, c) =>
          v.toList.flatMap(s =>
            Checks.nonBlank("manifestVersion", s) ++ Checks.wellFormed("manifestVersion", s)
          ) ++
            c.toList.flatMap { cs =>
              if Sha256Checksum.matches(cs) then Nil
              else List(CoreError.InvalidField("manifestChecksum", "expected sha256:<64 hex>"))
            }
    val commit =
      if StableIds.isGitCommit(p.gitCommit) then Nil
      else List(CoreError.InvalidField("gitCommit", "expected 40 lowercase hex characters"))
    val rejected =
      if p.rejectedRecordCount > 0 && p.rejectedRecordUris.isEmpty then
        List(
          CoreError.InvalidField("rejectedRecordUris", "required when rejectedRecordCount > 0")
        )
      else Nil
    val counters = p.counters.toList.flatMap { c =>
      Checks.nonBlank("counters.group", c.group) ++ Checks.nonBlank("counters.name", c.name) ++
        Checks.nonNegative(s"counters.${c.group}.${c.name}", c.value)
    } ++ Checks.distinct("counters", p.counters.map(c => s"${c.group}/${c.name}"))
    val config =
      if StableHash.isSha256Ref(p.configHash) then Nil
      else List(CoreError.InvalidField("configHash", "expected sha256:<64 lowercase hex>"))
    // A run ID can only be recomputed from a valid commit and config hash; when either is bad
    // the error above already rejects the record and the comparison is skipped.
    val runIdCheck = StableIds
      .runId(
        p.stage,
        p.gitCommit,
        p.datasetId,
        p.manifestVersion,
        p.manifestChecksum,
        p.configHash,
        p.inputUris
      )
      .fold(_ => Nil, expected => Checks.sameId("runId", expected.value, p.runId.value))
    Checks.nonBlank("datasetId", p.datasetId) ++ Checks.wellFormed("datasetId", p.datasetId) ++
      manifest ++ Checks.nonBlank("stage", p.stage) ++ Checks.wellFormed("stage", p.stage) ++
      commit ++ config ++
      Checks.nonEmpty("inputUris", p.inputUris) ++ p.inputUris.toList.flatMap(
        Checks.uri("inputUris", _)
      ) ++
      Checks.nonEmpty("outputUris", p.outputUris) ++
      p.outputUris.toList.flatMap(Checks.uri("outputUris", _)) ++
      p.rejectedRecordUris.toList.flatMap(Checks.uri("rejectedRecordUris", _)) ++
      Checks.nonNegative("inputRecordCount", p.inputRecordCount) ++
      Checks.nonNegative("outputRecordCount", p.outputRecordCount) ++
      Checks.nonNegative("rejectedRecordCount", p.rejectedRecordCount) ++ rejected ++ counters ++
      runIdCheck

  given contract: RecordContract[Provenance] =
    RecordContract.of[Provenance]("Provenance", SchemaVersions.Provenance, provenance = false)(
      _.schemaVersion
    )(rules)

/** An inclusive range of publication years. Rejects `startYear > endYear`. Versioned by its
  * enclosing record.
  */
final case class TimeWindow(startYear: Int, endYear: Int) derives ReadWriter:
  def contains(year: Int): Boolean = startYear <= year && year <= endYear

object TimeWindow:
  def of(startYear: Int, endYear: Int): Either[CoreError, TimeWindow] =
    check(TimeWindow(startYear, endYear)).headOption.toLeft(TimeWindow(startYear, endYear))

  def check(w: TimeWindow): List[CoreError] =
    if w.startYear > w.endYear then List(CoreError.InvalidTimeWindow(w.startYear, w.endYear))
    else Nil
