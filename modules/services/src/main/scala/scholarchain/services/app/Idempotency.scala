package scholarchain.services.app

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** One `Idempotency-Key` record: the request fingerprint and the job it started. */
final case class IdempotencyRecord(fingerprint: String, jobId: String)

/** `Idempotency-Key` records of `POST /v1/query` (in memory, this instance only).
  *
  * The client key is separate from the server-generated query ID: the key identifies the client's
  * intent, the query ID identifies one audited workflow run. A record holds the key, a SHA-256
  * fingerprint of the normalised request (question, mode and excerpt flag with defaults filled
  * in, as canonical JSON: keys sorted, no insignificant whitespace) and the job it started.
  *
  * A record lives for `ttlMillis` (`services.idempotency.record-ttl`, longer than the request
  * timeout) and is never dropped before that: when `maxRecords` live records exist, [[put]]
  * refuses the new one (the caller answers 503) instead of evicting a record whose job may still
  * be running, so a retry can never start a second workflow for the same key.
  *
  * Atomicity of "look up, else start a job and record it" is the caller's: [[QueryService]] holds
  * one lock across [[lookup]], job submission and [[put]].
  */
final class IdempotencyStore(ttlMillis: Long, maxRecords: Int, clock: ServiceClock):
  private final case class Rec(record: IdempotencyRecord, at: Long)
  private val records = scala.collection.mutable.LinkedHashMap.empty[String, Rec]

  private def purge(): Unit =
    val now = clock.monotonicMillis()
    records.filterInPlace((_, r) => now - r.at <= ttlMillis)

  def size: Int = synchronized { purge(); records.size }

  def lookup(key: String): Option[IdempotencyRecord] = synchronized {
    purge()
    records.get(key).map(_.record)
  }

  /** Whether a new record can be stored now. */
  def hasRoom: Boolean = synchronized { purge(); records.size < maxRecords }

  /** Stores a new record; `false` (nothing stored) when the key exists or the store is full. */
  def put(key: String, record: IdempotencyRecord): Boolean = synchronized {
    purge()
    if records.contains(key) || records.size >= maxRecords then false
    else
      records.update(key, Rec(record, clock.monotonicMillis()))
      true
  }

object IdempotencyStore:
  val KeyShape: scala.util.matching.Regex = "^[A-Za-z0-9_-]{8,128}$".r

  /** Canonical JSON: object keys sorted at every level, compact. */
  def canonical(v: ujson.Value): ujson.Value = v match
    case o: ujson.Obj => ujson.Obj.from(o.value.toSeq.sortBy(_._1).map((k, x) => k -> canonical(x)))
    case a: ujson.Arr => ujson.Arr.from(a.value.map(canonical))
    case other => other

  def fingerprint(v: ujson.Value): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(ujson.write(canonical(v)).getBytes(UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString
