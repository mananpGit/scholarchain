package scholarchain.storage.neptune

import scholarchain.core.ids.{EdgeId, ResearcherId}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{GraphParam, ReadQuery}

/** The catalogue of parameterised read queries the runtime may run. Query texts are fixed
  * constants; callers supply only parameters. Every result set is bounded by a `$limit` parameter
  * that the builder caps at [[MaxLimit]].
  *
  * Graph model (bulk-loaded): labels and relationship types are core `NodeType` / `EdgeType` wire
  * names. `COAUTHORED_WITH` is stored once per pair and window, from the lower to the higher
  * researcher ID, so these queries match it without direction.
  */
object GraphQueries:
  val MaxLimit: Int = scholarchain.storage.ports.ReadQuery.MaxLimit

  private def limit(n: Int): Either[StorageError, GraphParam] =
    if n < 1 || n > MaxLimit then
      Left(StorageError.QueryRefused(s"limit must be in [1, $MaxLimit]"))
    else Right(GraphParam.IntP(n.toLong))

  val ResearcherText: String =
    """MATCH (r:RESEARCHER) WHERE id(r) = $researcherId
      |RETURN id(r) AS researcherId, properties(r) AS properties
      |LIMIT 1""".stripMargin

  def researcher(id: ResearcherId): Either[StorageError, ReadQuery] =
    ReadQuery.of(ResearcherText, Map("researcherId" -> GraphParam.Str(id.value)))

  val CoauthorsText: String =
    """MATCH (r:RESEARCHER)-[e:COAUTHORED_WITH]-(c:RESEARCHER)
      |WHERE id(r) = $researcherId AND e.windowStart = $windowStart AND e.windowEnd = $windowEnd
      |RETURN id(c) AS coauthorId, id(e) AS edgeId,
      |  e.jointPublicationCount AS jointPublicationCount,
      |  e.firstCollaborationYear AS firstCollaborationYear,
      |  e.lastCollaborationYear AS lastCollaborationYear,
      |  e.supportingWorksUri AS supportingWorksUri
      |ORDER BY jointPublicationCount DESC, coauthorId ASC
      |LIMIT $limit""".stripMargin

  def coauthors(id: ResearcherId, window: TimeWindow, max: Int): Either[StorageError, ReadQuery] =
    limit(max).flatMap { l =>
      ReadQuery.of(
        CoauthorsText,
        Map(
          "researcherId" -> GraphParam.Str(id.value),
          "windowStart" -> GraphParam.IntP(window.startYear.toLong),
          "windowEnd" -> GraphParam.IntP(window.endYear.toLong),
          "limit" -> l
        )
      )
    }

  val CoauthorEdgeText: String =
    """MATCH (a:RESEARCHER)-[e:COAUTHORED_WITH]->(b:RESEARCHER) WHERE id(e) = $edgeId
      |RETURN id(a) AS lowResearcherId, id(b) AS highResearcherId, properties(e) AS properties
      |LIMIT 1""".stripMargin

  def coauthorEdge(id: EdgeId): Either[StorageError, ReadQuery] =
    ReadQuery.of(CoauthorEdgeText, Map("edgeId" -> GraphParam.Str(id.value)))

  val WorksText: String =
    """MATCH (r:RESEARCHER)-[:AUTHORED]->(w:WORK) WHERE id(r) = $researcherId
      |RETURN id(w) AS workId, w.title AS title, w.year AS year
      |ORDER BY year ASC, workId ASC
      |LIMIT $limit""".stripMargin

  def works(id: ResearcherId, max: Int): Either[StorageError, ReadQuery] =
    limit(max).flatMap(l =>
      ReadQuery.of(WorksText, Map("researcherId" -> GraphParam.Str(id.value), "limit" -> l))
    )

  /** Paths of at most three COAUTHORED_WITH hops in one window between two researchers. The hop
    * bound is a fixed constant of the text, never a parameter, so the traversal stays bounded.
    */
  val PathsText: String =
    """MATCH p = (a:RESEARCHER)-[es:COAUTHORED_WITH*1..3]-(b:RESEARCHER)
      |WHERE id(a) = $fromId AND id(b) = $toId
      |  AND all(e IN es WHERE e.windowStart = $windowStart AND e.windowEnd = $windowEnd)
      |RETURN [n IN nodes(p) | id(n)] AS nodeIds, [e IN es | id(e)] AS edgeIds
      |LIMIT $limit""".stripMargin

  def paths(
      from: ResearcherId,
      to: ResearcherId,
      window: TimeWindow,
      max: Int
  ): Either[StorageError, ReadQuery] =
    limit(max).flatMap { l =>
      ReadQuery.of(
        PathsText,
        Map(
          "fromId" -> GraphParam.Str(from.value),
          "toId" -> GraphParam.Str(to.value),
          "windowStart" -> GraphParam.IntP(window.startYear.toLong),
          "windowEnd" -> GraphParam.IntP(window.endYear.toLong),
          "limit" -> l
        )
      )
    }
