package scholarchain.storage.opensearch

import scholarchain.core.config.OpenSearchConfig
import scholarchain.storage.StorageError

/** OpenSearch is not used (human decision, Phase 7; reasons in STORAGE-DESIGN.md, "OpenSearch").
  * There is no OpenSearch adapter. This gate keeps `storage.opensearch.enabled` meaningful:
  *   - `false` (default): no adapter is wired; the result is `Right(None)`.
  *   - `true`: refused with [[StorageError.Unsupported]], so a configuration cannot silently turn on
  *     a second, unsynchronised source of truth.
  */
object OpenSearchWiring:
  /** Marker for an adapter that does not exist; never constructed. */
  sealed trait OpenSearchAdapter

  def adapter(config: OpenSearchConfig): Either[StorageError, Option[OpenSearchAdapter]] =
    if config.enabled then
      Left(
        StorageError.Unsupported(
          "storage.opensearch.enabled = true, but OpenSearch is not part of the approved design; " +
            "S3 Vectors ENHANCED indexes provide full-text and hybrid search. Set it to false."
        )
      )
    else Right(None)
