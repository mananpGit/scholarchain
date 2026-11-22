package scholarchain.rag.workflow

/** Helpers for scripted (offline) model replies. A scripted synthesis reply is a function of the
  * rendered prompt, like a model that reads the bundle: [[PromptView]] parses the evidence lines
  * so a script can cite the right handles and copy (or, in adversarial cases, deliberately miscopy)
  * stored values. No script reads the stores directly.
  */
final case class EvidenceLine(
    handle: String,
    kind: String,
    subjects: Seq[String],
    window: Option[String],
    facts: Map[String, String]
)

final case class PromptView(user: String):
  private val Det =
    "^\\[(E[0-9]+)\\] (\\S+)(?: subjects=(\\S+))?(?: window=([0-9]{4}-[0-9]{4}))? \\| (.*)$".r
  private val Sem = "^\\[(S[0-9]+)\\] semantic score=(\\S+) (.*)$".r
  private val Stored = "^\\[(\\S+) (\\w+)\\] (.*)$".r

  /** The lines of the stored-text fence (`collab-evidence-render.v2`), only between its markers. */
  lazy val storedText: Seq[(String, String, String)] =
    user.linesIterator
      .dropWhile(_ != EvidenceRenderer.TextOpen)
      .drop(1)
      .takeWhile(_ != EvidenceRenderer.TextClose)
      .toSeq
      .collect { case Stored(key, field, text) => (key, field, text) }

  /** Display names of resolved researchers, by researcher ID (from the stored-text fence). */
  lazy val names: Map[String, String] =
    storedText.collect { case (id, "displayName", n) if id.startsWith("res:") => id -> n }.toMap

  /** Evidence lines with their stored-text facts (and non-ID subjects) merged back in, so scripts
    * read one item the way a model reads the deterministic line and its fenced text together.
    */
  lazy val lines: Seq[EvidenceLine] = rawLines.map { l =>
    val text = storedText.filter(_._1 == l.handle)
    l.copy(
      subjects = text
        .collectFirst { case (_, "subjects", s) => s.split(',').toSeq }
        .getOrElse(l.subjects),
      facts = l.facts ++ text.collect { case (_, f, v) if f != "subjects" => f -> v }
    )
  }

  private lazy val rawLines: Seq[EvidenceLine] = user.linesIterator.toSeq.flatMap {
    case Det(h, kind, subj, w, facts) =>
      Some(
        EvidenceLine(
          h,
          kind,
          Option(subj).toSeq.flatMap(_.split(',')),
          Option(w),
          facts
            .split("; ")
            .toSeq
            .flatMap { kv =>
              kv.indexOf('=') match
                case -1 => None
                case i => Some(kv.take(i) -> kv.drop(i + 1))
            }
            .toMap
        )
      )
    case Sem(h, score, rest) =>
      Some(
        EvidenceLine(
          h,
          "semantic",
          Nil,
          None,
          rest
            .split(' ')
            .toSeq
            .flatMap(kv =>
              kv.indexOf('=') match
                case -1 => None
                case i => Some(kv.take(i) -> kv.drop(i + 1))
            )
            .toMap + ("score" -> score)
        )
      )
    case _ => None
  }

  def find(
      kind: String,
      subject: Option[String] = None,
      window: Option[String] = None,
      has: String = ""
  ): Option[EvidenceLine] =
    lines.find(l =>
      l.kind == kind && subject.forall(l.subjects.contains) && window.forall(w =>
        l.window.contains(w)
      ) &&
        (has.isEmpty || l.facts.contains(has))
    )

  def all(kind: String): Seq[EvidenceLine] = lines.filter(_.kind == kind)

  def semantic(entity: String): Option[EvidenceLine] =
    lines.find(l => l.kind == "semantic" && l.facts.get("entityId").contains(entity))

  def firstSemantic: Option[EvidenceLine] = lines.find(_.kind == "semantic")

object Scripted:
  def value(
      subject: String,
      field: String,
      v: ujson.Value,
      window: String = "1000-2027"
  ): ujson.Obj =
    ujson.Obj("subject" -> subject, "field" -> field, "value" -> v, "window" -> window)

  def num(s: String): ujson.Value =
    s.toDoubleOption.map(ujson.Num(_)).getOrElse(ujson.Str(s))

  /** A `collab-answer-draft.v3` claim: a type, one handle and one bound value (fix round 4; the v2
    * `claim(type, text, ...)` helper is gone, because v3 has no text).
    */
  def fact(tpe: String, handle: String, v: ujson.Obj): ujson.Obj =
    ujson.Obj("type" -> tpe, "evidence" -> ujson.Arr(handle), "values" -> ujson.Arr(v))

  /** A v3 semantic-description claim: one S handle, no values. */
  def describe(handle: String): ujson.Obj =
    ujson.Obj(
      "type" -> "semantic-description",
      "evidence" -> ujson.Arr(handle),
      "values" -> ujson.Arr()
    )

  /** A copy of `c` with one more key: an attempt to send prose (or any other channel) alongside the
    * typed output, which the v3 parser must refuse.
    */
  def withKey(c: ujson.Obj, key: String, x: ujson.Value): ujson.Obj =
    val o = ujson.read(ujson.write(c)).obj
    o(key) = x
    o

  /** A raw claim object, for shape attacks the helpers above cannot express. */
  def rawClaim(fields: (String, ujson.Value)*): ujson.Obj = ujson.Obj.from(fields)

  def draft(claims: ujson.Obj*): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> WorkflowVersions.AnswerDraftSchema,
        "claims" -> ujson.Arr.from(claims)
      )
    )

  def plan(
      ops: Seq[String],
      names: Seq[String] = Nil,
      windows: Seq[(Int, Int)] = Nil,
      topic: Option[String] = None,
      institution: Option[String] = None,
      metric: Option[String] = None,
      limit: Option[Int] = None
  ): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> WorkflowVersions.QueryPlanSchema,
        "operations" -> ujson.Arr.from(ops.map(ujson.Str(_))),
        "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
        "windows" -> ujson.Arr.from(
          windows.map((a, b) => ujson.Obj("startYear" -> a, "endYear" -> b))
        ),
        "topic" -> topic.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "venue" -> ujson.Null,
        "institution" -> institution.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "rankingMetric" -> metric.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "limit" -> limit.fold[ujson.Value](ujson.Null)(ujson.Num(_))
      )
    )

  /** A client that answers the planner from `planner` (in order, last repeated) and the synthesis
    * prompt with `synth(view)` (in order of attempts, last repeated).
    */
  def client(planner: Seq[String], synth: Seq[PromptView => String]): ScriptedLlmClient =
    var p = 0
    var s = 0
    ScriptedLlmClient(
      "scripted-fixture-model",
      r =>
        if r.promptLabel == WorkflowVersions.PlannerPrompt then
          val reply = planner(math.min(p, planner.size - 1)); p += 1; Right(reply)
        else if r.promptLabel == WorkflowVersions.SynthesisPrompt && synth.nonEmpty then
          val f = synth(math.min(s, synth.size - 1)); s += 1; Right(f(PromptView(r.user)))
        else Left(LlmError.Unavailable(s"no script for ${r.promptLabel}"))
    )
