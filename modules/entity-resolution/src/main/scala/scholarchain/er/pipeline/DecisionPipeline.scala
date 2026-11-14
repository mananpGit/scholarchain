package scholarchain.er.pipeline

import scholarchain.core.ids.StableRef
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.er.cluster.{EdgeCategory, EdgeSet}
import scholarchain.er.decision.{DecisionEngine, DecisionFactory, Verdict}
import scholarchain.er.exact.{
  ExactIdResolution,
  ExactPair,
  MentionIdentifiers,
  SourceIdentifierIndex
}
import scholarchain.er.features.{FeatureCatalog, PairInputs}
import scholarchain.er.io.{JsonLines, Tsv}
import scholarchain.er.llm.*
import scholarchain.er.policy.{
  IdentifierPolicy,
  LoadedPolicy,
  MatchPath,
  PolicyConfig,
  ResolutionKind
}
import scholarchain.er.review.*

import java.io.BufferedWriter
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.util.concurrent.{ConcurrentHashMap, ConcurrentLinkedQueue, Executors, TimeUnit}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Command-line arguments of the decision pipeline. */
final case class PipelineArgs(
    runDir: Path,
    outDir: Path,
    evidenceDir: Path,
    gitCommit: String,
    gitDirty: Boolean,
    decidedAt: String,
    parallelism: Int,
    checksumsFile: Option[Path],
    limitPerPart: Option[Long],
    skipRecall: Boolean,
    freezeQueue: Boolean = true
)

object PipelineArgs:
  def parse(args: Seq[String]): Either[String, PipelineArgs] =
    val m = args
      .grouped(2)
      .collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }
      .toMap
    def req(k: String) = m.get(k).toRight(s"missing --$k")
    for
      run <- req("run-dir")
      out <- req("out-dir")
      commit <- req("git-commit")
      decided <- req("decided-at")
    yield PipelineArgs(
      runDir = Paths.get(run).toAbsolutePath.normalize,
      outDir = Paths.get(out).toAbsolutePath.normalize,
      evidenceDir =
        Paths.get(m.getOrElse("evidence-dir", out + "/phase-05-evidence")).toAbsolutePath.normalize,
      gitCommit = commit,
      gitDirty = m.get("git-dirty").contains("true"),
      decidedAt = decided,
      parallelism = m.get("parallelism").map(_.toInt).getOrElse(8),
      checksumsFile = m.get("checksums").map(Paths.get(_).toAbsolutePath.normalize),
      limitPerPart = m.get("limit-per-part").map(_.toLong),
      skipRecall = m.get("skip-recall").contains("true"),
      freezeQueue = !m.get("freeze-queue").contains("false")
    )

/** The entity-resolution decision stage over one Hadoop run directory (er-policy-v2).
  *
  * Order of work (also the order of the match-path metrics):
  *   1. exact identifiers before blocking: J04b groups, cross-checked against the identifiers on
  *      the source mention records, are resolved into ACCEPTED, REJECTED (same record), and
  *      CONFLICT pairs and exact clusters before any candidate is read;
  *   2. every `MatchCandidate` runs the ordered policy (same-record rule, exact clusters and
  *      candidate identifiers, deterministic rules, probabilistic score, bounded LLM band);
  *   3. work candidates that share one DOI-anchored work ID pair are merged into one decision;
  *   4. clusters are formed from ACCEPTED decisions under cannot-link constraints.
  *
  * Outputs (under `<out-dir>/er-run/run=<run id>/`): `decisions/{accepted,rejected,unresolved,conflict}`
  * as core `MatchDecision` JSON Lines (gzip) each with a `_provenance.json` sidecar, the identifier
  * conflict report, the resolved-entity dataset, the frozen review queue, the adjudication cache,
  * and metrics.
  */
object DecisionPipeline:
  val Stage: String = "ER01-MatchDecision"
  val Sets: Seq[MatchOutcome] = Seq(
    MatchOutcome.Accepted,
    MatchOutcome.Rejected,
    MatchOutcome.Unresolved,
    MatchOutcome.Conflict
  )
  def setName(o: MatchOutcome): String = o.wire.toLowerCase(java.util.Locale.ROOT)

  def main(args: Array[String]): Unit =
    PipelineArgs.parse(args.toSeq) match
      case Left(err) =>
        System.err.println(s"usage error: $err")
        sys.exit(2)
      case Right(a) =>
        PolicyConfig.load() match
          case Left(err) =>
            System.err.println(s"policy error: $err")
            sys.exit(3)
          case Right(policy) =>
            val code = run(a, policy, FakeLlmClient(), msg => println(s"[er] $msg"))
            sys.exit(code)

  private final case class WorkItem(
      candidateId: String,
      left: RecordRef,
      right: RecordRef,
      verdict: Verdict
  )

  /** An ACCEPTED exact-identifier work decision, kept to report whether clustering honoured it. */
  final case class ExactWorkAccept(
      decisionId: String,
      left: RecordRef,
      right: RecordRef,
      leftDoi: String,
      rightDoi: String,
      sharedDoi: String
  )

  val ClusterBlockedColumns: Seq[String] = Seq(
    "pair_id",
    "left_record_id",
    "left_source_record",
    "right_record_id",
    "right_source_record",
    "left_primary_doi",
    "right_primary_doi",
    "shared_j04b_doi",
    "decision_outcome",
    "cluster_status",
    "reason",
    "left_cluster_id",
    "right_cluster_id"
  )

  /** The ACCEPTED exact-identifier work decisions whose two records end in different clusters
    * because a cluster constraint wins over the decision (human decision, Phase 5 repair round:
    * the clustering rule wins; the decision record itself is unchanged). The reason is the
    * constraint the two primary DOIs trip: two different non-arXiv DOIs, two different arXiv
    * DOIs, or another constraint.
    */
  def clusterBlockedAccepts(
      accepts: Seq[ExactWorkAccept],
      clusterIdOf: String => Option[String],
      arxivPrefix: String
  ): Seq[Seq[String]] =
    accepts.sortBy(a => (a.sharedDoi, a.decisionId)).flatMap { a =>
      (clusterIdOf(a.left.recordId.value), clusterIdOf(a.right.recordId.value)) match
        case (Some(lc), Some(rc)) if lc != rc =>
          val (l, r) = (a.leftDoi, a.rightDoi)
          val differ = l.nonEmpty && r.nonEmpty && l != r
          val reason =
            if differ && !l.startsWith(arxivPrefix) && !r.startsWith(arxivPrefix) then
              "publisher-doi-differs"
            else if differ && l.startsWith(arxivPrefix) && r.startsWith(arxivPrefix) then
              "arxiv-doi-differs"
            else "other-cluster-constraint"
          Some(
            Seq(
              a.decisionId,
              a.left.recordId.value,
              s"${a.left.source.wire}:${a.left.sourceKey}",
              a.right.recordId.value,
              s"${a.right.source.wire}:${a.right.sourceKey}",
              l,
              r,
              a.sharedDoi,
              MatchOutcome.Accepted.wire,
              "cluster-blocked",
              reason,
              lc,
              rc
            )
          )
        case _ => None
    }

  private final class SetWriters(dir: Path, part: String):
    private val writers = mutable.HashMap.empty[MatchOutcome, BufferedWriter]
    def write(o: MatchOutcome, json: String): Unit =
      val w = writers.getOrElseUpdate(
        o,
        JsonLines.writer(dir.resolve(setName(o)).resolve(s"$part.jsonl.gz"))
      )
      w.write(json)
      w.write('\n')
    def close(): Unit = writers.values.foreach(_.close())

  /** Per-worker collectors: decision files, review sampler, and cluster edges. */
  private final class Sink(dir: Path, part: String, val sampler: StratifiedSampler):
    val writers = SetWriters(dir, part)
    val researcherEdges = EdgeSet()
    val workEdges = EdgeSet()
    def edges(k: ResolutionKind): EdgeSet =
      if k == ResolutionKind.Work then workEdges else researcherEdges

  def sha256File(p: Path): String = scholarchain.er.io.Digest.sha256File(p)

  /** `p` as an absolute path with its longest existing prefix resolved through symbolic links. */
  private def canonical(p: Path): Path =
    val abs = p.toAbsolutePath.normalize
    @annotation.tailrec
    def split(x: Path, rest: List[Path]): Path =
      if Files.exists(x) then rest.foldLeft(x.toRealPath())(_.resolve(_))
      else
        Option(x.getParent) match
          case Some(parent) => split(parent, x.getFileName :: rest)
          case None => abs
    split(abs, Nil)

  /** Whether the evidence folder is the run's review-queue folder, sits inside it, or contains it
    * (path components, after resolving symbolic links of the existing parts).
    */
  def evidenceOverlapsQueue(evidenceDir: Path, reviewDir: Path): Boolean =
    val e = canonical(evidenceDir)
    val q = canonical(reviewDir)
    e.startsWith(q) || q.startsWith(e)

  private def num(x: Long): ujson.Num = ujson.Num(x.toDouble)

  private def category(v: Verdict): EdgeCategory = v.path match
    case MatchPath.ExactId => EdgeCategory.ExactId
    case MatchPath.DeterministicBibliographic =>
      if v.reasonCodes.contains("dblp-person-key-agree") then EdgeCategory.DblpKey
      else EdgeCategory.Deterministic
    case MatchPath.Probabilistic => EdgeCategory.Probabilistic
    case MatchPath.LlmAdjudicated => EdgeCategory.Llm

  private def resource(name: String): Option[Array[Byte]] =
    Option(getClass.getClassLoader.getResourceAsStream(name)).map { in =>
      try in.readAllBytes()
      finally in.close()
    }

  /** Runs the stage; returns a process exit code (0 on success). */
  def run(a: PipelineArgs, loaded: LoadedPolicy, client: LlmClient, log: String => Unit): Int =
    val started = System.nanoTime()
    val policy = loaded.config
    val layout = RunLayout(a.runDir)
    val stats = Stats()
    val candidateParts = layout.candidates
    val exactParts = layout.exactMatches
    if candidateParts.isEmpty || exactParts.isEmpty then
      log(s"no MatchCandidate or ExactIdentifierMatch parts under ${a.runDir}")
      return 4

    // ---- provenance inputs ----
    val sidecars =
      (candidateParts.headOption.toSeq ++ exactParts.headOption).flatMap(layout.sidecar)
    val upstream = sidecars.flatMap { s =>
      Wire.decode[Provenance](new String(Files.readAllBytes(s), UTF_8)).toOption
    }
    if upstream.size != sidecars.size || upstream.isEmpty then
      log("upstream _provenance.json missing or invalid; refusing to run without provenance")
      return 5
    val datasetId = upstream.flatMap(_.datasetId.split('+')).distinct.sorted.mkString("+")
    val manifestVersion = upstream.flatMap(_.manifestVersion).headOption
    val manifestChecksum = upstream.flatMap(_.manifestChecksum).headOption
    val sideParts =
      layout.works ++ layout.mentions ++ layout.venues ++ layout.citations ++ layout.attributes
    val recallParts =
      if a.skipRecall then Nil
      else
        layout.primaryOversize ++ layout.fallbackOversize ++ layout.primaryBlockKeys ++ layout.fallbackBlockKeys
    val inputFiles = candidateParts ++ exactParts ++ sideParts ++ recallParts
    val inputDirs = inputFiles.map(_.getParent).distinct.sorted
    val inputUris = inputDirs.map(RunLayout.uri)
    val runParams = Map(
      "scholarchain.entity-resolution.llm.model-version" -> client.modelVersion,
      "scholarchain.entity-resolution.llm.prompt-version" -> policy.llm.promptVersion,
      "scholarchain.entity-resolution.review.queue-version" -> ReviewQueue.Version,
      "scholarchain.entity-resolution.review.split-seed" -> ReviewQueue.SplitSeed.toString,
      "scholarchain.entity-resolution.limit-per-part" -> a.limitPerPart.fold("none")(_.toString)
    )
    val configHash = loaded.configHash(runParams)
    def provenance(
        outputs: Seq[String],
        in: Long,
        out: Long,
        rej: Long,
        rejUris: Seq[String],
        counters: Seq[ProvenanceCounter]
    ) =
      Provenance.create(
        datasetId,
        manifestVersion,
        manifestChecksum,
        configHash,
        Stage,
        a.gitCommit,
        inputUris,
        outputs,
        in,
        out,
        rej,
        rejUris,
        counters
      )
    val probe = provenance(Seq(RunLayout.uri(a.outDir)), 0, 0, 0, Nil, Nil) match
      case Left(errs) =>
        log(s"cannot build provenance: $errs")
        return 6
      case Right(p) => p
    val runHex = probe.runId.value.stripPrefix("run:")
    val runRoot = a.outDir.resolve("er-run").resolve(s"run=$runHex")
    val decisionsDir = runRoot.resolve("decisions")
    // Refused before any write: the run rewrites its own review-queue folder, so an evidence folder
    // that is that folder (or inside it, or contains it) would have its staged files truncated.
    if evidenceOverlapsQueue(a.evidenceDir, runRoot.resolve("review-queue")) then
      log(
        s"evidence folder ${a.evidenceDir} overlaps the run's review-queue folder " +
          s"${runRoot.resolve("review-queue")}; refusing to run (choose another --evidence-dir)"
      )
      return 7
    Files.createDirectories(runRoot)
    log(s"run ${probe.runId.value} -> $runRoot")

    // Input checksums from the hadoop run's checksum list (not recomputed over 50 GB).
    val checksumsFile = a.checksumsFile.getOrElse(
      a.runDir.getParent.resolve(s"checksums-${a.runDir.getFileName}.txt")
    )
    val checksumLines =
      if Files.isRegularFile(checksumsFile) then
        Files.readAllLines(checksumsFile, UTF_8).asScala.toSeq
      else Nil
    val byPath = checksumLines.flatMap { l =>
      l.split("\\s+", 2) match
        case Array(sha, path) => Some(path.trim -> sha)
        case _ => None
    }.toMap
    val usedRel = inputFiles.map(layout.relative)
    val matched = usedRel.flatMap(r => byPath.get(r).map(s => s"$s  $r"))
    val inputDigest = scholarchain.core.ids.StableHash.textSha256(matched.sorted.mkString("\n"))

    // Embedded provenance per (set, input count), shared by many decisions.
    val embedded = ConcurrentHashMap[(MatchOutcome, Long), Provenance]()
    def embeddedFor(o: MatchOutcome, n: Long): Provenance =
      embedded.computeIfAbsent(
        (o, n),
        _ =>
          provenance(
            Seq(RunLayout.uri(decisionsDir.resolve(setName(o)))),
            math.max(1L, n),
            1L,
            0L,
            Nil,
            Nil
          )
            .fold(e => throw IllegalStateException(e.toString), identity)
      )

    // ---- side information ----
    val side = SideIndex.load(
      layout.works,
      layout.mentions,
      layout.venues,
      layout.citations,
      log,
      layout.attributes
    )
    side.counts.foreach((k, v) => stats.inc(s"side/$k", v))
    val researchers = NodeIndex(side.mentionIds)
    val workNodes = NodeIndex(side.workIds)
    def nodes(k: ResolutionKind) = if k == ResolutionKind.Work then workNodes else researchers

    // ---- exact identifiers first, before blocking ----
    val groups = Vector.newBuilder[ExactIdentifierMatch]
    exactParts.foreach { p =>
      JsonLines.foreachLine(p) { (line, _) =>
        Wire.decode[ExactIdentifierMatch](line) match
          case Right(g) =>
            stats.inc("input/exact-groups-read")
            stats.inc(
              s"input/exact-groups/${g.entityKind.wire}/${g.identifierType.wire}/${g.outcome.wire}"
            )
            groups += g
          case Left(_) => stats.inc("input/exact-groups-rejected")
      }
    }
    val j04b = groups.result()
    val supplement = SourceIdentifierIndex.supplement(
      j04b,
      side.mentionEntries.flatMap { (id, m) =>
        StableRef.parse(id).toOption.map { ref =>
          MentionIdentifiers(
            RecordRef(ref, m.source, m.sourceWorkKey),
            m.orcid,
            m.sourceAuthorKey.filter(_ => m.source == SourceType.OpenAlex)
          )
        }
      }
    )
    supplement.counts.foreach((k, v) => stats.inc(s"exact/$k", v))
    val exactGroups = supplement.groups
    val exact = ExactIdResolution(
      exactGroups,
      policy.policyVersion,
      sameRecordRule = policy.deterministic.sameRecordCoauthorsReject
    )
    stats.inc("exact/single-record-groups", exact.skippedSingleRecordGroups)
    stats.inc("exact/same-record-groups", exact.sameRecordGroups)
    stats.inc("exact/same-record-members", exact.sameRecordMembers)
    stats.inc("exact/accepted-held-back-by-conflict", exact.acceptedHeldBackByConflict)
    stats.inc("exact/accepted-held-back-already-conflict", exact.acceptedHeldBackAlreadyConflict)
    log(
      s"exact identifiers: ${exactGroups.size} groups -> ${exact.pairs.size} pair decisions, ${exact.conflicts.size} conflicts"
    )
    val engine = DecisionEngine(policy, side, exact.view)
    val exactPairKeys: Set[String] = exact.pairs.map(_.key).toSet
    val recall = if a.skipRecall then None else Some(BlockingRecall(exactGroups))
    recall.foreach(r => log(s"blocking recall: ${r.silver.size} silver ORCID pairs"))

    val cache = AdjudicationCache()
    val cacheFile = a.outDir.resolve("llm-cache").resolve("adjudications-v1.jsonl")
    cache.load(cacheFile)
    val adjudicator = Adjudicator(client, cache, policy.llm.promptVersion, policy.policyVersion)

    val seed = s"${ReviewQueue.Version}|${policy.policyVersion}"
    val quota: String => Int = s => Strata.byId.get(s).fold(0)(_.quota)
    val conflicts = ConcurrentLinkedQueue[ConflictEdge]()

    def kindOf(k: MatchEntityKind): ResolutionKind =
      ResolutionKind.of(k).getOrElse(ResolutionKind.Work)

    def llmBand(v: Verdict): Boolean =
      (v.path == MatchPath.Probabilistic || v.path == MatchPath.LlmAdjudicated) &&
        policy.thresholds.inLlmBand(v.score)

    def commonSurname(l: RecordRef, r: RecordRef): Boolean =
      Seq(l, r).exists(x =>
        side
          .mention(x)
          .flatMap(_.nameTokens.lastOption)
          .exists(s => side.surnameCount(s) >= ReviewQueue.CommonSurnameMin)
      )

    def emit(
        sink: Sink,
        kind: MatchEntityKind,
        cand: Option[String],
        l: RecordRef,
        r: RecordRef,
        v: Verdict,
        inputs: Long
    ): Option[String] =
      DecisionFactory.build(
        v,
        l.recordId,
        r.recordId,
        policy.policyVersion,
        a.decidedAt,
        embeddedFor(v.outcome, inputs)
      ) match
        case Left(errs) =>
          stats.inc("output/decision-build-failed")
          log(s"decision build failed for ${l.recordId.value} ${r.recordId.value}: $errs")
          None
        case Right(d) =>
          val k = kindOf(kind)
          sink.writers.write(v.outcome, Wire.encode(d))
          stats.inc(s"decisions/${k.wire}/${v.path.wire}/${v.outcome.wire}")
          v.reasonCodes.foreach(c => stats.inc(s"reason/${k.wire}/$c"))
          v.notes.foreach(n => stats.inc(s"evidence-guard/${k.wire}/$n"))
          v.counterfactuals.foreach { case (rule, (p0, o0)) =>
            stats.inc(
              s"rule-impact/$rule/${k.wire}/${p0.wire}:${o0.wire}->${v.path.wire}:${v.outcome.wire}"
            )
          }
          // Cluster edges.
          val ni = nodes(k)
          val (x, y) = (ni.idx(l.recordId.value), ni.idx(r.recordId.value))
          v.outcome match
            case MatchOutcome.Accepted =>
              sink.edges(k).accept(x, y, v.path.order, v.confidence, category(v))
            case MatchOutcome.Rejected => sink.edges(k).cannot(x, y)
            case MatchOutcome.Conflict =>
              sink.edges(k).cannot(x, y)
              conflicts.add(
                ConflictEdge(k, l.recordId.value, r.recordId.value, v.reasonCodes.mkString(";"))
              )
            case MatchOutcome.Unresolved => ()
          // Review sampling.
          val band = llmBand(v)
          val common =
            v.path == MatchPath.DeterministicBibliographic && v.outcome == MatchOutcome.Accepted &&
              k == ResolutionKind.ResearcherIdentity && commonSurname(l, r)
          val stratum = Strata.classify(
            StratumInput(k, v.path, v.outcome, v.reasonCodes, v.score, band, common)
          )
          sink.sampler.offer(
            stratum,
            d.decisionId.value,
            ReviewRow(
              d.decisionId.value,
              cand,
              k,
              v.path,
              v.outcome,
              v.score,
              v.confidence,
              policy.policyVersion,
              v.modelVersion,
              v.llm
                .flatMap(_.proposal.map(_.wire))
                .orElse(v.llm.map(t => if t.valid then "abstain" else "invalid")),
              band,
              l,
              r,
              v.reasonCodes,
              v.rulesFired,
              v.features
            )
          )
          Some(d.decisionId.value)

    val sinks = mutable.ArrayBuffer.empty[Sink]

    // Exact-identifier pair decisions.
    val workAudit = mutable.ArrayBuffer.empty[Seq[String]]
    val exactWorkAccepts = mutable.ArrayBuffer.empty[ExactWorkAccept]
    locally {
      val sink = Sink(decisionsDir, "part-x-00000", StratifiedSampler(seed, quota))
      exact.pairs.foreach { ep =>
        val p = PairInputs.bare(ep.entityKind, ep.left, ep.right)
        val v =
          if ep.sameRecord then
            engine.sameRecord(
              engine.explain(
                p,
                MatchOutcome.Accepted,
                MatchPath.ExactId,
                engine.IdentifierConfidence,
                ep.reasonCodes,
                ep.rulesFired
              )
            )
          else
            val conf =
              if ep.outcome == MatchOutcome.Accepted then engine.IdentifierConfidence else 0.0
            val v0 =
              engine.explain(p, ep.outcome, MatchPath.ExactId, conf, ep.reasonCodes, ep.rulesFired)
            if ep.outcome == MatchOutcome.Conflict then v0.copy(confidence = v0.score) else v0
        val decisionId = emit(sink, ep.entityKind, None, p.left, p.right, v, ep.groupSize.toLong)
        stats.inc(s"exact/pairs/${ep.entityKind.wire}/${ep.identifierType.wire}/${v.outcome.wire}")
        if ep.entityKind == MatchEntityKind.Work then
          val lw = side.work(p.left)
          val rw = side.work(p.right)
          if v.outcome == MatchOutcome.Accepted then
            decisionId.foreach { id =>
              exactWorkAccepts += ExactWorkAccept(
                id,
                p.left,
                p.right,
                lw.flatMap(_.doi).getOrElse(""),
                rw.flatMap(_.doi).getOrElse(""),
                ep.identifierValue
              )
            }
          def isPrimary(w: Option[scholarchain.er.features.WorkSide]) =
            w.flatMap(_.doi).contains(ep.identifierValue).toString
          workAudit += Seq(
            ep.identifierType.wire,
            ep.identifierValue,
            v.outcome.wire,
            p.left.recordId.value,
            s"${p.left.source.wire}:${p.left.sourceKey}",
            lw.flatMap(_.doi).getOrElse(""),
            isPrimary(lw),
            p.right.recordId.value,
            s"${p.right.source.wire}:${p.right.sourceKey}",
            rw.flatMap(_.doi).getOrElse(""),
            isPrimary(rw),
            v.features.get(FeatureCatalog.DoiAgreement).fold("absent")(ReviewQueue.format),
            v.features.get(FeatureCatalog.TitleSimilarity).fold("absent")(ReviewQueue.format)
          )
      }
      sink.writers.close()
      sinks += sink
    }

    // ---- candidates, one task per part file ----
    val workItems = ConcurrentHashMap[Int, Vector[WorkItem]]()
    val rejectedDir = runRoot.resolve("rejected-input")
    val nParts = candidateParts.size
    val budget = policy.llm.budgetPerRun
    def budgetFor(i: Int): Int = budget / nParts + (if i < budget % nParts then 1 else 0)
    val partSinks = ConcurrentHashMap[Int, Sink]()
    val pool = Executors.newFixedThreadPool(math.max(1, a.parallelism))
    val futures = candidateParts.zipWithIndex.map { (path, i) =>
      pool.submit(new Runnable:
        def run(): Unit =
          val part = f"part-c-$i%05d"
          val sink = Sink(decisionsDir, part, StratifiedSampler(seed, quota))
          val works = Vector.newBuilder[WorkItem]
          var left = budgetFor(i)
          var rejected: BufferedWriter = null
          var n = 0L
          def reject(reason: String, line: String): Unit =
            stats.inc("input/candidates-rejected")
            if rejected == null then
              rejected = JsonLines.writer(rejectedDir.resolve(s"$part.jsonl"))
            rejected.write(ujson.write(ujson.Obj("reason" -> reason.take(2000), "line" -> line)))
            rejected.write('\n')
          try
            val reader = JsonLines.reader(path)
            try
              var line = reader.readLine()
              while line != null && a.limitPerPart.forall(n < _) do
                if line.nonEmpty then
                  n += 1
                  stats.inc("input/candidates-read")
                  Wire.decode[MatchCandidate](line) match
                    case Left(errs) => reject(errs.map(_.toString).mkString("; "), line)
                    case Right(c)
                        if !policy.acceptedCandidateFeatureSetVersions
                          .contains(c.featureSetVersion) =>
                      stats.inc("input/candidates-unknown-feature-set")
                      reject(s"unsupported featureSetVersion ${c.featureSetVersion}", line)
                    case Right(c) =>
                      val kindWire = kindOf(c.entityKind).wire
                      stats.inc(s"input/candidates/$kindWire")
                      stats.inc(
                        s"input/candidates/$kindWire/source-pair/${c.categoricalFeatures.getOrElse("source_pair", "unknown")}"
                      )
                      recall.foreach(_.observe(c.left.recordId.value, c.right.recordId.value))
                      val p = PairInputs.of(c)
                      var v = engine.decide(p)
                      if v.llmEligible then
                        if left > 0 then
                          left -= 1
                          val trace = adjudicator.adjudicate(llmRequest(c, v, policy, side))
                          stats.inc("llm/calls")
                          stats.inc(if trace.valid then "llm/valid" else "llm/invalid")
                          if trace.cacheHit then stats.inc("llm/cache-hits")
                          trace.proposal.foreach(o => stats.inc(s"llm/proposal/${o.wire}"))
                          v = engine.applyLlm(v, trace, adjudicator.clientTrusted)
                        else
                          stats.inc(s"llm/budget-exhausted/$kindWire")
                          v = engine.budgetExhausted(v)
                      v.features.keys.foreach(f => stats.inc(s"feature-present/$kindWire/$f"))
                      if v.features.get(FeatureCatalog.YearMissing).contains(1.0) then
                        stats.inc(s"year-missing/$kindWire")
                      if v.features.get(FeatureCatalog.DblpPersonKeyAgreement).contains(1.0) then
                        def f(n: String) =
                          v.features.get(n).fold("absent")(x => if x == 1.0 then "1" else "0")
                        stats.inc(
                          s"diag/dblp-key-agree/orcid=${f(FeatureCatalog.OrcidAgreement)}" +
                            s"/ambiguous=${f(FeatureCatalog.NameAmbiguity)}/suffixed=${f(FeatureCatalog.DblpPersonKeySuffixed)}"
                        )
                      if v.features.get(FeatureCatalog.CitationEvidenceAvailable).contains(0.0) then
                        stats.inc(s"citation-evidence-absent/$kindWire")
                      if c.entityKind == MatchEntityKind.Work then diagnoseWork(v, p, stats, policy)
                      val key = ExactPair.key(c.left.recordId.value, c.right.recordId.value)
                      if exactPairKeys.contains(key) then
                        stats.inc(s"skipped/candidate-duplicate-of-exact-pair/$kindWire")
                        // A work candidate joined to an exact pair: audit which key joined it.
                        if c.entityKind == MatchEntityKind.Work then
                          stats.inc(
                            s"diag/work-candidate-duplicate-of-exact-pair/doi=${c.categoricalFeatures.getOrElse("doi", "absent")}"
                          )
                      else if c.entityKind == MatchEntityKind.Work then
                        works += WorkItem(c.candidateId.value, c.left, c.right, v)
                      else
                        emit(sink, c.entityKind, Some(c.candidateId.value), c.left, c.right, v, 1L)
                line = reader.readLine()
            finally reader.close()
          finally
            sink.writers.close()
            if rejected != null then rejected.close()
          workItems.put(i, works.result())
          partSinks.put(i, sink)
          log(s"part $i done: $n candidates"))
    }
    pool.shutdown()
    futures.foreach(_.get())
    pool.awaitTermination(1, TimeUnit.MINUTES)
    (0 until nParts).foreach(i => sinks += partSinks.get(i))

    // ---- work decisions: one per record-ID pair ----
    locally {
      val sink = Sink(decisionsDir, "part-w-00000", StratifiedSampler(seed, quota))
      val all = (0 until nParts).flatMap(i => workItems.get(i))
      val grouped =
        all.groupBy(x => (x.left.recordId.value, x.right.recordId.value)).toSeq.sortBy(_._1)
      grouped.foreach { case (_, items) =>
        val sorted = items.sortBy(x => (x.verdict.path.order, x.candidateId))
        val head = sorted.head
        val v =
          if sorted.size == 1 then head.verdict
          else
            stats.inc("work/merged-pairs")
            stats.inc("work/merged-candidates", sorted.size.toLong)
            val outcomes = sorted.map(_.verdict.outcome).toSet
            val merged = head.verdict.copy(
              features =
                head.verdict.features + (FeatureCatalog.MergedCandidateCount -> sorted.size.toDouble),
              reasonCodes = sorted.flatMap(_.verdict.reasonCodes).distinct.toVector,
              rulesFired = (head.verdict.rulesFired :+ "merge-candidates-of-one-work-id").distinct
            )
            if outcomes.size == 1 then merged
            else if outcomes.contains(MatchOutcome.Conflict) then
              merged.copy(outcome = MatchOutcome.Conflict)
            else if outcomes.contains(MatchOutcome.Accepted) && outcomes.contains(
                MatchOutcome.Rejected
              )
            then
              merged.copy(
                outcome = MatchOutcome.Conflict,
                reasonCodes = merged.reasonCodes :+ "source-records-of-one-work-id-disagree"
              )
            else
              merged.copy(
                outcome = MatchOutcome.Unresolved,
                reasonCodes = merged.reasonCodes :+ "merged-candidates-disagree"
              )
        emit(
          sink,
          MatchEntityKind.Work,
          Some(head.candidateId),
          head.left,
          head.right,
          v,
          sorted.size.toLong
        )
      }
      sink.writers.close()
      sinks += sink
    }

    // ---- sidecars ----
    val candidatesRead = stats.get("input/candidates-read")
    val inputTotal = candidatesRead + stats.get("input/exact-groups-read")
    val rejectedTotal =
      stats.get("input/candidates-rejected") + stats.get("input/exact-groups-rejected")
    val rejectedUris =
      if Files.isDirectory(rejectedDir) then Seq(RunLayout.uri(rejectedDir)) else Nil
    val setCounts = Sets
      .map(o =>
        o -> stats.snapshot.collect {
          case (k, n) if k.startsWith("decisions/") && k.endsWith(s"/${o.wire}") => n
        }.sum
      )
      .toMap
    Sets.foreach { o =>
      val dir = decisionsDir.resolve(setName(o))
      Files.createDirectories(dir)
      val counters = stats.snapshot.collect {
        case (k, n) if k.startsWith("decisions/") && k.endsWith(s"/${o.wire}") =>
          ProvenanceCounter("scholarchain.er.decisions", k.stripPrefix("decisions/"), n)
      }
      provenance(
        Seq(RunLayout.uri(dir)),
        inputTotal,
        setCounts(o),
        rejectedTotal,
        rejectedUris,
        counters
      ) match
        case Right(p) =>
          Files.write(dir.resolve("_provenance.json"), Wire.encode(p).getBytes(UTF_8))
        case Left(e) => log(s"sidecar provenance failed for ${setName(o)}: $e")
    }

    // ---- conflict report ----
    val conflictDir = runRoot.resolve("conflict-report")
    JsonLines.writeLines(
      conflictDir.resolve("identifier-conflicts.jsonl"),
      exact.conflicts.map(upickle.default.write(_))
    )
    provenance(
      Seq(RunLayout.uri(conflictDir)),
      exactGroups.size.toLong,
      exact.conflicts.size.toLong,
      0L,
      Nil,
      Nil
    )
      .foreach(p =>
        Files.write(conflictDir.resolve("_provenance.json"), Wire.encode(p).getBytes(UTF_8))
      )

    // ---- resolved entities ----
    val resolvedDir = runRoot.resolve("resolved-entities")
    val conflictList = conflicts.asScala.toSeq
    // Blocking exact-identifier conflict groups: every pair of parts is held apart (M1).
    def partsOf(k: ResolutionKind): Seq[Vector[Vector[String]]] =
      exact.blockingParts.collect { case (ek, parts) if kindOf(ek) == k => parts }
    def mergedEdges(k: ResolutionKind): EdgeSet =
      val e = EdgeSet()
      sinks.foreach(s => e.appendAll(s.edges(k)))
      e
    val researcherClusters = ClusterStage.run(
      ResolutionKind.ResearcherIdentity,
      researchers,
      mergedEdges(ResolutionKind.ResearcherIdentity),
      conflictList,
      side,
      policy,
      resolvedDir.resolve("researcher-clusters.tsv.gz"),
      log,
      partsOf(ResolutionKind.ResearcherIdentity)
    )
    val workClusters = ClusterStage.run(
      ResolutionKind.Work,
      workNodes,
      mergedEdges(ResolutionKind.Work),
      conflictList,
      side,
      policy,
      resolvedDir.resolve("work-clusters.tsv.gz"),
      log,
      partsOf(ResolutionKind.Work)
    )
    // ACCEPTED exact-identifier work decisions that clustering keeps apart ("accepted,
    // cluster-blocked"): an annotation next to the clusters; the decisions are not edited.
    val clusterBlocked = clusterBlockedAccepts(
      exactWorkAccepts.toSeq,
      workClusters.clusterIdOf,
      policy.deterministic.arxivDoiPrefix
    )
    val clusterBlockedFile = resolvedDir.resolve("cluster-blocked-accepts.tsv")
    JsonLines.writeLines(
      clusterBlockedFile,
      Tsv.row(ClusterBlockedColumns) +: clusterBlocked.map(Tsv.row)
    )
    log(s"accepted but cluster-blocked exact-id work decisions: ${clusterBlocked.size}")
    provenance(
      Seq(RunLayout.uri(resolvedDir)),
      setCounts.values.sum,
      (researchers.size + workNodes.size).toLong,
      0L,
      Nil,
      Nil
    ).foreach(p =>
      Files.write(resolvedDir.resolve("_provenance.json"), Wire.encode(p).getBytes(UTF_8))
    )

    // ---- review queue v1 (frozen) ----
    val merged = StratifiedSampler(seed, quota)
    sinks.foreach(s => merged.merge(s.sampler))
    val selected = merged.retained
    val queueRows = ReviewQueue.assign(selected)
    val population = merged.population
    val sampled = queueRows.groupBy(_.stratum).view.mapValues(_.size).toMap
    val reviewDir = runRoot.resolve("review-queue")
    Files.createDirectories(reviewDir)
    val evidence =
      QueueEvidence(side, layout.mentions, queueRows.flatMap(q => Seq(q.row.left, q.row.right)))
    val guide = resource("review/review-queue-v1-labeling-guide.md").getOrElse(Array.emptyByteArray)
    val manifest = ujson.Obj(
      "queueVersion" -> ReviewQueue.Version,
      "frozen" -> true,
      "createdFromRunId" -> probe.runId.value,
      "policyVersion" -> policy.policyVersion,
      "samplingSeed" -> seed,
      "splitSeed" -> num(ReviewQueue.SplitSeed),
      "calibrationShare" -> ReviewQueue.CalibrationShare,
      "commonSurnameMin" -> num(ReviewQueue.CommonSurnameMin.toLong),
      "allowedLabels" -> ujson.Arr.from(ReviewQueue.Labels.map(ujson.Str(_))),
      "rows" -> num(queueRows.size.toLong),
      "calibrationRows" -> num(queueRows.count(_.split == "calibration").toLong),
      "heldOutRows" -> num(queueRows.count(_.split == "held-out").toLong),
      "rowsByKind" -> ujson.Obj.from(
        queueRows.groupBy(_.row.kind.wire).toSeq.sortBy(_._1).map((k, v) => k -> num(v.size.toLong))
      ),
      "rowsByPath" -> ujson.Obj.from(
        queueRows.groupBy(_.row.path.wire).toSeq.sortBy(_._1).map((k, v) => k -> num(v.size.toLong))
      )
    )
    // The labeling-template columns and the labeler note are appended by QueueStaging.
    QueueStaging.write(
      reviewDir,
      LabelingTemplate.render(queueRows, evidence.apply).getBytes(UTF_8),
      ReviewQueue.renderDecisions(queueRows, population, sampled).getBytes(UTF_8),
      ReviewQueue.renderStrata(queueRows, population).getBytes(UTF_8),
      manifest,
      guide
    )
    provenance(
      Seq(RunLayout.uri(reviewDir)),
      setCounts.values.sum,
      queueRows.size.toLong,
      0L,
      Nil,
      Nil
    )
      .foreach(p =>
        Files.write(reviewDir.resolve("_provenance.json"), Wire.encode(p).getBytes(UTF_8))
      )
    log(s"review queue: ${queueRows.size} rows")

    cache.save(cacheFile)

    // ---- blocking recall ----
    val recallResult = recall.map { r =>
      def parallel(ps: Seq[Path], f: Path => Unit): Unit =
        val pool2 = Executors.newFixedThreadPool(math.max(1, a.parallelism))
        val fs = ps.map(p => pool2.submit(new Runnable { def run(): Unit = f(p) }))
        pool2.shutdown()
        fs.foreach(_.get())
      val members = stats.get("side/mention.read") + stats.get("side/work.read")
      r.analyse(
        layout.primaryOversize,
        layout.fallbackOversize,
        layout.primaryBlockKeys,
        layout.fallbackBlockKeys,
        members,
        50L,
        parallel,
        log
      )
    }

    // ---- metrics and run report ----
    val metricsDir = runRoot.resolve("metrics")
    Files.createDirectories(metricsDir)
    val pathRows = for
      k <- ResolutionKind.values.toSeq
      p <- MatchPath.values.toSeq.sortBy(_.order)
    yield
      val c = Sets.map(o => stats.get(s"decisions/${k.wire}/${p.wire}/${o.wire}"))
      Tsv.row(Seq(p.order.toString, k.wire, p.wire) ++ c.map(_.toString) :+ c.sum.toString)
    JsonLines.writeLines(
      metricsDir.resolve("match-path-metrics.tsv"),
      Tsv.row(
        Seq(
          "path_order",
          "resolution_kind",
          "match_path",
          "accepted",
          "rejected",
          "unresolved",
          "conflict",
          "total"
        )
      ) +: pathRows
    )
    JsonLines.writeLines(
      metricsDir.resolve("counters.tsv"),
      stats.snapshot.map((k, v) => Tsv.row(Seq(k, v.toString)))
    )
    JsonLines.writeLines(
      metricsDir.resolve("rule-impact.tsv"),
      Tsv.row(Seq("rule", "resolution_kind", "without_rule", "with_rule", "decisions")) +:
        stats.withPrefix("rule-impact/").map { (k, v) =>
          val parts = k.stripPrefix("rule-impact/").split('/')
          val Array(from, to) = parts(2).split("->")
          Tsv.row(Seq(parts(0), parts(1), from, to, v.toString))
        }
    )
    JsonLines.writeLines(
      metricsDir.resolve("feature-catalog.tsv"),
      Tsv.row(Seq("feature", "scope", "definition")) +: FeatureCatalog.all.map(f =>
        Tsv.row(Seq(f.name, f.scope.toString, f.definition))
      )
    )
    JsonLines.writeLines(
      metricsDir.resolve("identifier-policy.tsv"),
      Tsv.row(
        Seq(
          "rule",
          "identifier_type",
          "entity_kind",
          "authority",
          "active",
          "agreement",
          "disagreement"
        )
      ) +:
        IdentifierPolicy.rules.map(r =>
          Tsv.row(
            Seq(
              r.name,
              r.identifierType.fold("(none in core)")(_.wire),
              r.entityKind.wire,
              r.authority.wire,
              r.active.toString,
              r.agreement,
              r.disagreement
            )
          )
        )
    )
    JsonLines.writeLines(
      metricsDir.resolve("work-shared-identifier-audit.tsv"),
      Tsv.row(
        Seq(
          "identifier_type",
          "identifier_value",
          "outcome",
          "left_work_id",
          "left_source_record",
          "left_record_doi",
          "group_value_is_left_record_doi",
          "right_work_id",
          "right_source_record",
          "right_record_doi",
          "group_value_is_right_record_doi",
          "doi_agreement",
          "title_similarity"
        )
      ) +: workAudit.map(Tsv.row).toSeq
    )
    JsonLines.writeLines(
      metricsDir.resolve("cluster-size-distribution.tsv"),
      Tsv.row(
        Seq(
          "resolution_kind",
          "size_bucket",
          "clusters",
          "members",
          "clusters_without_constraints",
          "members_without_constraints"
        )
      ) +: (researcherClusters.distribution ++ workClusters.distribution).map(Tsv.row)
    )
    JsonLines.writeLines(
      metricsDir.resolve("top-clusters.tsv"),
      Tsv.row(ClusterStage.TopColumns) +: (researcherClusters.top ++ workClusters.top).map(Tsv.row)
    )
    JsonLines.writeLines(
      metricsDir.resolve("conflict-edge-clusters.tsv"),
      Tsv.row(ClusterStage.ConflictColumns) +:
        (researcherClusters.conflicts ++ workClusters.conflicts).map(Tsv.row)
    )
    recallResult.foreach { res =>
      JsonLines.writeLines(
        metricsDir.resolve("blocking-recall.tsv"),
        Tsv.row(Seq("metric", "value")) +: res.lines.map((k, v) => Tsv.row(Seq(k, v)))
      )
      JsonLines.writeLines(
        metricsDir.resolve("block-size-limits.tsv"),
        Tsv.row(BlockingRecall.LimitColumns) +: res.limits.map(Tsv.row)
      )
    }

    val total = setCounts.values.sum
    val unresolvedRate =
      if total == 0 then 0.0 else setCounts(MatchOutcome.Unresolved).toDouble / total
    val elapsed = (System.nanoTime() - started) / 1e9
    def countsWith(prefix: String): ujson.Obj =
      ujson.Obj.from(stats.withPrefix(prefix).map((k, v) => k.stripPrefix(prefix) -> num(v)))
    val byKindPath = ujson.Obj.from(ResolutionKind.values.toSeq.map { k =>
      k.wire -> ujson.Obj.from(MatchPath.values.toSeq.sortBy(_.order).map { p =>
        p.wire -> ujson.Obj.from(
          Sets.map(o => o.wire -> num(stats.get(s"decisions/${k.wire}/${p.wire}/${o.wire}")))
        )
      })
    })
    def recallNumber(k: String): ujson.Value =
      recallResult
        .flatMap(_.lines.find(_._1 == k))
        .flatMap(x => x._2.toDoubleOption)
        .fold(ujson.Null: ujson.Value)(ujson.Num(_))
    val report = ujson.Obj(
      "stage" -> Stage,
      "runId" -> probe.runId.value,
      "policyVersion" -> policy.policyVersion,
      "policyResource" -> loaded.resource,
      "policySha256" -> loaded.sha256,
      "scoringFeatureSetVersion" -> policy.scoringFeatureSetVersion,
      "matchCandidateSchemaVersion" -> num(
        scholarchain.core.wire.SchemaVersions.MatchCandidate.current.toLong
      ),
      "matchDecisionSchemaVersion" -> num(
        scholarchain.core.wire.SchemaVersions.MatchDecision.current.toLong
      ),
      "llmModelVersion" -> client.modelVersion,
      "llmClientTrusted" -> client.trusted,
      "llmPromptVersion" -> policy.llm.promptVersion,
      "configHash" -> configHash,
      "datasetId" -> datasetId,
      "manifestVersion" -> manifestVersion.fold(ujson.Null: ujson.Value)(ujson.Str(_)),
      "manifestChecksum" -> manifestChecksum.fold(ujson.Null: ujson.Value)(ujson.Str(_)),
      "gitCommit" -> a.gitCommit,
      "gitDirty" -> a.gitDirty,
      "decidedAt" -> a.decidedAt,
      "runDir" -> a.runDir.toString,
      "outputDir" -> runRoot.toString,
      "inputUris" -> ujson.Arr.from(inputUris.map(ujson.Str(_))),
      "inputFiles" -> num(inputFiles.size.toLong),
      "inputFilesWithUpstreamChecksum" -> num(matched.size.toLong),
      "inputChecksumListFile" -> checksumsFile.toString,
      "inputChecksumListSha256" -> (if Files.isRegularFile(checksumsFile) then
                                      sha256File(checksumsFile)
                                    else ""),
      "inputFileSetDigest" -> inputDigest,
      "inputRecordCount" -> num(inputTotal),
      "candidatesRead" -> num(candidatesRead),
      "rejectedInputRecords" -> num(rejectedTotal),
      "outputRecordCount" -> num(total),
      "setCounts" -> ujson.Obj.from(Sets.map(o => setName(o) -> num(setCounts(o)))),
      "decisionsByKindPathOutcome" -> byKindPath,
      "unresolvedRate" -> unresolvedRate,
      "llm" -> ujson.Obj(
        "calls" -> num(stats.get("llm/calls")),
        "budgetPerRun" -> num(policy.llm.budgetPerRun.toLong),
        "bandPairsUnresolvedOnlyBecauseOfBudget" -> countsWith("llm/budget-exhausted/"),
        "proposals" -> countsWith("llm/proposal/")
      ),
      "ruleImpact" -> countsWith("rule-impact/"),
      "evidenceGuards" -> countsWith("evidence-guard/"),
      "exactIdentifierPath" -> ujson.Obj(
        "j04bGroups" -> num(j04b.size.toLong),
        "groupsAfterSourceRecordCrossCheck" -> num(exactGroups.size.toLong),
        "sourceRecordCrossCheck" -> ujson.Obj.from(
          supplement.counts.toSeq.sorted.map((k, v) => k -> num(v))
        ),
        "pairDecisions" -> countsWith("exact/pairs/"),
        "sameRecordGroups" -> num(exact.sameRecordGroups),
        "sameRecordMembers" -> num(exact.sameRecordMembers),
        "sameRecordRepresentativePairs" -> num(exact.sameRecordRepresentativePairs)
      ),
      "workIdentity" -> ujson.Obj(
        "workIds" -> num(stats.get("side/work.ids")),
        "workIdsWithSeveralSourceRecords" -> num(
          stats.get("side/work.ids-with-several-source-records")
        ),
        "sourceRecordPairsSharingOneWorkId" -> num(
          stats.get("side/work.same-id-source-record-pairs")
        ),
        "note" -> "source records with one DOI share one DOI-anchored work ID; core MatchDecision refuses a self pair, so these pairs are resolved by identity and listed in resolved-entities/work-clusters.tsv.gz, not written as decisions"
      ),
      "blockingRecall" -> ujson.Obj(
        "fuzzyPathSilverRecall" -> recallNumber("fuzzy-path-silver-recall"),
        "personLevelConnectivity" -> recallNumber("person-level-connectivity"),
        "mentionLevelConnectivity" -> recallNumber("mention-level-connectivity"),
        "silverPairs" -> recallNumber("silver-pairs"),
        "orcidGroups" -> recallNumber("orcid-groups-with-2-or-more-mentions")
      ),
      "clusters" -> ujson.Obj(
        "researcherIdentity" -> researcherClusters.summary,
        "work" -> workClusters.summary
      ),
      "clusterBlockedAccepts" -> ujson.Obj(
        "count" -> num(clusterBlocked.size.toLong),
        "exactIdWorkAccepts" -> num(exactWorkAccepts.size.toLong),
        "byReason" -> ujson.Obj.from(
          clusterBlocked.groupBy(_(10)).toSeq.sortBy(_._1).map((k, v) => k -> num(v.size.toLong))
        ),
        "status" -> "accepted, cluster-blocked",
        "file" -> RunLayout.uri(clusterBlockedFile),
        "note" -> "human decision (Phase 5 repair round): the clustering rule wins. These ACCEPTED exact-identifier work decisions are left unchanged; their records stay in different work clusters because a cluster constraint (two different primary DOIs) refuses the union."
      ),
      "conflictReportRows" -> num(exact.conflicts.size.toLong),
      "conflictBlocking" -> num(exact.conflicts.count(_.blocking).toLong),
      "conflictBypassedByTransitivity" -> num(
        exact.conflicts.count(_.bypassedByTransitivity).toLong
      ),
      "reviewQueueRows" -> num(queueRows.size.toLong),
      "llmCacheEntries" -> num(cache.size.toLong),
      "elapsedSeconds" -> elapsed
    )
    Files.write(
      metricsDir.resolve("run-report.json"),
      ujson.write(report, indent = 2).getBytes(UTF_8)
    )

    // ---- output checksums and evidence ----
    val outputFiles =
      val walk = Files.walk(runRoot)
      try
        walk.iterator.asScala
          .filter(Files.isRegularFile(_))
          .toSeq
          .sortBy(runRoot.relativize(_).toString)
      finally walk.close()
    val outputSums = outputFiles
      .filterNot(_.getFileName.toString == "outputs-sha256.txt")
      .map(f => s"${sha256File(f)}  ${runRoot.relativize(f)}")
    JsonLines.writeLines(metricsDir.resolve("outputs-sha256.txt"), outputSums)
    Files.createDirectories(a.evidenceDir)
    val evidenceFiles = Seq(
      metricsDir.resolve("run-report.json"),
      metricsDir.resolve("match-path-metrics.tsv"),
      metricsDir.resolve("counters.tsv"),
      metricsDir.resolve("rule-impact.tsv"),
      metricsDir.resolve("feature-catalog.tsv"),
      metricsDir.resolve("identifier-policy.tsv"),
      metricsDir.resolve("work-shared-identifier-audit.tsv"),
      metricsDir.resolve("cluster-size-distribution.tsv"),
      metricsDir.resolve("top-clusters.tsv"),
      metricsDir.resolve("conflict-edge-clusters.tsv"),
      metricsDir.resolve("outputs-sha256.txt"),
      conflictDir.resolve("identifier-conflicts.jsonl"),
      clusterBlockedFile
    ) ++ recallResult.toSeq.flatMap(_ =>
      Seq(metricsDir.resolve("blocking-recall.tsv"), metricsDir.resolve("block-size-limits.tsv"))
    )
    evidenceFiles.filter(Files.isRegularFile(_)).foreach { f =>
      Files.copy(f, a.evidenceDir.resolve(f.getFileName), StandardCopyOption.REPLACE_EXISTING)
    }
    PolicyConfig.Versions.foreach { v =>
      resource(PolicyConfig.resourceFor(v)).foreach(b =>
        Files.write(a.evidenceDir.resolve(s"$v.json"), b)
      )
    }
    resource("er-policy/POLICY-CHANGELOG.md").foreach(b =>
      Files.write(a.evidenceDir.resolve("POLICY-CHANGELOG.md"), b)
    )
    // The frozen queue: copied once, never overwritten (see [[QueueStaging.freezeInto]]).
    if !a.freezeQueue then log("review queue: --freeze-queue false, evidence copy skipped")
    else
      QueueStaging
        .freezeInto(reviewDir, a.evidenceDir, log)
        .foreach((_, s) => stats.inc(s"review/evidence-copy/${s.wire}"))
    JsonLines.writeLines(
      a.evidenceDir.resolve("input-checksums-used.txt"),
      (s"# from $checksumsFile (sha256 of the list: ${
          if Files.isRegularFile(checksumsFile) then sha256File(checksumsFile) else "missing"
        })" +: matched.sorted)
    )
    log(
      f"done in $elapsed%.1f s: ${setCounts.map((o, n) => s"${setName(o)}=$n").mkString(", ")}; unresolved rate $unresolvedRate%.4f"
    )
    0

  /** Work-pair diagnostics that read no label: preprint-shaped pairs the rule did not take. */
  private def diagnoseWork(v: Verdict, p: PairInputs, stats: Stats, policy: PolicyConfig): Unit =
    import FeatureCatalog as F
    val d = policy.deterministic
    if v.features.get(F.PreprintVersion).contains(1.0) then
      val title = v.features.get(F.TitleSimilarity).exists(_ >= d.preprintTitleSimilarityMin)
      val authors = v.features.get(F.AuthorOverlap).exists(_ >= d.preprintAuthorOverlapMin)
      val gap = v.features.get(F.YearGap).fold("absent")(g => if g <= 1 then "le1" else "gt1")
      val src = if p.sameSource then "same-source" else "cross-source"
      stats.inc(
        s"diag/work-preprint-shape/$src/title=$title/authors=$authors/year-gap=$gap/${v.outcome.wire}"
      )
    v.features.get(F.RepositoryUrlAgreement).foreach { x =>
      stats.inc(
        s"diag/work-repository-url/${if x == 1.0 then "agree" else "disagree"}/${v.outcome.wire}"
      )
    }

  /** The adjudication request for one candidate: display data, features, and the closed set of
    * identifiers present in the pair.
    */
  def llmRequest(
      c: MatchCandidate,
      v: Verdict,
      policy: PolicyConfig,
      side: SideIndex
  ): AdjudicationRequest =
    def ids(r: RecordRef): Seq[String] =
      val base = Seq(r.recordId.value, r.sourceKey)
      val extra =
        if c.entityKind == MatchEntityKind.Researcher then
          side
            .mention(r)
            .toSeq
            .flatMap(m =>
              m.orcid.toSeq ++ m.sourceAuthorKey
                .filter(_ => m.source == SourceType.OpenAlex) :+ m.sourceWorkKey
            )
        else side.work(r).toSeq.flatMap(w => w.doi.toSeq ++ w.arxivId.toSeq :+ w.recordId)
      base ++ extra
    def sideOf(r: RecordRef) =
      AdjudicationSide(r.recordId.value, r.source.wire, r.sourceKey, side.display(r))
    AdjudicationRequest(
      c.candidateId.value,
      ResolutionKind
        .of(c.entityKind)
        .fold("work")(k => if k == ResolutionKind.Work then "work" else "researcher"),
      sideOf(c.left),
      sideOf(c.right),
      v.features,
      (ids(c.left) ++ ids(c.right) :+ c.candidateId.value).toSet,
      policy.policyVersion,
      policy.llm.promptVersion
    )
