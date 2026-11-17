package scholarchain.spark.phase6

import org.apache.spark.sql.Column
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*

/** Job 10: text summaries built only from computed tables and source records.
  *
  * A summary row holds `facts`, an array of (name, value, sourceColumns), and `summary`, a text
  * made of fixed words and fact values only. Every `sourceColumns` entry names the column a value
  * came from as `<round>.<table>.<column>` (for example `round-2-flagged.researcher_metrics.publicationCount`).
  * Fixed words never contain a digit, so every digit run in the text must come from a fact
  * ([[untracedNumbers]] checks this in the run). A missing value is written `not available`.
  */
object Summaries:
  val NotAvailable = "not available"

  val FactType: StructType = StructType(
    Seq(
      StructField("name", StringType, nullable = false),
      StructField("value", StringType, nullable = false),
      StructField("sourceColumns", ArrayType(StringType, containsNull = false), nullable = false)
    )
  )

  /** One fact. `value` is cast to string; null becomes [[NotAvailable]]. */
  final case class Fact(name: String, value: Column, sources: Seq[String]):
    require(sources.nonEmpty, s"fact $name has no source column")
    def column: Column =
      struct(
        lit(name).as("name"),
        coalesce(value.cast(StringType), lit(NotAvailable)).as("value"),
        array(sources.map(lit)*).as("sourceColumns")
      )

  /** A text part: fixed words (no digits allowed) or the value of a named fact. */
  sealed trait Part
  final case class Words(text: String) extends Part:
    require(!text.exists(_.isDigit), s"fixed summary words may not contain digits: '$text'")
  final case class Value(fact: String) extends Part

  /** A computed text column (for example a hop list) whose values are also in the facts. */
  final case class Computed(text: Column) extends Part

  /** A count fact followed by its noun phrase: `singular` when the value is exactly `1`, else
    * `plural` (also for 0 and `not available`). Both phrases must be in [[PluralForms]].
    */
  final case class Counted(fact: String, singular: String, plural: String) extends Part:
    require(!(singular + plural).exists(_.isDigit), s"noun phrases may not contain digits")
    require(PluralForms.contains(singular -> plural), s"unregistered plural form $singular/$plural")

  /** Every (singular, plural) noun phrase used after a count in a summary text. */
  val PluralForms: Seq[(String, String)] = Seq(
    "publication" -> "publications",
    "distinct coauthor" -> "distinct coauthors",
    "coauthor occurrence" -> "coauthor occurrences",
    "researcher" -> "researchers",
    "coauthor edge inside" -> "coauthor edges inside",
    "coauthor edge to other communities" -> "coauthor edges to other communities",
    "resolved researcher" -> "resolved researchers",
    "canonical work carries this topic" -> "canonical works carry this topic",
    "researcher authored" -> "researchers authored",
    "hop" -> "hops",
    "supporting work" -> "supporting works"
  )

  /** `n` followed by the singular or plural phrase (for computed text parts). */
  def counted(n: Column, singular: String, plural: String): Column =
    require(PluralForms.contains(singular -> plural), s"unregistered plural form $singular/$plural")
    val v = n.cast(StringType)
    // A missing count is written "<plural>: not available", never "not available <plural>".
    when(v.isNull, lit(s"$plural: $NotAvailable")).otherwise(
      concat(v, lit(" "), when(v === "1", lit(singular)).otherwise(lit(plural)))
    )

  /** Facts array column, summary text column and the distinct sorted source columns. */
  def build(facts: Seq[Fact], template: Seq[Part], extraFacts: Option[Column] = None): Seq[Column] =
    val names = facts.map(_.name).toSet
    template.foreach {
      case Value(f) => require(names(f), s"template refers to unknown fact $f")
      case Counted(f, _, _) => require(names(f), s"template refers to unknown fact $f")
      case _ => ()
    }
    val byName = facts.map(f => f.name -> f).toMap
    val base = array(facts.map(_.column)*)
    val all = extraFacts.fold(base)(e => concat(base, e))
    val text = concat(template.map {
      case Words(t) => lit(t)
      case Value(f) => coalesce(byName(f).value.cast(StringType), lit(NotAvailable))
      case Computed(c) => coalesce(c, lit(NotAvailable))
      case Counted(f, s, p) => counted(byName(f).value, s, p)
    }*)
    Seq(
      all.as("facts"),
      text.as("summary"),
      array_sort(array_distinct(flatten(transform(all, x => x.getField("sourceColumns")))))
        .as("sourceColumns")
    )

  private val Digits = "[0-9]+"

  /** Digit runs of `summary` that occur in no fact value (should be empty). */
  def untracedNumbers(summary: Column, facts: Column): Column =
    array_except(
      regexp_extract_all(summary, lit(Digits), lit(0)),
      flatten(transform(facts, x => regexp_extract_all(x.getField("value"), lit(Digits), lit(0))))
    )

  /** Facts whose source columns are missing or not in `known` (`<round>.<table>.<column>`). */
  def unknownSources(facts: Column, known: Seq[String]): Column =
    filter(
      facts,
      x =>
        size(x.getField("sourceColumns")) === 0 ||
          size(array_except(x.getField("sourceColumns"), array(known.map(lit)*))) > 0
    )

  /** `"a; b; c"` or [[NotAvailable]] for an empty or null list. */
  def listOrNotAvailable(xs: Column): Column =
    when(xs.isNull || size(xs) === 0, lit(NotAvailable)).otherwise(array_join(xs, "; "))

  /** Fixed-precision decimal text of a double (`3` digits), so facts and text agree. */
  def decimal(c: Column): Column = format_string("%.3f", c)

  def modeLabel(includeProbabilisticMerges: Column): Column =
    when(includeProbabilisticMerges, lit("full ER clusters incl. probabilistic merges (secondary)"))
      .otherwise(lit("refined clustering (primary)"))
