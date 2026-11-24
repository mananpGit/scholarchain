package scholarchain.rag.workflow

/** One model call: a system prompt, one user message, and an output-token cap. `promptLabel` is
  * the versioned template label (for the audit). No sampling setting is sent, so model output is
  * not guaranteed to be deterministic: reproducibility rests on the recorded prompt template label,
  * the model ID and the audit, and claim verification checks every claim whatever the model wrote.
  */
final case class LlmRequest(
    promptLabel: String,
    system: String,
    user: String,
    maxOutputTokens: Int,
    timeBudgetMillis: Option[Long] = None
):
  require(maxOutputTokens >= 1, "maxOutputTokens must be >= 1")
  require(timeBudgetMillis.forall(_ >= 0), "timeBudgetMillis must be >= 0")

/** One model reply. Token counts are the provider's, when it reports them. `stopReason` is the
  * provider's stop reason (`end_turn`, `max_tokens`, ...).
  */
final case class LlmReply(
    text: String,
    modelId: String,
    inputTokens: Option[Long],
    outputTokens: Option[Long],
    stopReason: Option[String]
)

/** Why a model call failed. Messages never contain the API key or the prompt. */
enum LlmError:
  case Unavailable(reason: String)
  case Rejected(status: Int, detail: String)
  case Transport(reason: String)
  case InvalidResponse(reason: String)

  /** The API key could not be obtained (no secret ID configured, or the secret store failed). A
    * store failure, not a model failure: the workflow abstains with STORE_FAILURE. `reason` never
    * holds the key.
    */
  case CredentialsUnavailable(reason: String)

  /** The call's time budget (`LlmRequest.timeBudgetMillis`) ran out, or could not cover a retry. */
  case Timeout(reason: String)

  /** A fixed message per error kind (fix round 2, item 4): it never holds provider, transport or
    * secret-store text, so it may reach an abstention detail. Only the HTTP status (a number) is
    * kept.
    */
  def summary: String = this match
    case Timeout(_) => "model call timed out"
    case Unavailable(_) => "model unavailable"
    case CredentialsUnavailable(_) => "LLM API key unavailable"
    case Rejected(s, _) => s"model request rejected with HTTP $s"
    case Transport(_) => "model transport failure"
    case InvalidResponse(_) => "invalid model response"

  def describe: String = this match
    case Timeout(r) => s"model call timed out: $r"
    case Unavailable(r) => s"model unavailable: $r"
    case CredentialsUnavailable(r) => s"LLM API key unavailable: $r"
    case Rejected(s, d) => s"model request rejected with HTTP $s: $d"
    case Transport(r) => s"model transport failure: $r"
    case InvalidResponse(r) => s"invalid model response: $r"

object LlmError:
  /** The longest provider detail written to the adapter's rejection log (the only place the
    * provider's message may appear; it never reaches an error, a summary or an abstention).
    */
  val MaxDetailChars: Int = 300

  /** Whitespace (including tab, newline and other space separators) becomes a space; every other
    * control character and every Unicode format character (for example U+200B, U+202E, U+FEFF)
    * is removed, so text either side of it joins; space runs collapse to one; ends are trimmed.
    * Works on code points, so a supplementary format character is removed whole.
    */
  def sanitize(s: String): String =
    val out = new java.lang.StringBuilder
    Option(s).getOrElse("").codePoints.forEach { cp =>
      if Character.isWhitespace(cp) || Character.isSpaceChar(cp) then out.append(' ')
      else if Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT then ()
      else out.appendCodePoint(cp)
    }
    out.toString.replaceAll(" +", " ").trim

  /** At most [[MaxDetailChars]] characters: a longer text is cut and ends with `...`. A cut never
    * leaves a lone high surrogate.
    */
  def bounded(s: String): String =
    if s.length <= MaxDetailChars then s
    else
      val cut = s.take(MaxDetailChars - 3)
      val safe = if cut.nonEmpty && Character.isHighSurrogate(cut.last) then cut.init else cut
      safe + "..."

/** Port: a text-generation model. The production adapter is
  * [[scholarchain.rag.llm.AnthropicMessagesClient]]; tests and the offline benchmark use
  * [[ScriptedLlmClient]]. No implementation may request or return hidden reasoning: the workflow
  * reads only `text`.
  */
trait LlmClient:
  def modelId: String
  def complete(request: LlmRequest): Either[LlmError, LlmReply]

/** An offline model whose replies are a function of the request (test and benchmark use). It
  * counts calls and reports token counts as `ceil(chars / 4)` so budget accounting is exercised.
  */
final class ScriptedLlmClient(val modelId: String, respond: LlmRequest => Either[LlmError, String])
    extends LlmClient:
  private var n = 0
  def calls: Int = synchronized(n)

  def complete(request: LlmRequest): Either[LlmError, LlmReply] =
    synchronized(n += 1)
    respond(request).map { text =>
      LlmReply(
        text,
        modelId,
        Some(TokenBudget.approxTokens(request.system) + TokenBudget.approxTokens(request.user)),
        Some(TokenBudget.approxTokens(text)),
        Some("end_turn")
      )
    }

object ScriptedLlmClient:
  /** A client that serves the given replies for one prompt label in order, then repeats the last. */
  def sequence(modelId: String, replies: Map[String, Seq[String]]): ScriptedLlmClient =
    val served = collection.mutable.Map.empty[String, Int].withDefaultValue(0)
    ScriptedLlmClient(
      modelId,
      r =>
        replies.get(r.promptLabel) match
          case None | Some(Seq()) => Left(LlmError.Unavailable(s"no script for ${r.promptLabel}"))
          case Some(rs) =>
            val i = served(r.promptLabel)
            served(r.promptLabel) = i + 1
            Right(rs(math.min(i, rs.size - 1)))
    )

/** Context and token budgets for one question.
  *
  *   - `maxQuestionChars`: longer questions are refused before any call.
  *   - `maxPromptChars`: the rendered user message of one call, checked before sending.
  *   - `plannerOutputTokens`, `synthesisOutputTokens`: `max_tokens` of each call.
  *   - `maxTotalTokens`: input plus output tokens over every call and retry of one question
  *     (provider counts when reported, else `ceil(chars / 4)`); a call that would start above it
  *     is not sent.
  */
final case class TokenBudget(
    maxQuestionChars: Int = 1000,
    maxPromptChars: Int = 24000,
    plannerOutputTokens: Int = 600,
    synthesisOutputTokens: Int = 1500,
    maxTotalTokens: Long = 30000
)

object TokenBudget:
  def approxTokens(s: String): Long = (s.length.toLong + 3) / 4

/** Retry policy for structured output: at most `maxAttempts` calls per stage (the first plus
  * `maxAttempts - 1` retries). Only a malformed or invalid output is retried; a transport or
  * provider failure ends the stage (the adapter has its own transport retry).
  */
final case class StructuredRetryPolicy(maxAttempts: Int = 3):
  require(maxAttempts >= 1 && maxAttempts <= 5, "maxAttempts must be in [1, 5]")

/** Token and call accounting for one question. */
final class TokenMeter(budget: TokenBudget):
  private var input = 0L
  private var output = 0L
  private var reported = true
  private val attempts = collection.mutable.LinkedHashMap.empty[String, Int]

  def inputTokens: Long = input
  def outputTokens: Long = output
  def total: Long = input + output

  /** Whether every reply reported provider token counts. */
  def providerReported: Boolean = reported
  def attemptsByPrompt: Map[String, Int] = attempts.toMap

  def canSpend(request: LlmRequest): Boolean =
    total + TokenBudget.approxTokens(request.system) + TokenBudget.approxTokens(request.user) +
      request.maxOutputTokens <= budget.maxTotalTokens

  def record(request: LlmRequest, reply: Option[LlmReply]): Unit =
    attempts(request.promptLabel) = attempts.getOrElse(request.promptLabel, 0) + 1
    reply match
      case Some(r) =>
        input += r.inputTokens.getOrElse {
          reported = false
          TokenBudget.approxTokens(request.system) + TokenBudget.approxTokens(request.user)
        }
        output += r.outputTokens.getOrElse { reported = false; TokenBudget.approxTokens(r.text) }
      case None => ()

/** A structured stage that did not produce a valid output. `reasons` are for internal decisions
  * (for example the budget check) and tests; `summary` is the fixed message an abstention detail
  * may show (fix round 2, item 4): it never holds model, provider or store text.
  */
final case class StructuredFailure(
    promptLabel: String,
    attempts: Int,
    reasons: List[String],
    credentialFailure: Boolean = false,
    timedOut: Boolean = false,
    summary: String = StructuredFailure.Invalid
)

object StructuredFailure:
  val Invalid: String = "the output failed validation"
  val Deadline: String = "request deadline reached"
  val PromptTooLarge: String = "prompt exceeds the context budget"
  val TokenBudget: String = "token budget exhausted"
  val TemplateFailed: String = "the prompt template could not be filled"
  val EvidenceTooLarge: String =
    "the evidence bundle cannot be rendered within the context budget"

/** Calls a model for a JSON output and validates it before use, retrying only within the policy.
  *
  * A retry appends this module's own validation messages (never the model's text) to the user
  * message, so a reply cannot steer the next prompt. A reply cut off at the token cap
  * (`stopReason = max_tokens`) is treated as malformed.
  */
object StructuredOutput:
  val MaxFeedbackChars: Int = 600

  def call[A](
      client: LlmClient,
      request: LlmRequest,
      parse: String => Either[List[String], A],
      policy: StructuredRetryPolicy,
      meter: TokenMeter,
      budget: TokenBudget,
      deadline: Option[Deadline] = None,
      minCallMillis: Long = 0
  ): Either[StructuredFailure, (A, LlmReply)] =
    def attempt(n: Int, feedback: List[String]): Either[StructuredFailure, (A, LlmReply)] =
      val user =
        if feedback.isEmpty then request.user
        else
          request.user + "\n\nYOUR PREVIOUS OUTPUT WAS REJECTED BY THE VALIDATOR: " +
            feedback.mkString("; ").take(MaxFeedbackChars) +
            "\nReply again with only the JSON object described above."
      val remaining = deadline.map(_.remaining)
      val r = request.copy(
        user = user,
        timeBudgetMillis = remaining.map(math.max(0L, _)).orElse(request.timeBudgetMillis)
      )
      // No attempt (first or retry) starts when the request deadline cannot cover it.
      if remaining.exists(_ < math.max(1L, minCallMillis)) then
        Left(
          StructuredFailure(
            r.promptLabel,
            n - 1,
            List("request deadline reached"),
            timedOut = true,
            summary = StructuredFailure.Deadline
          )
        )
      else if r.user.length > budget.maxPromptChars then
        Left(
          StructuredFailure(
            r.promptLabel,
            n - 1,
            List("prompt exceeds the context budget"),
            summary = StructuredFailure.PromptTooLarge
          )
        )
      else if !meter.canSpend(r) then
        Left(
          StructuredFailure(
            r.promptLabel,
            n - 1,
            List("token budget exhausted"),
            summary = StructuredFailure.TokenBudget
          )
        )
      else
        client.complete(r) match
          case Left(e) =>
            meter.record(r, None)
            Left(
              StructuredFailure(
                r.promptLabel,
                n,
                List(e.describe),
                credentialFailure = e.isInstanceOf[LlmError.CredentialsUnavailable],
                timedOut = e.isInstanceOf[LlmError.Timeout],
                summary = e.summary
              )
            )
          case Right(reply) =>
            meter.record(r, Some(reply))
            val parsed =
              if reply.stopReason.contains("max_tokens") then
                Left(List("output was truncated at the token limit"))
              else parse(reply.text)
            parsed match
              case Right(a) => Right((a, reply))
              case Left(errs) if n < policy.maxAttempts => attempt(n + 1, errs)
              case Left(errs) => Left(StructuredFailure(r.promptLabel, n, errs))
    attempt(1, Nil)
