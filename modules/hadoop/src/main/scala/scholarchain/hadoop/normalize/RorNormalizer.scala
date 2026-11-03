package scholarchain.hadoop.normalize

import scholarchain.core.ids.{Normalization, SourceKey, StableIds}
import scholarchain.core.model.{Institution, RecordRef, SourceType}
import scholarchain.core.wire.SchemaVersions
import scholarchain.hadoop.common.*

/** ROR v2 organization to [[Institution]]. See `datasets/schemas/ror.md`.
  *
  * The display name is the entry whose `types` include `ror_display` (`names[0]` is sometimes an
  * acronym). Identifiers that core has no type for (`grid`, `isni`, `wikidata`, `fundref`), other
  * names, status, and relationships are kept as source attributes.
  */
object RorNormalizer:
  def normalize(line: String, ctx: NormalizeContext): Norm.Result =
    for
      v <- Norm.parseObject(line)
      rawId <- Norm.str(v, "id").toRight(Rejects.record(RejectReason.MissingKey, "no id field"))
      ror <- Normalization
        .ror(rawId)
        .left
        .map(_ => Rejects.record(RejectReason.MissingKey, s"unusable ROR ID: $rawId"))
      key <- SourceKey
        .of(SourceType.Ror, ror)
        .left
        .map(e => Rejects.record(RejectReason.MissingKey, s"unusable key: $e"))
      name <- Norm
        .arr(v, "names")
        .find(n => Norm.strings(n, "types").contains("ror_display"))
        .flatMap(Norm.str(_, "value"))
        .toRight(Rejects.record(RejectReason.MissingTitle, "no ror_display name"))
      country = Norm
        .arr(v, "locations")
        .headOption
        .flatMap(Norm.obj(_, "geonames_details"))
        .flatMap(Norm.str(_, "country_code"))
        .filter(c => c.length == 2 && c.forall(_.isUpper))
      id = StableIds.institutionId(key)
      json <- Norm.encode(
        Institution(
          SchemaVersions.Institution.current,
          id,
          SourceType.Ror,
          ror,
          Norm.nfc(name),
          Some(ror),
          country,
          ctx.provenance
        )
      )
      externalIds = Norm.arr(v, "external_ids").flatMap { e =>
        Norm.str(e, "type").toSeq.flatMap(t => Norm.strings(e, "all").map(s"ror-$t" -> _))
      }
      otherNames = Norm
        .arr(v, "names")
        .filterNot(n => Norm.strings(n, "types").contains("ror_display"))
        .flatMap(n => Norm.str(n, "value").map("ror-other-name" -> _))
      relationships = Norm.arr(v, "relationships").flatMap { r =>
        for
          t <- Norm.str(r, "type")
          target <- Norm.str(r, "id")
        yield s"ror-relationship-$t" -> target
      }
      attributes = Norm.attributes(
        RecordRef(id.asRef, SourceType.Ror, ror),
        Norm.str(v, "status").map("ror-status" -> _).toSeq ++ externalIds ++ otherNames ++
          relationships,
        ctx.provenance
      )
    yield NormalizedBundle(
      s"ror-organization|$ror",
      "0",
      (Outputs.Institutions -> json) +: attributes._1,
      Nil,
      attributes._2
    )
