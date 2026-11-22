package scholarchain.rag.llm

import com.typesafe.config.ConfigFactory
import munit.FunSuite
import scholarchain.core.config.ConfigLoader
import scholarchain.rag.embedding.{HttpReply, Sleeper, TransportFailure}
import scholarchain.rag.workflow.*
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemorySecretSource
import scholarchain.storage.ports.{Secret, SecretSource}

import java.net.URI
import java.time.Duration

/** The LLM key path: storage's SecretSource, the secret ID from `rag.llm.api-key-secret-id`, a
  * once-per-client cache, and STORE_FAILURE abstentions that never show the key. Offline: the
  * secret store is storage's in-memory fake and the key is a placeholder.
  */
class LlmCredentialsSuite extends FunSuite:
  private val SecretId = "scholarchain/test/llm-api-key"
  private val Placeholder = "test-placeholder-llm-key"
  private val req = LlmRequest("collab-planner.v1", "system", "user", 100)
  private val noSleep: Sleeper = _ => ()

  /** Counts every secret lookup made through it. */
  final class Counting(inner: SecretSource) extends SecretSource:
    var calls = 0
    def secretString(id: String): Either[StorageError, Secret] =
      calls += 1
      inner.secretString(id)

  final class Canned(status: Int = 200) extends LlmTransport:
    var sent = 0
    def post(uri: URI, headers: Seq[(String, String)], body: String, timeout: Duration) =
      sent += 1
      val ok = ujson.write(
        ujson.Obj(
          "model" -> "m",
          "content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> "x")),
          "usage" -> ujson.Obj("input_tokens" -> 1, "output_tokens" -> 1),
          "stop_reason" -> "end_turn"
        )
      )
      Right[TransportFailure, HttpReply](
        if status == 200 then HttpReply(200, Map.empty, ok)
        else HttpReply(status, Map.empty, """{"error":{"message":"bad key"}}""")
      )

  private def settings(id: Option[String]) = AnthropicSettings("claude-test-model", id)
  private def source = Counting(InMemorySecretSource(Map(SecretId -> Placeholder)))

  test("the key comes from storage's SecretSource and is fetched once per client instance") {
    val s = source
    val t = Canned()
    val c = AnthropicMessagesClient(
      settings(Some(SecretId)),
      LlmKeySource.fromSecretSource(s),
      t,
      noSleep
    )
    (1 to 3).foreach(_ => assert(c.complete(req).isRight))
    assertEquals(s.calls, 1)
    assertEquals(c.keyLookups, 1)
    assertEquals(t.sent, 3)
  }

  test("a second client instance makes its own single lookup") {
    val s = source
    val ks = LlmKeySource.fromSecretSource(s)
    AnthropicMessagesClient(settings(Some(SecretId)), ks, Canned(), noSleep).complete(req)
    AnthropicMessagesClient(settings(Some(SecretId)), ks, Canned(), noSleep).complete(req)
    assertEquals(s.calls, 2)
  }

  test("no secret ID configured: CredentialsUnavailable before any secret or network access") {
    val s = source
    val t = Canned()
    val c = AnthropicMessagesClient(settings(None), LlmKeySource.fromSecretSource(s), t, noSleep)
    c.complete(req) match
      case Left(LlmError.CredentialsUnavailable(m)) => assert(m.contains("not set"), m)
      case other => fail(s"unexpected $other")
    assertEquals((s.calls, t.sent), (0, 0))
  }

  test(
    "a lookup failure is CredentialsUnavailable, names neither the ID nor the key, and is not cached"
  ) {
    val s = Counting(InMemorySecretSource(Map.empty))
    val t = Canned()
    val c = AnthropicMessagesClient(
      settings(Some(SecretId)),
      LlmKeySource.fromSecretSource(s),
      t,
      noSleep
    )
    val e1 = c.complete(req)
    val e2 = c.complete(req)
    Seq(e1, e2).foreach {
      case Left(LlmError.CredentialsUnavailable(m)) =>
        assert(!m.contains(SecretId) && !m.contains(Placeholder), m)
        assert(m.contains("not found"), m)
      case other => fail(s"unexpected $other")
    }
    assertEquals((s.calls, t.sent), (2, 0))
  }

  test("a secret that is not a usable key is refused without showing its value") {
    val bad = "has whitespace inside"
    val s = InMemorySecretSource(Map(SecretId -> bad))
    LlmKeySource.fromSecretSource(s).apiKey(SecretId) match
      case Left(m) => assert(!m.contains(bad), m)
      case Right(_) => fail("expected refusal")
  }

  test("a 401 drops the cached key so the next call fetches it again") {
    val s = source
    val c = AnthropicMessagesClient(
      settings(Some(SecretId)),
      LlmKeySource.fromSecretSource(s),
      Canned(401),
      noSleep
    )
    c.complete(req) match
      case Left(LlmError.Rejected(401, d)) => assert(!d.contains(Placeholder))
      case other => fail(s"unexpected $other")
    c.complete(req)
    assertEquals(s.calls, 2)
  }

  test(
    "the secret ID is read from scholarchain.rag.llm.api-key-secret-id (CHANGE_ME means unset)"
  ) {
    val ref = ConfigLoader.referenceConfig()
    assertEquals(AnthropicSettings.fromConfig(ref.resolve()).map(_.apiKeySecretId), Right(None))
    val set = ConfigFactory
      .parseString(s"""scholarchain.rag.llm.api-key-secret-id = "$SecretId"""")
      .withFallback(ref)
      .resolve()
    assertEquals(AnthropicSettings.fromConfig(set).map(_.apiKeySecretId), Right(Some(SecretId)))
    val bad = ConfigFactory
      .parseString("""scholarchain.rag.llm.api-key-secret-id = "not a secret id!"""")
      .withFallback(ref)
      .resolve()
    assert(AnthropicSettings.fromConfig(bad).isLeft)
  }

  private def workflowWith(client: LlmClient): WorkflowResponse =
    val s = CollabWorld.stores()
    CollaborationWorkflow(
      s.ports,
      client,
      CollabWorld.embedder,
      clock = CollabWorld.tickingClock(),
      now = () => CollabWorld.Now
    ).run(WorkflowRequest("cred-test-1", "How many publications does Ada Graphwell have?"))

  test("the workflow abstains with STORE_FAILURE when no secret ID is configured") {
    val t = Canned()
    val r = workflowWith(
      AnthropicMessagesClient(settings(None), LlmKeySource.fromSecretSource(source), t, noSleep)
    )
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.StoreFailure))
    assert(r.abstention.get.detail.contains("LLM API key unavailable"), r.abstention.get.detail)
    assertEquals(t.sent, 0)
    assert(r.auditWritten)
  }

  test(
    "the workflow abstains with STORE_FAILURE when the secret store fails, and never shows the key"
  ) {
    val failing: SecretSource =
      _ => Left(StorageError.RetriesExhausted("secretsmanager:GetSecretValue", 3, "throttled"))
    val r = workflowWith(
      AnthropicMessagesClient(
        settings(Some(SecretId)),
        LlmKeySource.fromSecretSource(failing),
        Canned(),
        noSleep
      )
    )
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.StoreFailure))
    val everything = ujson.write(r.toJson) + ujson.write(r.audit.toJson)
    assert(!everything.contains(Placeholder))
    assert(!everything.contains(SecretId))
  }

  test("with a key the client is accepted by the workflow (the planner call is sent)") {
    val t = Canned()
    val r = workflowWith(
      AnthropicMessagesClient(
        settings(Some(SecretId)),
        LlmKeySource.fromSecretSource(source),
        t,
        noSleep
      )
    )
    // The canned reply "x" is not a plan, so the workflow abstains after the bounded retries.
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.PlanInvalid))
    assertEquals(t.sent, 3)
    assert(!ujson.write(r.toJson).contains(Placeholder))
  }
