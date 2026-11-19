package scholarchain.core.model

import scholarchain.core.ids.IdKind
import scholarchain.core.wire.WireEnumCompanion

/** Bibliographic source a record or identifier came from.
  *
  * `orcid` and `ror` are also the namespaces of the ORCID iD and ROR ID registries, so a
  * researcher anchored on an ORCID iD uses `(orcid, <iD>)` and an institution anchored on a ROR ID
  * uses `(ror, <id>)`. Extending: add a case with a new unique wire name (never `doi`, which is
  * reserved for work anchors), extend the frozen wire-name test, and record it in
  * [[scholarchain.core.wire.SchemaVersions]].
  *
  * Wire names are lowercase with no separators, the registry's own short name: `arxiv`,
  * `opencitations`, `semanticscholar`. `arxiv` keys are normalised arXiv identifiers.
  */
enum SourceType(val wire: String):
  case Dblp extends SourceType("dblp")
  case OpenAlex extends SourceType("openalex")
  case Crossref extends SourceType("crossref")
  case Orcid extends SourceType("orcid")
  case Ror extends SourceType("ror")
  case Arxiv extends SourceType("arxiv")
  case OpenCitations extends SourceType("opencitations")
  case SemanticScholar extends SourceType("semanticscholar")

object SourceType extends WireEnumCompanion[SourceType]:
  val enumName = "SourceType"
  def all: Seq[SourceType] = values.toIndexedSeq
  def wireName(e: SourceType): String = e.wire

/** Outcome of an entity-resolution decision. Wire names are UPPER_SNAKE by human directive.
  *
  *   - `ACCEPTED`: the pair refers to the same entity.
  *   - `REJECTED`: the pair refers to different entities.
  *   - `UNRESOLVED`: the evidence is insufficient either way (clerical-review band).
  *   - `CONFLICT`: the evidence contradicts itself (for example two different ORCID iDs);
  *     a [[MatchDecision]] with this outcome must carry reason codes.
  *
  * The enum, the [[MatchDecision]] record, and its codec live in core by human directive
  * (superseding the earlier assignment of the match-decision schema to entity-resolution).
  */
enum MatchOutcome(val wire: String):
  case Accepted extends MatchOutcome("ACCEPTED")
  case Rejected extends MatchOutcome("REJECTED")
  case Unresolved extends MatchOutcome("UNRESOLVED")
  case Conflict extends MatchOutcome("CONFLICT")

object MatchOutcome extends WireEnumCompanion[MatchOutcome]:
  val enumName = "MatchOutcome"
  def all: Seq[MatchOutcome] = values.toIndexedSeq
  def wireName(e: MatchOutcome): String = e.wire

/** The kind of entity a pre-resolution record stands for, with the stable-ID kind of that record.
  * Researcher matching works on [[AuthorMention]]s (`mnt:`), because canonical researchers do not
  * exist until entity resolution has run.
  *
  * `blockable` kinds can form blocks and [[MatchCandidate]]s. Institutions take part only in
  * exact-identifier joins (ROR, OpenAlex).
  */
enum MatchEntityKind(val wire: String, val idKind: IdKind, val blockable: Boolean):
  case Researcher extends MatchEntityKind("researcher", IdKind.Mention, true)
  case Work extends MatchEntityKind("work", IdKind.Work, true)
  case Institution extends MatchEntityKind("institution", IdKind.Institution, false)

object MatchEntityKind extends WireEnumCompanion[MatchEntityKind]:
  val enumName = "MatchEntityKind"
  def all: Seq[MatchEntityKind] = values.toIndexedSeq
  def wireName(e: MatchEntityKind): String = e.wire

/** What a blocking key was built from. This names key families for the wire; how a key value is
  * computed, and which families are used, belongs to the stage that builds blocks, not to core.
  * `composite` is a key built from two or more of the others, for example a fallback key that
  * narrows an oversize block.
  */
enum BlockingKeyType(val wire: String):
  case NormalizedName extends BlockingKeyType("normalized-name")
  case Initials extends BlockingKeyType("initials")
  case CoauthorContext extends BlockingKeyType("coauthor-context")
  case Title extends BlockingKeyType("title")
  case Year extends BlockingKeyType("year")
  case Venue extends BlockingKeyType("venue")
  case Affiliation extends BlockingKeyType("affiliation")
  case Source extends BlockingKeyType("source")
  case Composite extends BlockingKeyType("composite")

object BlockingKeyType extends WireEnumCompanion[BlockingKeyType]:
  val enumName = "BlockingKeyType"
  def all: Seq[BlockingKeyType] = values.toIndexedSeq
  def wireName(e: BlockingKeyType): String = e.wire

/** What happened to a block larger than the configured maximum.
  *
  *   - `fallback-keys`: its members were re-keyed under narrower fallback keys.
  *   - `not-expanded`: no candidate pairs were generated from it under this key.
  */
enum OversizeBlockDisposition(val wire: String):
  case FallbackKeys extends OversizeBlockDisposition("fallback-keys")
  case NotExpanded extends OversizeBlockDisposition("not-expanded")

object OversizeBlockDisposition extends WireEnumCompanion[OversizeBlockDisposition]:
  val enumName = "OversizeBlockDisposition"
  def all: Seq[OversizeBlockDisposition] = values.toIndexedSeq
  def wireName(e: OversizeBlockDisposition): String = e.wire

/** An external identifier that exact joins key on, with the entity kinds that can hold it. The
  * normalisation rule of each is [[scholarchain.core.ids.Normalization.identifier]].
  *
  * This is a linkage vocabulary, independent of which datasets are acquired: ORCID, arXiv, and
  * Semantic Scholar are excluded as datasets by the manifest, but their identifiers can appear in
  * the records of selected datasets.
  *
  * `repository-url` (added with `ExactIdentifierEntry` and `ExactIdentifierMatch` v2) is a work's
  * repository or landing-page URL ([[scholarchain.core.ids.Normalization.repositoryUrl]]). A DOI or
  * arXiv URL is never a `repository-url`; it is a `doi` or `arxiv` identifier.
  */
enum IdentifierType(val wire: String, val entityKinds: Set[MatchEntityKind]):
  case Doi extends IdentifierType("doi", Set(MatchEntityKind.Work))
  case Arxiv extends IdentifierType("arxiv", Set(MatchEntityKind.Work))
  case Orcid extends IdentifierType("orcid", Set(MatchEntityKind.Researcher))
  case OpenAlex
      extends IdentifierType(
        "openalex",
        Set(MatchEntityKind.Work, MatchEntityKind.Researcher, MatchEntityKind.Institution)
      )
  case SemanticScholar
      extends IdentifierType(
        "semanticscholar",
        Set(MatchEntityKind.Work, MatchEntityKind.Researcher)
      )
  case Ror extends IdentifierType("ror", Set(MatchEntityKind.Institution))
  case RepositoryUrl extends IdentifierType("repository-url", Set(MatchEntityKind.Work))

object IdentifierType extends WireEnumCompanion[IdentifierType]:
  val enumName = "IdentifierType"
  def all: Seq[IdentifierType] = values.toIndexedSeq
  def wireName(e: IdentifierType): String = e.wire

/** What an exact-identifier join observed. This is a fact about identifiers, not a decision: only
  * entity resolution turns it into a [[MatchOutcome]].
  *
  *   - `exact-match`: the records share the identifier and no two of them disagree on another type.
  *   - `conflict`: the records share the identifier, but two of them hold values of another type
  *     with no value in common (see [[ExactIdentifierMatch]]).
  */
enum ExactMatchOutcome(val wire: String):
  case ExactMatch extends ExactMatchOutcome("exact-match")
  case Conflict extends ExactMatchOutcome("conflict")

object ExactMatchOutcome extends WireEnumCompanion[ExactMatchOutcome]:
  val enumName = "ExactMatchOutcome"
  def all: Seq[ExactMatchOutcome] = values.toIndexedSeq
  def wireName(e: ExactMatchOutcome): String = e.wire

/** Kind of fact an evidence item asserts. */
enum EvidenceType(val wire: String):
  case WorkMetadata extends EvidenceType("work-metadata")
  case Authorship extends EvidenceType("authorship")
  case Coauthorship extends EvidenceType("coauthorship")
  case Citation extends EvidenceType("citation")
  case Affiliation extends EvidenceType("affiliation")
  case GraphPath extends EvidenceType("graph-path")
  case Metric extends EvidenceType("metric")
  case TextPassage extends EvidenceType("text-passage")

object EvidenceType extends WireEnumCompanion[EvidenceType]:
  val enumName = "EvidenceType"
  def all: Seq[EvidenceType] = values.toIndexedSeq
  def wireName(e: EvidenceType): String = e.wire

/** Researcher-level collaboration and graph metrics. */
enum CollaborationMetric(val wire: String):
  case WorkCount extends CollaborationMetric("work-count")
  case CoauthorCount extends CollaborationMetric("coauthor-count")
  case CitationCount extends CollaborationMetric("citation-count")
  case DegreeCentrality extends CollaborationMetric("degree-centrality")
  case BetweennessCentrality extends CollaborationMetric("betweenness-centrality")
  case PageRank extends CollaborationMetric("pagerank")
  case ClusteringCoefficient extends CollaborationMetric("clustering-coefficient")
  case BridgeScore extends CollaborationMetric("bridge-score")

object CollaborationMetric extends WireEnumCompanion[CollaborationMetric]:
  val enumName = "CollaborationMetric"
  def all: Seq[CollaborationMetric] = values.toIndexedSeq
  def wireName(e: CollaborationMetric): String = e.wire

/** Operations a query plan step may perform. */
enum QueryOperation(val wire: String):
  case EntityLookup extends QueryOperation("entity-lookup")
  case CoauthorNeighbors extends QueryOperation("coauthor-neighbors")
  case ShortestPath extends QueryOperation("shortest-path")
  case RankByMetric extends QueryOperation("rank-by-metric")
  case BridgeDetection extends QueryOperation("bridge-detection")
  case CitationExpansion extends QueryOperation("citation-expansion")
  case VectorSearch extends QueryOperation("vector-search")
  case KeywordSearch extends QueryOperation("keyword-search")

object QueryOperation extends WireEnumCompanion[QueryOperation]:
  val enumName = "QueryOperation"
  def all: Seq[QueryOperation] = values.toIndexedSeq
  def wireName(e: QueryOperation): String = e.wire

/** Result of verifying an answer claim against its evidence. Wire names are UPPER_SNAKE by
  * human directive.
  *
  *   - `VERIFIED`: every part of the claim is supported by cited evidence.
  *   - `PARTIALLY_SUPPORTED`: some parts are supported, others are not.
  *   - `UNSUPPORTED`: no retrieved evidence supports the claim.
  *   - `CONFLICTING`: cited evidence both supports and contradicts the claim.
  */
enum VerificationStatus(val wire: String):
  case Verified extends VerificationStatus("VERIFIED")
  case PartiallySupported extends VerificationStatus("PARTIALLY_SUPPORTED")
  case Unsupported extends VerificationStatus("UNSUPPORTED")
  case Conflicting extends VerificationStatus("CONFLICTING")

  /** Statuses that make a statement about specific evidence and therefore must cite it.
    * `CONFLICTING` is included because a conflict is only checkable if the conflicting evidence
    * is cited. Only `UNSUPPORTED` may have no evidence.
    */
  def requiresEvidence: Boolean = this != Unsupported

object VerificationStatus extends WireEnumCompanion[VerificationStatus]:
  val enumName = "VerificationStatus"
  def all: Seq[VerificationStatus] = values.toIndexedSeq
  def wireName(e: VerificationStatus): String = e.wire

/** Document type of a text chunk or profile document (an input of [[scholarchain.core.ids.StableIds.chunkId]]). */
enum DocumentType(val wire: String):
  case WorkAbstract extends DocumentType("work-abstract")
  case WorkMetadata extends DocumentType("work-metadata")
  case ResearcherProfile extends DocumentType("researcher-profile")

object DocumentType extends WireEnumCompanion[DocumentType]:
  val enumName = "DocumentType"
  def all: Seq[DocumentType] = values.toIndexedSeq
  def wireName(e: DocumentType): String = e.wire

/** The kind of document embedded into an S3 Vectors index. Each kind has its own index, named in
  * configuration (`scholarchain.storage.s3-vectors.indexes.<wire>`, default `<wire>-v1`, see
  * `defaultIndexName`). An input of [[scholarchain.core.ids.StableIds.vectorKey]] and a field of
  * [[VectorMetadata]].
  *
  * Distinct from [[DocumentType]], which types text chunks for `chk:` IDs; `researcher-profile`
  * appears in both because a researcher profile is both a chunked text and an embedded document.
  */
enum VectorDocumentType(val wire: String):
  case ResearcherProfile extends VectorDocumentType("researcher-profile")
  case CollaborationCommunity extends VectorDocumentType("collaboration-community")
  case PaperAbstract extends VectorDocumentType("paper-abstract")
  case CollaborationPath extends VectorDocumentType("collaboration-path")
  case TopicInstitutionSummary extends VectorDocumentType("topic-institution-summary")

  /** The default index name, `<wire>-v1`, used by reference.conf. */
  def defaultIndexName: String = s"$wire-v1"

object VectorDocumentType extends WireEnumCompanion[VectorDocumentType]:
  val enumName = "VectorDocumentType"
  def all: Seq[VectorDocumentType] = values.toIndexedSeq
  def wireName(e: VectorDocumentType): String = e.wire

/** Lifecycle state of a run in the run ledger ([[RunLedgerEntry]]).
  *
  *   - `started`: the run began and has not finished.
  *   - `succeeded`: the run finished and wrote its run-level provenance sidecar.
  *   - `failed`: the run finished without a valid output.
  */
enum RunStatus(val wire: String):
  case Started extends RunStatus("started")
  case Succeeded extends RunStatus("succeeded")
  case Failed extends RunStatus("failed")

object RunStatus extends WireEnumCompanion[RunStatus]:
  val enumName = "RunStatus"
  def all: Seq[RunStatus] = values.toIndexedSeq
  def wireName(e: RunStatus): String = e.wire

/** Graph node types and the stable-ID kind each one must use.
  *
  * Graph vocabulary (node and edge types) uses UPPER_SNAKE wire names, one rule for both: the
  * specification names edge types in UPPER_SNAKE (`COAUTHORED_WITH`), and these strings are
  * loaded verbatim as Neptune labels, where one casing for the whole vocabulary avoids
  * per-loader mapping tables.
  */
enum NodeType(val wire: String, val idKind: IdKind):
  case Researcher extends NodeType("RESEARCHER", IdKind.Researcher)
  case Work extends NodeType("WORK", IdKind.Work)
  case Venue extends NodeType("VENUE", IdKind.Venue)
  case Institution extends NodeType("INSTITUTION", IdKind.Institution)
  case Topic extends NodeType("TOPIC", IdKind.Topic)
  case AuthorMention extends NodeType("AUTHOR_MENTION", IdKind.Mention)
  case TextChunk extends NodeType("TEXT_CHUNK", IdKind.Chunk)
  case DatasetSnapshot extends NodeType("DATASET_SNAPSHOT", IdKind.Snapshot)

object NodeType extends WireEnumCompanion[NodeType]:
  val enumName = "NodeType"
  def all: Seq[NodeType] = values.toIndexedSeq
  def wireName(e: NodeType): String = e.wire

/** Graph edge types with their allowed `(from, to)` endpoint kinds.
  *
  * Undirected edges must be stored with endpoints in canonical order (`fromId < toId`), see
  * [[scholarchain.core.ids.ResearcherPair]]. Windowed edge types carry a time window and a
  * policy version, both part of their edge ID (see
  * [[scholarchain.core.ids.StableIds.graphEdgeId]]).
  *
  *   - `RESOLVES_TO`: author mention -> canonical researcher (entity-resolution result).
  *   - `DERIVED_FROM`: lineage. A text chunk -> the work or researcher whose text it holds; a
  *     parsed work or author mention -> the dataset snapshot it was parsed from.
  *   - `SUPPORTED_BY`: static grounding. A batch graph node -> the work or text chunk that
  *     attests it. Sources: `RESEARCHER`, `AUTHOR_MENTION`, `VENUE`, `INSTITUTION`, `TOPIC`
  *     (each -> `WORK` or `TEXT_CHUNK`) and `WORK` (-> `TEXT_CHUNK` only). Excluded: `WORK ->
  *     WORK` (that is `CITES`), any `TEXT_CHUNK` or `DATASET_SNAPSHOT` source (lineage is
  *     `DERIVED_FROM`), and every runtime ID. Answer claims (`clm:`), evidence items (`evd:`),
  *     and bundles (`bnd:`) live in the runtime stores, not the graph, so they are never edge
  *     endpoints; their grounding is carried by the records themselves (`AnswerClaim.evidenceIds`,
  *     `EvidenceItem.sourceRecordIds`).
  *
  * Every endpoint kind of every edge type is the ID kind of some [[NodeType]], so a loader never
  * writes an edge to a vertex that does not exist in the graph.
  */
enum EdgeType(
    val wire: String,
    val endpoints: Set[(IdKind, IdKind)],
    val directed: Boolean,
    val windowed: Boolean
):
  case Authored extends EdgeType("AUTHORED", Set(IdKind.Researcher -> IdKind.Work), true, false)
  case CoauthoredWith
      extends EdgeType("COAUTHORED_WITH", Set(IdKind.Researcher -> IdKind.Researcher), false, true)
  case Cites extends EdgeType("CITES", Set(IdKind.Work -> IdKind.Work), true, false)
  case PublishedIn extends EdgeType("PUBLISHED_IN", Set(IdKind.Work -> IdKind.Venue), true, false)
  case AffiliatedWith
      extends EdgeType("AFFILIATED_WITH", Set(IdKind.Researcher -> IdKind.Institution), true, false)
  case HasTopic extends EdgeType("HAS_TOPIC", Set(IdKind.Work -> IdKind.Topic), true, false)
  case ResolvesTo
      extends EdgeType("RESOLVES_TO", Set(IdKind.Mention -> IdKind.Researcher), true, false)
  case DerivedFrom
      extends EdgeType(
        "DERIVED_FROM",
        Set(
          IdKind.Chunk -> IdKind.Work,
          IdKind.Chunk -> IdKind.Researcher,
          IdKind.Work -> IdKind.Snapshot,
          IdKind.Mention -> IdKind.Snapshot
        ),
        true,
        false
      )
  case SupportedBy
      extends EdgeType(
        "SUPPORTED_BY",
        Set(
          IdKind.Researcher,
          IdKind.Mention,
          IdKind.Venue,
          IdKind.Institution,
          IdKind.Topic
        ).flatMap(source => Set(source -> IdKind.Work, source -> IdKind.Chunk)) +
          (IdKind.Work -> IdKind.Chunk),
        true,
        false
      )

  def allows(from: IdKind, to: IdKind): Boolean = endpoints.contains(from -> to)

object EdgeType extends WireEnumCompanion[EdgeType]:
  val enumName = "EdgeType"
  def all: Seq[EdgeType] = values.toIndexedSeq
  def wireName(e: EdgeType): String = e.wire
