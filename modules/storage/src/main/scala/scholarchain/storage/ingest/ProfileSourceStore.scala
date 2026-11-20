package scholarchain.storage.ingest

import scholarchain.core.model.TimeWindow
import scholarchain.storage.ingest.JsonFields.{opt, strArr}
import scholarchain.storage.ports.ObjectStore
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8

/** One JSON Lines shard of one source type. */
final case class ProfileSourceShard(
    sourceType: ProfileSourceType,
    key: String,
    uri: String,
    records: Int,
    sha256: String
)

/** Which part of the export was extracted. `full`: everything. `subset`: the researchers and works
  * of a bounded slice (for example the Neptune subset), identified by a label, the ID counts, and
  * the SHA-256 of the sorted IDs.
  */
final case class ProfileSourceSlice(
    mode: String,
    label: String,
    researcherCount: Option[Int],
    workCount: Option[Int],
    idsSha256: Option[String]
)

object ProfileSourceSlice:
  val Full = "full"
  val Subset = "subset"

/** The manifest of one profile-source extraction run, written next to its shards at
  * `semantic-context/profile-source/run-<hex>/source-manifest.json`. rag reads it to find the
  * shards; its SHA-256 is the input checksum of every run that renders documents from it.
  */
final case class ProfileSourceManifest(
    manifestVersion: Int,
    runId: String,
    stage: String,
    gitCommit: String,
    sourceDataset: String,
    exportRunId: String,
    exportManifestSha256: String,
    inputUris: Seq[String],
    slice: ProfileSourceSlice,
    windows: Seq[TimeWindow],
    shards: Seq[ProfileSourceShard],
    counts: Map[String, Int],
    rejectedRecords: Int,
    rejectedUri: Option[String]
):
  def shardsOf(t: ProfileSourceType): Seq[ProfileSourceShard] = shards.filter(_.sourceType == t)

  def toJson: ujson.Obj = ujson.Obj(
    "manifestVersion" -> manifestVersion,
    "kind" -> ProfileSourceManifest.Kind,
    "runId" -> runId,
    "stage" -> stage,
    "gitCommit" -> gitCommit,
    "sourceDataset" -> sourceDataset,
    "exportRunId" -> exportRunId,
    "exportManifestSha256" -> exportManifestSha256,
    "inputUris" -> strArr(inputUris),
    "slice" -> ujson.Obj(
      "mode" -> slice.mode,
      "label" -> slice.label,
      "researcherCount" -> opt(slice.researcherCount)(ujson.Num(_)),
      "workCount" -> opt(slice.workCount)(ujson.Num(_)),
      "idsSha256" -> opt(slice.idsSha256)(ujson.Str(_))
    ),
    "windows" -> strArr(windows.map(w => s"${w.startYear}-${w.endYear}")),
    "shards" -> ujson.Arr.from(
      shards.map(s =>
        ujson.Obj(
          "type" -> s.sourceType.wire,
          "key" -> s.key,
          "uri" -> s.uri,
          "records" -> s.records,
          "sha256" -> s.sha256
        )
      )
    ),
    "counts" -> ujson.Obj.from(counts.toSeq.sorted.map((k, v) => k -> ujson.Num(v))),
    "rejectedRecords" -> rejectedRecords,
    "rejectedUri" -> opt(rejectedUri)(ujson.Str(_))
  )

  def render: Array[Byte] = ujson.write(toJson, indent = 2).getBytes(UTF_8)

object ProfileSourceManifest:
  val Version: Int = 1
  val Kind: String = "scholarchain-profile-source"
  val FileName: String = "source-manifest.json"

  def parse(bytes: Array[Byte]): Either[StorageError, ProfileSourceManifest] =
    JsonFields
      .parse(new String(bytes, UTF_8)) { f =>
        for
          v <- f.version("manifestVersion", Version)
          _ <- f.str("kind").filter { k =>
            if k != Kind then f.errors += s"kind: expected $Kind"
            k == Kind
          }
          run <- f.str("runId")
          st <- f.str("stage")
          git <- f.str("gitCommit")
          ds <- f.str("sourceDataset")
          er <- f.str("exportRunId")
          es <- f.str("exportManifestSha256")
          in <- f.strs("inputUris")
          sl <- f.obj("slice")(g =>
            for
              m <- g.str("mode"); l <- g.str("label"); r <- g.optInt("researcherCount");
              w <- g.optInt("workCount"); h <- g.optStr("idsSha256")
            yield ProfileSourceSlice(m, l, r, w, h)
          )
          ws <- f.strs("windows").flatMap { xs =>
            val parsed = xs.map(windowOf)
            parsed.collect { case Left(e) => e }.foreach(e => f.errors += s"windows: $e")
            Option.when(parsed.forall(_.isRight))(parsed.collect { case Right(w) => w })
          }
          sh <- f.objs("shards")(g =>
            for
              t <- g.str("type").flatMap { t =>
                val r = ProfileSourceType.fromWire(t)
                if r.isEmpty then g.errors += s"shards.type: unknown '$t'"
                r
              }
              k <- g.str("key"); u <- g.str("uri"); n <- g.int("records"); h <- g.str("sha256")
            yield ProfileSourceShard(t, k, u, n, h)
          )
          c <- f.intMap("counts")
          rj <- f.int("rejectedRecords")
          ru <- f.optStr("rejectedUri")
        yield ProfileSourceManifest(v, run, st, git, ds, er, es, in, sl, ws, sh, c, rj, ru)
      }
      .left
      .map(StorageError.InvalidRecord("ProfileSourceManifest", _))

  /** Parses `<start>-<end>`. */
  def windowOf(s: String): Either[String, TimeWindow] = s.split('-') match
    case Array(a, b) =>
      (a.toIntOption, b.toIntOption) match
        case (Some(x), Some(y)) if x <= y => Right(TimeWindow(x, y))
        case _ => Left(s"bad window '$s'")
    case _ => Left(s"bad window '$s'")

/** Read side of profile-source extraction, for rag (through the [[ObjectStore]] port only). Every
  * shard is checked against the SHA-256 in the manifest, and a malformed line refuses the shard
  * with every problem listed: rag never renders from a partly readable shard.
  */
final class ProfileSourceStore(objects: ObjectStore):
  def manifest(uri: String): Either[StorageError, ProfileSourceManifest] =
    for
      key <- objects
        .keyOf(uri)
        .toRight(StorageError.InvalidRecord("ProfileSourceManifest", List(s"not in bucket: $uri")))
      bytes <- objects.get(key).flatMap(_.toRight(StorageError.NotFound("s3", key)))
      m <- ProfileSourceManifest.parse(bytes)
    yield m

  def shard(s: ProfileSourceShard): Either[StorageError, Seq[ProfileSource]] =
    for
      bytes <- objects.get(s.key).flatMap(_.toRight(StorageError.NotFound("s3", s.key)))
      _ <- Either.cond(
        Sha256.ofBytes(bytes) == s.sha256,
        (),
        StorageError.Conflict("s3", s.key, s"shard hash differs from the manifest (${s.sha256})")
      )
      parsed = ProfileSourceCodec.parseShard(bytes)
      _ <- Either.cond(
        parsed._2.isEmpty,
        (),
        StorageError.InvalidRecord(
          "ProfileSource",
          parsed._2.take(20).map((n, es) => s"${s.key} line $n: ${es.mkString("; ")}").toList
        )
      )
      _ <- parsed._1.find(_.sourceType != s.sourceType) match
        case Some(r) =>
          Left(
            StorageError.InvalidRecord(
              "ProfileSource",
              List(s"${s.key}: ${r.sourceType.wire} record in a ${s.sourceType.wire} shard")
            )
          )
        case None => Right(())
    yield parsed._1

  /** Every record of one type, shard by shard in manifest order. */
  def records(
      m: ProfileSourceManifest,
      t: ProfileSourceType
  ): Either[StorageError, Seq[ProfileSource]] =
    m.shardsOf(t).foldLeft[Either[StorageError, Vector[ProfileSource]]](Right(Vector.empty)) {
      (acc, s) => acc.flatMap(v => shard(s).map(v ++ _))
    }
