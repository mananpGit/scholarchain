package scholarchain.storage.vectors

import scholarchain.core.config.{DistanceMetric, S3VectorsConfig}
import scholarchain.core.model.VectorDocumentType
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{IndexDescription, VectorStore}

/** The declarative spec of one S3 Vectors index. This is the "create" abstraction: Terraform
  * (infra-engineer) creates the index from this spec ([[toTerraformHandoff]]); the storage code only
  * verifies that the live index matches it ([[VectorIndexCatalog.verify]]). Nothing here calls
  * CreateIndex.
  *
  * Every index: `float32`, dimension = `storage.s3-vectors.dimension` (1024, Voyage
  * `voyage-4-lite`), distance metric from configuration (cosine), index mode `ENHANCED` (the vector
  * bucket is created after 2026-09-30, so new indexes default to ENHANCED; see
  * https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-index-mode.html), and the
  * fixed non-filterable keys of [[VectorMetadataCodec.NonFilterableKeys]]. No full-text search
  * keys in v1: the text lives in ordinary S3, not in metadata.
  *
  * `distanceMetric` is core's [[DistanceMetric]] enum, never free text, so a misspelt metric cannot
  * reach the writer (which uses it to decide whether the cosine zero-vector rule applies) or the
  * Terraform hand-off. Its wire form (`cosine`, `euclidean`) is what the service reports.
  */
final case class VectorIndexSpec(
    documentType: VectorDocumentType,
    name: String,
    dimension: Int,
    distanceMetric: DistanceMetric,
    dataType: String,
    indexMode: String,
    nonFilterableKeys: Seq[String]
):
  def toTerraformHandoff: ujson.Obj = ujson.Obj(
    "indexName" -> name,
    "dataType" -> dataType,
    "dimension" -> dimension,
    "distanceMetric" -> distanceMetric.wire,
    "indexMode" -> indexMode,
    "metadataConfiguration" -> ujson.Obj(
      "nonFilterableMetadataKeys" -> ujson.Arr.from(nonFilterableKeys.map(ujson.Str(_)))
    )
  )

object VectorIndexCatalog:
  def specs(cfg: S3VectorsConfig): Seq[VectorIndexSpec] =
    VectorDocumentType.values.toSeq.map { t =>
      VectorIndexSpec(
        t,
        cfg.indexFor(t),
        cfg.dimension,
        cfg.distanceMetric,
        "float32",
        "ENHANCED",
        VectorMetadataCodec.NonFilterableKeys
      )
    }

  /** Compares a live index with its spec. Mismatches are reported, never repaired. */
  def verify(store: VectorStore, spec: VectorIndexSpec): Either[StorageError, List[String]] =
    store.describe(spec.name).map {
      case None => List(s"${spec.name}: index does not exist (Terraform creates it)")
      case Some(d) => diff(spec, d)
    }

  def diff(spec: VectorIndexSpec, d: IndexDescription): List[String] =
    def text(field: String, got: Option[String], want: String) = got match
      case None => Some(s"${spec.name}: $field not reported by the service, expected $want")
      case Some(v) if !v.equalsIgnoreCase(want) => Some(s"${spec.name}: $field $v, expected $want")
      case _ => None
    List(
      text("index mode", d.indexMode, spec.indexMode),
      text("data type", d.dataType, spec.dataType),
      Option.when(d.dimension != spec.dimension)(
        s"${spec.name}: dimension ${d.dimension}, expected ${spec.dimension}"
      ),
      Option.when(!d.distanceMetric.equalsIgnoreCase(spec.distanceMetric.wire))(
        s"${spec.name}: distance metric ${d.distanceMetric}, expected ${spec.distanceMetric.wire}"
      ),
      Option.when(d.nonFilterableKeys != spec.nonFilterableKeys.toSet)(
        s"${spec.name}: non-filterable keys ${d.nonFilterableKeys.toList.sorted.mkString(",")}, " +
          s"expected ${spec.nonFilterableKeys.sorted.mkString(",")}"
      )
    ).flatten
