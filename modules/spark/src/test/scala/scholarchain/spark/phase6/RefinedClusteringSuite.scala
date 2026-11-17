package scholarchain.spark.phase6

import org.apache.spark.sql.types.StringType
import scholarchain.core.ids.{SourceKey, StableIds}
import scholarchain.core.model.SourceType
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

class RefinedClusteringSuite extends munit.FunSuite:

  private val Orcid = "0000-0002-1825-0097"
  private def rid(source: SourceType, key: String): String =
    StableIds.researcherId(SourceKey.of(source, key).toOption.get).value

  private val mentionSchema = schema(
    "mentionId" -> StringType,
    "phase5ClusterId" -> StringType,
    "source" -> StringType,
    "orcid" -> StringType,
    "sourceAuthorKey" -> StringType,
    "rawName" -> StringType
  )
  // P1 = {1,2,3,4}: exact 1-2, det 3-4, probabilistic bridge 2-3.
  // P2 = {5,6,7}: exact 5-6, det 6-7 (no bridge). Exact 4-5 crosses P1/P2 and must never merge.
  // P3 = {8} with no anchor. P4 = {9} and P5 = {10} select the same DBLP key.
  private lazy val mentions = df(
    mentionSchema,
    Seq(mnt(1), "rcl:p1", "dblp", Orcid, "Ann Lee 0001", "Ann Lee"),
    Seq(mnt(2), "rcl:p1", "dblp", null, "Ann Lee 0001", "Ann Lee"),
    Seq(mnt(3), "rcl:p1", "openalex", null, "A123", "A. Lee"),
    Seq(mnt(4), "rcl:p1", "openalex", null, "A123", "A. Lee"),
    Seq(mnt(5), "rcl:p2", "dblp", null, "Bob Ray", "Bob Ray"),
    Seq(mnt(6), "rcl:p2", "dblp", null, "Bob Ray", "Bob Ray"),
    Seq(mnt(7), "rcl:p2", "dblp", null, "Bob Ray", "B. Ray"),
    Seq(mnt(8), "rcl:p3", "crossref", null, null, "C. Doe"),
    Seq(mnt(9), "rcl:p4", "dblp", null, "Wei Wang", "Wei Wang"),
    Seq(mnt(10), "rcl:p5", "dblp", null, "Wei Wang", "Wei Wang")
  )
  private val pairSchema =
    schema("lowId" -> StringType, "highId" -> StringType, "matchPath" -> StringType)
  private lazy val links = df(
    pairSchema,
    Seq(mnt(1), mnt(2), "exact-id"),
    Seq(mnt(3), mnt(4), "deterministic-bibliographic"),
    Seq(mnt(2), mnt(3), "probabilistic"),
    Seq(mnt(5), mnt(6), "exact-id"),
    Seq(mnt(6), mnt(7), "deterministic-bibliographic"),
    Seq(mnt(4), mnt(5), "exact-id")
  )

  private def refine(includeProbabilistic: Boolean) =
    val merge =
      if includeProbabilistic then links
      else
        links.where(
          org.apache.spark.sql.functions
            .col("matchPath")
            .isin("exact-id", "deterministic-bibliographic")
        )
    RefinedClustering.refine(LocalSpark.session, mentions, merge.select("lowId", "highId"), 4)

  private def groups(includeProbabilistic: Boolean): Map[String, (Set[String], String)] =
    rows(refine(includeProbabilistic).select("researcherId", "mentionId", "anchorKind"))
      .groupBy(_.getString(0))
      .map((r, rs) => r -> (rs.map(_.getString(1)).toSet, rs.head.getString(2)))

  test("pure components: union-find keyed by the smallest member") {
    val got = RefinedClustering.components(
      Seq("d", "a", "c", "b", "e"),
      Seq("a" -> "b", "c" -> "d", "b" -> "a")
    )
    assertEquals(got, Map("a" -> "a", "b" -> "a", "c" -> "c", "d" -> "c", "e" -> "e"))
  }

  test(
    "refined: a probabilistic bridge splits P1, P2 stays whole, nothing crosses Phase 5 clusters"
  ) {
    val g = groups(includeProbabilistic = false)
    assertEquals(
      g,
      Map(
        rid(SourceType.Orcid, Orcid) -> (Set(mnt(1), mnt(2)), "orcid"),
        rid(SourceType.OpenAlex, "A123") -> (Set(mnt(3), mnt(4)), "source-author-key"),
        rid(SourceType.Dblp, "Bob Ray") -> (Set(mnt(5), mnt(6), mnt(7)), "source-author-key"),
        rid(SourceType.Crossref, mnt(8)) -> (Set(mnt(8)), "mention-fallback-no-anchor"),
        rid(SourceType.Dblp, mnt(9)) -> (Set(mnt(9)), "mention-fallback-shared-anchor"),
        rid(SourceType.Dblp, mnt(10)) -> (Set(mnt(10)), "mention-fallback-shared-anchor")
      )
    )
  }

  test("full mode: probabilistic accepts merge inside P1 only") {
    val g = groups(includeProbabilistic = true)
    assertEquals(g(rid(SourceType.Orcid, Orcid)), (Set(mnt(1), mnt(2), mnt(3), mnt(4)), "orcid"))
    assertEquals(g(rid(SourceType.Dblp, "Bob Ray"))._1, Set(mnt(5), mnt(6), mnt(7)))
    assertEquals(g.size, 5)
  }

  test("a conflict pair never shares a refined cluster (and the check is not vacuous)") {
    val conflict = df(schema("lowId" -> StringType, "highId" -> StringType), Seq(mnt(1), mnt(4)))
    assertEquals(RefinedClustering.conflictsSharingResearcher(conflict, refine(false)).count(), 0L)
    assertEquals(RefinedClustering.conflictsSharingResearcher(conflict, refine(true)).count(), 1L)
  }

  test("display name is the most frequent raw name, ties broken by the smaller name") {
    val names = rows(refine(false).select("mentionId", "displayName"))
      .map(r => r.getString(0) -> r.getString(1))
      .toMap
    assertEquals(names(mnt(7)), "Bob Ray")
    assertEquals(names(mnt(3)), "A. Lee")
  }
