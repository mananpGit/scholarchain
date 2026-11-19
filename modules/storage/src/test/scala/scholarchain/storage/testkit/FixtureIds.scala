package scholarchain.storage.testkit

import scholarchain.core.ids.*
import scholarchain.core.model.{EdgeType, SourceType, TimeWindow}

/** Resolves the symbolic tokens of the committed fixture rows to real core IDs, so the fixture
  * files stay readable and every ID is computed by the production formulas. Fields are separated
  * by `|` (a `:`-separated token with digits would look like an Ivy coordinate to the build's
  * version-literal scanner):
  *
  * {{{
  * {{res|alice}} {{work|w1}} {{ven|v1}} {{topic|t1}} {{inst|i1}} {{mnt|m1}}
  * {{edge|AUTHORED|res|alice|work|w1}}       unwindowed edge ID (graphEdgeId with no window)
  * {{coedge|alice|bob|2016|2020}}            COAUTHORED_WITH edge ID, policy pv1
  * {{low|alice|bob}} {{high|alice|bob}}      canonical pair ends
  * {{swuri|alice|bob|2016|2020}}             supportingWorksUri of that edge (Phase 6 convention)
  * {{mturi|alice|2016|2020}}                 maximumTeamWorksUri of that researcher and window
  * }}}
  */
object FixtureIds:
  val Policy = "pv1"
  val Target = "s3a://example-phase6-bucket/scholarchain/phase-06/export"

  /** Where the fixture Round 4 files "really" are (the test value of `--actual-export-uri`). */
  val Actual = "s3://example-phase6-bucket/scholarchain/phase-06/stage-b/a01/round-4/export"

  /** A manifest pointer rewritten to the actual export root (what the loaders must store). */
  def actual(pointer: String): String =
    Actual + pointer.stripPrefix(Target)

  private def key(src: SourceType, k: String) =
    SourceKey.of(src, k).fold(e => throw AssertionError(e.toString), identity)

  def res(n: String): ResearcherId = StableIds.researcherId(key(SourceType.Dblp, s"homepages/$n"))
  def work(n: String): WorkId =
    StableIds.workId(WorkAnchor.Source(key(SourceType.Dblp, s"conf/x/$n")))
  def ven(n: String): VenueId = StableIds.venueId(key(SourceType.Dblp, s"conf/$n"))
  def topic(n: String): TopicId = StableIds.topicId(key(SourceType.Dblp, s"topic/$n"))
  def inst(n: String): InstitutionId = StableIds.institutionId(key(SourceType.Dblp, s"inst/$n"))
  def mnt(n: String): MentionId =
    StableIds
      .mentionId(key(SourceType.Dblp, s"conf/x/$n"), 0)
      .fold(e => throw AssertionError(e.toString), identity)

  def ref(kind: String, n: String): StableRef = kind match
    case "res" => res(n).asRef
    case "work" => work(n).asRef
    case "ven" => ven(n).asRef
    case "topic" => topic(n).asRef
    case "inst" => inst(n).asRef
    case "mnt" => mnt(n).asRef
    case other => throw AssertionError(s"unknown kind $other")

  def pair(a: String, b: String): ResearcherPair =
    ResearcherPair.of(res(a), res(b)).fold(e => throw AssertionError(e.toString), identity)

  def coedge(a: String, b: String, s: Int, e: Int): EdgeId =
    StableIds
      .coauthorEdgeId(pair(a, b), TimeWindow(s, e), Policy)
      .fold(x => throw AssertionError(x.toString), identity)

  def edge(tpe: String, k1: String, n1: String, k2: String, n2: String): EdgeId =
    val t = EdgeType.values.find(_.wire == tpe).getOrElse(throw AssertionError(tpe))
    StableIds
      .edgeId(t, ref(k1, n1), ref(k2, n2))
      .fold(e => throw AssertionError(e.toString), identity)

  def swuri(a: String, b: String, s: Int, e: Int): String =
    s"$Target/primary-refined/coauthor_supporting_work/includeProbabilisticMerges=false/windowStart=$s/windowEnd=$e#edgeId=${coedge(a, b, s, e).value}"

  def mturi(r: String, s: Int, e: Int): String =
    s"$Target/primary-refined/researcher_max_team_work/includeProbabilisticMerges=false/windowStart=$s/windowEnd=$e#researcherId=${res(r).value}"

  private val Token = "\\{\\{([^{}]+)\\}\\}".r

  def resolveToken(t: String): String = t.split('|').toList match
    case List("res", n) => res(n).value
    case List("work", n) => work(n).value
    case List("ven", n) => ven(n).value
    case List("topic", n) => topic(n).value
    case List("inst", n) => inst(n).value
    case List("mnt", n) => mnt(n).value
    case List("edge", tpe, k1, n1, k2, n2) => edge(tpe, k1, n1, k2, n2).value
    case List("coedge", a, b, s, e) => coedge(a, b, s.toInt, e.toInt).value
    case List("low", a, b) => pair(a, b).low.value
    case List("high", a, b) => pair(a, b).high.value
    case List("swuri", a, b, s, e) => swuri(a, b, s.toInt, e.toInt)
    case List("mturi", r, s, e) => mturi(r, s.toInt, e.toInt)
    case _ => throw AssertionError(s"unknown fixture token {{$t}}")

  def resolve(text: String): String = Token.replaceAllIn(
    text,
    m => java.util.regex.Matcher.quoteReplacement(resolveToken(m.group(1)))
  )
