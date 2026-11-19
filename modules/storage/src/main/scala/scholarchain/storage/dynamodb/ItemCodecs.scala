package scholarchain.storage.dynamodb

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, Wire}
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{AttrValue, Item}

import java.time.Instant

/** Item codecs. Core records (RunLedgerEntry, ArtifactRecord, EvidenceBundle, AnswerClaim) are
  * stored as their validated core wire JSON in `payload`, next to the key and index attributes; a
  * decode re-runs the full core validation ([[Wire.decode]]) and checks that the key attributes
  * agree with the payload. Storage-level records are stored as typed attributes.
  */
object ItemCodecs:
  import AttrValue.*

  val Payload = "payload"
  val SchemaVersion = "schemaVersion"

  private def invalid(t: String, reasons: String*) = StorageError.InvalidRecord(t, reasons.toList)

  private def encodeCore[A](a: A, keys: Map[String, AttrValue], version: Int)(using
      c: RecordContract[A]
  ): Either[StorageError, Item] =
    Wire
      .encodeValidated(a)
      .left
      .map(StorageError.fromCore(c.recordType, _))
      .map(json => Item.withHash(keys + (Payload -> S(json)) + (SchemaVersion -> num(version))))

  private def decodeCore[A](item: Item)(using c: RecordContract[A]): Either[StorageError, A] =
    item
      .string(Payload)
      .toRight(invalid(c.recordType, "payload attribute is missing"))
      .flatMap(json => Wire.decode[A](json).left.map(StorageError.fromCore(c.recordType, _)))

  private def agree(
      t: String,
      item: Item,
      expected: Map[String, String]
  ): Either[StorageError, Unit] =
    val bad = expected.collect { case (k, v) if !item.string(k).contains(v) => k }
    if bad.isEmpty then Right(())
    else
      Left(invalid(t, s"key attributes disagree with payload: ${bad.toList.sorted.mkString(", ")}"))

  // ---- RunLedger ------------------------------------------------------------------------

  /** A fixed-width, sortable key of an instant: 13-digit zero-padded epoch milliseconds. ISO text
    * is not sortable as a string (`...00Z` sorts after `...00.5Z`), this is.
    */
  def instantKey(iso: String): String = f"${Instant.parse(iso).toEpochMilli}%013d"
  def instantKey(i: Instant): String = f"${i.toEpochMilli}%013d"

  def runLedger(e: RunLedgerEntry): Either[StorageError, Item] =
    val key =
      try Right(instantKey(e.startedAt))
      catch
        case _: java.time.format.DateTimeParseException =>
          Left(invalid("RunLedgerEntry", "startedAt is not an instant"))
    key.flatMap(k =>
      encodeCore(
        e,
        Map(
          "runId" -> S(e.runId.value),
          "stage" -> S(e.stage),
          "status" -> S(e.status.wire),
          "startedAt" -> S(e.startedAt),
          "startedKey" -> S(k)
        ),
        e.schemaVersion
      )
    )

  def runLedger(item: Item): Either[StorageError, RunLedgerEntry] =
    for
      e <- decodeCore[RunLedgerEntry](item)
      _ <- agree(
        "RunLedgerEntry",
        item,
        Map("runId" -> e.runId.value, "status" -> e.status.wire, "stage" -> e.stage)
      )
    yield e

  // ---- ArtifactRegistry -----------------------------------------------------------------

  /** `runStartedAt` is the start instant of the producing run (from its ledger entry); it orders
    * the versions of an artifact name (`artifactName-runStartedKey-index`). It is not content: a
    * restarted run re-registers the same artifact with its new start time.
    */
  def artifact(a: ArtifactRecord, runStartedAt: Instant): Either[StorageError, Item] =
    encodeCore(
      a,
      Map(
        "artifactName" -> S(a.artifactName),
        "runId" -> S(a.runId.value),
        "runStartedKey" -> S(instantKey(runStartedAt))
      ),
      a.schemaVersion
    )

  def artifact(item: Item): Either[StorageError, ArtifactRecord] =
    for
      a <- decodeCore[ArtifactRecord](item)
      _ <- agree(
        "ArtifactRecord",
        item,
        Map("artifactName" -> a.artifactName, "runId" -> a.runId.value)
      )
    yield a

  // ---- EvidenceBundle and SUPPORTED_BY --------------------------------------------------

  val BundleRecordKey = "BUNDLE"
  def claimRecordKey(c: ClaimId): String = s"CLAIM#${c.value}"

  def bundle(b: EvidenceBundle): Either[StorageError, Item] =
    encodeCore(
      b,
      Map(
        "bundleId" -> S(b.bundleId.value),
        "recordKey" -> S(BundleRecordKey),
        "evidenceIds" -> strings(b.items.map(_.evidenceId.value).sorted)
      ),
      b.schemaVersion
    )

  def bundle(item: Item): Either[StorageError, EvidenceBundle] =
    for
      b <- decodeCore[EvidenceBundle](item)
      _ <- agree(
        "EvidenceBundle",
        item,
        Map("bundleId" -> b.bundleId.value, "recordKey" -> BundleRecordKey)
      )
    yield b

  val PayloadUri = "payloadUri"
  val PayloadSha256 = "payloadSha256"

  /** The overflow form of a bundle too large for one item: the validated wire JSON lives in S3, and
    * the item holds its URI and SHA-256 (plus the keys and evidence IDs).
    */
  def bundleOverflow(b: EvidenceBundle, uri: String, json: String): Item =
    Item.withHash(
      Map(
        "bundleId" -> S(b.bundleId.value),
        "recordKey" -> S(BundleRecordKey),
        "evidenceIds" -> strings(b.items.map(_.evidenceId.value).sorted),
        PayloadUri -> S(uri),
        PayloadSha256 -> S(scholarchain.storage.Sha256.ofText(json)),
        SchemaVersion -> num(b.schemaVersion)
      )
    )

  /** Decodes an overflow bundle from the fetched JSON, checking its hash and the key attributes. */
  def bundleFromOverflow(item: Item, json: String): Either[StorageError, EvidenceBundle] =
    val t = "EvidenceBundle"
    if !item.string(PayloadSha256).contains(scholarchain.storage.Sha256.ofText(json)) then
      Left(invalid(t, "overflow payload hash differs from payloadSha256"))
    else
      for
        b <- Wire.decode[EvidenceBundle](json).left.map(StorageError.fromCore(t, _))
        _ <- agree(t, item, Map("bundleId" -> b.bundleId.value, "recordKey" -> BundleRecordKey))
      yield b

  def encodeBundleJson(b: EvidenceBundle): Either[StorageError, String] =
    Wire.encodeValidated(b).left.map(StorageError.fromCore("EvidenceBundle", _))

  /** A SUPPORTED_BY record: one claim of an answer and the evidence IDs (in `bundleId`) that support
    * it. The claim ID (`clm:`) and evidence IDs (`evd:`) are runtime IDs, so this lives here and is
    * never a Neptune edge.
    */
  def claimSupport(bundleId: BundleId, c: AnswerClaim): Either[StorageError, Item] =
    encodeCore(
      c,
      Map(
        "bundleId" -> S(bundleId.value),
        "recordKey" -> S(claimRecordKey(c.claimId)),
        "claimId" -> S(c.claimId.value),
        "edgeType" -> S(EdgeType.SupportedBy.wire),
        "evidenceIds" -> strings(c.evidenceIds.map(_.value).sorted)
      ),
      c.schemaVersion
    )

  def claimSupport(item: Item): Either[StorageError, AnswerClaim] =
    for
      c <- decodeCore[AnswerClaim](item)
      _ <- agree(
        "AnswerClaim",
        item,
        Map("claimId" -> c.claimId.value, "recordKey" -> claimRecordKey(c.claimId))
      )
    yield c

  // ---- QuerySession ---------------------------------------------------------------------

  def turnKey(turn: Int): String = f"TURN#$turn%06d"

  def querySessionTurn(t: QuerySessionTurn, ttlSeconds: Long): Either[StorageError, Item] =
    t.validate match
      case Nil =>
        val expires = Instant.parse(t.createdAt).getEpochSecond + ttlSeconds
        Right(
          Item.withHash(
            Map(
              "sessionId" -> S(t.sessionId),
              "turnKey" -> S(turnKey(t.turn)),
              "turn" -> num(t.turn),
              "createdAt" -> S(t.createdAt),
              "question" -> S(t.question),
              "expiresAt" -> num(expires)
            ) ++ t.bundleId.map(b => "bundleId" -> S(b.value)) ++ t.answerText.map(a =>
              "answerText" -> S(a)
            )
          )
        )
      case errors => Left(invalid("QuerySessionTurn", errors*))

  def querySessionTurn(item: Item): Either[StorageError, QuerySessionTurn] =
    val t = "QuerySessionTurn"
    for
      sid <- item.string("sessionId").toRight(invalid(t, "sessionId missing"))
      turn <- item.long("turn").map(_.toInt).toRight(invalid(t, "turn missing"))
      created <- item.string("createdAt").toRight(invalid(t, "createdAt missing"))
      q <- item.string("question").toRight(invalid(t, "question missing"))
      bundle <- item.string("bundleId") match
        case None => Right(None)
        case Some(b) => BundleId.parse(b).map(Some(_)).left.map(e => invalid(t, e.toString))
      rec = QuerySessionTurn(sid, turn, created, q, bundle, item.string("answerText"))
      _ <- rec.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield rec

  // ---- EntityLinkCache ------------------------------------------------------------------

  def entityLink(l: EntityLink): Either[StorageError, Item] =
    Checks.token("resolution", l.resolution) match
      case Nil =>
        Right(
          Item.withHash(
            Map(
              "mentionId" -> S(l.mentionId.value),
              "researcherId" -> S(l.researcherId.value),
              "workId" -> S(l.workId.value),
              "edgeId" -> S(l.edgeId.value),
              "edgeType" -> S(EdgeType.ResolvesTo.wire),
              "resolution" -> S(l.resolution),
              "sourceRunId" -> S(l.sourceRunId.value),
              Item.VersionAttr -> num(l.dataVersion)
            )
          )
        )
      case errors => Left(invalid("EntityLink", errors.map(_.toString)*))

  private def id[A](
      t: String,
      item: Item,
      name: String,
      parse: String => Either[scholarchain.core.CoreError, A]
  ) =
    item
      .string(name)
      .toRight(invalid(t, s"$name missing"))
      .flatMap(s => parse(s).left.map(e => invalid(t, e.toString)))

  def entityLink(item: Item): Either[StorageError, EntityLink] =
    val t = "EntityLink"
    for
      m <- id(t, item, "mentionId", MentionId.parse)
      r <- id(t, item, "researcherId", ResearcherId.parse)
      w <- id(t, item, "workId", WorkId.parse)
      e <- id(t, item, "edgeId", EdgeId.parse)
      run <- id(t, item, "sourceRunId", RunId.parse)
      res <- item.string("resolution").toRight(invalid(t, "resolution missing"))
      v <- item.long(Item.VersionAttr).toRight(invalid(t, "dataVersion missing"))
    yield EntityLink(m, r, w, e, res, run, v)

  // ---- ResearcherMetricCache ------------------------------------------------------------

  def windowKey(w: TimeWindow): String = s"W#${w.startYear}-${w.endYear}"

  def researcherMetric(m: ResearcherMetricItem): Either[StorageError, Item] =
    // DynamoDB's number range is narrower than Double's: refuse, never throw from num(Double).
    val numberErrors = Seq(
      "averageCoauthorsPerPaper" -> m.averageCoauthorsPerPaper,
      "weightedDegree" -> m.weightedDegree
    ).flatMap((n, d) => AttrValue.checkDouble(d).left.toSeq.map(e => s"$n: $e"))
    m.validate.map(_.toString) ++ numberErrors match
      case Nil =>
        Right(
          Item.withHash(
            Map(
              "researcherId" -> S(m.researcherId.value),
              "windowKey" -> S(windowKey(m.window)),
              "windowStart" -> num(m.window.startYear),
              "windowEnd" -> num(m.window.endYear),
              "publicationCount" -> num(m.publicationCount),
              "distinctCoauthorCount" -> num(m.distinctCoauthorCount),
              "totalCoauthorOccurrences" -> num(m.totalCoauthorOccurrences),
              "averageCoauthorsPerPaper" -> num(m.averageCoauthorsPerPaper),
              "maximumCoauthorsOnOnePaper" -> num(m.maximumCoauthorsOnOnePaper),
              "maximumTeamWorkCount" -> num(m.maximumTeamWorkCount),
              "maximumTeamWorkIds" -> strings(m.maximumTeamWorkIds.map(_.value)),
              "weightedDegree" -> num(m.weightedDegree),
              "componentId" -> S(m.componentId),
              "componentSize" -> num(m.componentSize),
              "coreContractViolation" -> Bool(m.coreContractViolation),
              "flaggedResearcherCount" -> num(m.flaggedResearcherCount),
              "sourceRunId" -> S(m.sourceRunId.value),
              Item.VersionAttr -> num(m.dataVersion)
            ) ++ m.maximumTeamWorksUri.map(u => "maximumTeamWorksUri" -> S(u)) ++
              m.coreness.map(c => "coreness" -> num(c)) ++ m.communityId.map(c =>
                "communityId" -> S(c)
              )
          )
        )
      case errors => Left(invalid("ResearcherMetricItem", errors*))

  def researcherMetric(item: Item): Either[StorageError, ResearcherMetricItem] =
    val t = "ResearcherMetricItem"
    def l(n: String) = item.long(n).toRight(invalid(t, s"$n missing"))
    def d(n: String) = item.double(n).toRight(invalid(t, s"$n missing"))
    for
      r <- id(t, item, "researcherId", ResearcherId.parse)
      ws <- l("windowStart")
      we <- l("windowEnd")
      pc <- l("publicationCount")
      dc <- l("distinctCoauthorCount")
      tc <- l("totalCoauthorOccurrences")
      avg <- d("averageCoauthorsPerPaper")
      maxC <- l("maximumCoauthorsOnOnePaper")
      mtc <- l("maximumTeamWorkCount")
      ids <- item.strings("maximumTeamWorkIds").toRight(invalid(t, "maximumTeamWorkIds missing"))
      works <- ids.foldLeft[Either[StorageError, Vector[WorkId]]](Right(Vector.empty)) { (acc, s) =>
        acc.flatMap(v => WorkId.parse(s).map(v :+ _).left.map(e => invalid(t, e.toString)))
      }
      wd <- d("weightedDegree")
      comp <- item.string("componentId").toRight(invalid(t, "componentId missing"))
      cs <- l("componentSize")
      ccv <- item.bool("coreContractViolation").toRight(invalid(t, "coreContractViolation missing"))
      frc <- l("flaggedResearcherCount")
      run <- id(t, item, "sourceRunId", RunId.parse)
      v <- l(Item.VersionAttr)
      rec = ResearcherMetricItem(
        r,
        TimeWindow(ws.toInt, we.toInt),
        pc,
        dc,
        tc,
        avg,
        maxC.toInt,
        mtc,
        works,
        item.string("maximumTeamWorksUri"),
        wd,
        comp,
        cs,
        item.long("coreness").map(_.toInt),
        item.string("communityId"),
        ccv,
        frc,
        run,
        v
      )
      _ <- rec.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield rec
