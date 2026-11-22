package scholarchain.services.app

import scholarchain.storage.StorageError
import scholarchain.storage.ports.collab.QueryAuditStore

/** The failure class of a storage error for runtime messages (readiness, startup logs). Fixed
  * text only: never a key, path, table, bucket, secret or service message.
  */
object FailureKinds:
  def of(e: StorageError): String = e match
    case _: StorageError.NotFound => "not found"
    case _: StorageError.MissingOrForbidden => "missing or forbidden"
    case _: StorageError.InvalidRecord => "invalid or unreadable record"
    case _: StorageError.RetriesExhausted => "retries exhausted"
    case _: StorageError.ServiceFailure => "service failure"
    case _: StorageError.Unsupported => "unsupported configuration"
    case _: StorageError.TooLarge => "too large"
    case _ => "store error"

  /** The collaboration snapshot's own load message (review m-7). */
  def snapshot(e: StorageError): String = e match
    case _: StorageError.NotFound => "snapshot not loaded (manifest or part not found)"
    case _: StorageError.InvalidRecord | _: StorageError.TooLarge =>
      "snapshot not loaded (invalid or unreadable snapshot)"
    case _: StorageError.MissingOrForbidden => "snapshot not loaded (access denied)"
    case _ => s"snapshot not loaded (${of(e)})"

/** How the QueryAudit store is wired, from `storage.dynamodb.tables.query-audit`
  * (`ServicesConfig.queryAuditTable`).
  *
  * No answer is served without its audit, so only [[Wired]] can answer queries. In every other
  * case `POST /v1/query` is refused up front with 503 `AUDIT_UNAVAILABLE` (review MJ-1: no
  * planning, store read, model or embedding call, and no circuit-breaker admission) and
  * readiness is not ready.
  *
  *   - [[NotConfigured]]: the key is unset.
  *   - [[ConfiguredNotWired]]: the key is set but storage's `RequestPathReads.queryAudit` refused
  *     to build the store; `reason` is a fixed failure class, never the table name.
  *   - [[Wired]]: the store is built over the configured table.
  *
  * A wired store that fails at write time is still the workflow's own `AUDIT_UNAVAILABLE`
  * abstention (503, counted against the breaker).
  */
enum AuditWiring:
  case NotConfigured
  case ConfiguredNotWired(reason: String)
  case Wired

  def ready: Boolean = this == AuditWiring.Wired

object AuditWiring:
  /** The wiring and the store for a configured table name and a store factory. */
  def resolve(
      table: Option[String],
      build: String => Either[StorageError, QueryAuditStore]
  ): (AuditWiring, Option[QueryAuditStore]) =
    table match
      case None => (NotConfigured, None)
      case Some(name) =>
        val built =
          try build(name)
          catch
            case scala.util.control.NonFatal(e) =>
              Left(StorageError.ServiceFailure("query-audit", e.getClass.getSimpleName))
        built match
          case Right(store) => (Wired, Some(store))
          case Left(e) => (ConfiguredNotWired(FailureKinds.of(e)), None)

  /** The readiness check (fixed text; the table name is never shown). */
  def check(w: AuditWiring): ReadinessCheck =
    ReadinessCheck.of("query-audit")(w match
      case NotConfigured =>
        (false, "no QueryAudit table is configured; queries are refused with AUDIT_UNAVAILABLE")
      case ConfiguredNotWired(reason) =>
        (false, s"the QueryAudit store could not be built ($reason); queries are refused")
      case Wired => (true, "wired"))
