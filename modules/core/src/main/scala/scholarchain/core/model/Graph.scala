package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.CanonicalMaps.given
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** A string-valued node property. Versioned by [[GraphNode]]. */
final case class GraphProperty(key: String, value: String) derives ReadWriter

/** A node of the scholarly graph. `nodeId` must be a stable ID of the kind for `nodeType`. */
final case class GraphNode(
    schemaVersion: Int,
    nodeId: StableRef,
    nodeType: NodeType,
    label: String,
    properties: Seq[GraphProperty],
    provenance: Provenance
) derives ReadWriter

object GraphNode:
  private def rules(r: GraphNode): List[CoreError] =
    Checks.kindIs("nodeId", r.nodeId, r.nodeType.idKind) ++ Checks.nonBlank("label", r.label) ++
      r.properties.toList.flatMap(p => Checks.nonBlank("properties.key", p.key)) ++
      Checks.distinct("properties", r.properties.map(_.key)) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[GraphNode] =
    RecordContract.of[GraphNode]("GraphNode", SchemaVersions.GraphNode, provenance = true)(
      _.schemaVersion
    )(rules)

/** An edge of the scholarly graph.
  *
  *   - `(fromId, toId)` kinds must be one of `edgeType.endpoints`. For undirected edge types
  *     (`COAUTHORED_WITH`) the endpoints must be in canonical order `fromId < toId` (same rule
  *     as [[ResearcherPair]]).
  *   - `window` and `policyVersion` are required for windowed edge types and must be absent
  *     otherwise.
  *   - `edgeId` = [[StableIds.graphEdgeId]] of `(edgeType, fromId, toId, window,
  *     policyVersion)`; for `COAUTHORED_WITH` this equals the [[CoauthorEdge]] ID.
  *   - `properties` are string-valued and written with keys in ascending order (see
  *     [[scholarchain.core.wire.CanonicalMaps]]). `COAUTHORED_WITH` edges must carry the keys in
  *     [[GraphEdge.CoauthorKeys]].
  */
final case class GraphEdge(
    schemaVersion: Int,
    edgeId: EdgeId,
    fromId: StableRef,
    edgeType: EdgeType,
    toId: StableRef,
    weight: Option[Double],
    window: Option[TimeWindow],
    policyVersion: Option[String],
    properties: Map[String, String],
    provenance: Provenance
) derives ReadWriter

object GraphEdge:
  /** Required property keys of a `COAUTHORED_WITH` edge. Integer values are canonical decimal
    * strings (`"3"`, never `"03"` or `"3.0"`). `supportingWorksUri` locates the full
    * supporting-work list of this one edge ID in this one window (the edge ID already hashes the
    * window and policy version). Its value is a dataset partition URI plus an `#edgeId=<id>`
    * fragment, for example
    * `s3a://<bucket>/<prefix>/<role>/coauthor_supporting_work/includeProbabilisticMerges=<m>/windowStart=<s>/windowEnd=<e>#edgeId=<id>`.
    * The partition is per window; the rows of that partition matching the fragment are the list,
    * and their count equals `jointPublicationCount`. A reader that ignores the fragment would
    * read every list in the window; the count rule is the guard. The path layout belongs to the
    * graph stage. Validation (`Checks.uri`) checks only that it is an absolute URI; the URI is
    * not hashed by any stable ID.
    */
  object CoauthorKeys:
    val JointPublicationCount = "jointPublicationCount"
    val FirstCollaborationYear = "firstCollaborationYear"
    val LastCollaborationYear = "lastCollaborationYear"
    val SupportingWorksUri = "supportingWorksUri"
    val all: Seq[String] =
      Seq(JointPublicationCount, FirstCollaborationYear, LastCollaborationYear, SupportingWorksUri)

  private def canonicalLong(key: String, v: String): Either[CoreError, Long] =
    v.toLongOption
      .filter(_.toString == v)
      .toRight(CoreError.InvalidField(s"properties.$key", s"expected a canonical integer: '$v'"))

  private def coauthorProperties(r: GraphEdge): List[CoreError] =
    val missing = CoauthorKeys.all.filterNot(r.properties.contains)
    if missing.nonEmpty then
      List(
        CoreError.InvalidField(
          "properties",
          s"${r.edgeType.wire} requires ${missing.mkString(", ")}"
        )
      )
    else
      val p = r.properties
      val parsed = for
        joint <- canonicalLong(
          CoauthorKeys.JointPublicationCount,
          p(CoauthorKeys.JointPublicationCount)
        )
        first <- canonicalLong(
          CoauthorKeys.FirstCollaborationYear,
          p(CoauthorKeys.FirstCollaborationYear)
        )
        last <- canonicalLong(
          CoauthorKeys.LastCollaborationYear,
          p(CoauthorKeys.LastCollaborationYear)
        )
      yield (joint, first, last)
      val numbers = parsed match
        case Left(e) => List(e)
        case Right((joint, first, last)) =>
          val window = r.window.getOrElse(TimeWindow(Int.MinValue, Int.MaxValue))
          val windowValid = r.window.exists(w => TimeWindow.check(w).isEmpty)
          if !first.isValidInt || !last.isValidInt then
            List(CoreError.InvalidField("properties", "collaboration years must be Int"))
          else
            Checks.atLeast(s"properties.${CoauthorKeys.JointPublicationCount}", joint, 1) ++
              Rules.collaborationYears(window, windowValid, first.toInt, last.toInt, joint)
      numbers ++ Checks.uri(
        s"properties.${CoauthorKeys.SupportingWorksUri}",
        p(CoauthorKeys.SupportingWorksUri)
      )

  private def rules(r: GraphEdge): List[CoreError] =
    val endpoints =
      if r.edgeType.allows(r.fromId.kind, r.toId.kind) then Nil
      else
        List(
          CoreError.InvalidField(
            "edgeType",
            s"${r.edgeType.wire} does not connect ${r.fromId.kind.prefix}: to ${r.toId.kind.prefix}:"
          )
        )
    val ordering =
      if r.edgeType.directed then Nil
      else
        val c = r.fromId.value.compareTo(r.toId.value)
        if c == 0 then List(CoreError.SelfPair(r.fromId.value))
        else if c > 0 then List(CoreError.NonCanonicalPair(r.fromId.value, r.toId.value))
        else Nil
    val windowErrors = r.window.toList.flatMap(TimeWindow.check)
    val idErrors =
      if windowErrors.nonEmpty then Nil
      else
        StableIds
          .graphEdgeId(r.edgeType, r.fromId, r.toId, r.window, r.policyVersion)
          .fold(List(_), id => Checks.sameId("edgeId", id.value, r.edgeId.value))
    endpoints ++ ordering ++ windowErrors ++ idErrors ++
      r.weight.toList.flatMap(Checks.finiteNonNegative("weight", _)) ++
      r.properties.keys.toList.sorted.flatMap(Checks.token("properties.key", _)) ++
      (if r.edgeType == EdgeType.CoauthoredWith then coauthorProperties(r) else Nil) ++
      // Scoped by edge type: Hadoop writes only CITES edges. The other types are not written yet.
      (if r.edgeType == EdgeType.Cites then Rules.embeddedProvenance(r.provenance, r)
       else Rules.provenance(r.provenance, r))

  given contract: RecordContract[GraphEdge] =
    RecordContract.of[GraphEdge]("GraphEdge", SchemaVersions.GraphEdge, provenance = true)(
      _.schemaVersion
    )(rules)
