package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

private[model] object BlockRules:
  def blockable(kind: MatchEntityKind): List[CoreError] =
    if kind.blockable then Nil
    else List(CoreError.InvalidField("entityKind", s"${kind.wire} records are not blocked"))

/** Membership of one record in one block. A block is identified by `(entityKind, key)`.
  *
  * `member` must have the ID kind of `entityKind`, which must be blockable.
  */
final case class BlockingKeyRecord(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    key: BlockKey,
    member: RecordRef,
    provenance: Provenance
) derives ReadWriter

object BlockingKeyRecord:
  private def rules(r: BlockingKeyRecord): List[CoreError] =
    BlockRules.blockable(r.entityKind) ++ BlockKey.check("key", r.key) ++
      RecordRef.check("member", r.member, r.entityKind) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[BlockingKeyRecord] =
    RecordContract.of[BlockingKeyRecord](
      "BlockingKeyRecord",
      SchemaVersions.BlockingKeyRecord,
      provenance = true
    )(_.schemaVersion)(rules)

/** Audit record of one block larger than the configured maximum, so that an oversize group is
  * never dropped silently.
  *
  *   - `memberCount` is the full size of the block and must exceed `maxBlockSize` (at least 1).
  *   - `disposition` says what the stage did with the block.
  *   - `membersUri` is the absolute URI of the artifact that holds the block's
  *     [[BlockingKeyRecord]]s. Several blocks may share one artifact; a block's members are the
  *     records with its `(entityKind, key)`.
  */
final case class OversizeBlock(
    schemaVersion: Int,
    entityKind: MatchEntityKind,
    key: BlockKey,
    memberCount: Long,
    maxBlockSize: Long,
    disposition: OversizeBlockDisposition,
    membersUri: String,
    provenance: Provenance
) derives ReadWriter

object OversizeBlock:
  private def rules(r: OversizeBlock): List[CoreError] =
    BlockRules.blockable(r.entityKind) ++ BlockKey.check("key", r.key) ++
      Checks.atLeast("maxBlockSize", r.maxBlockSize, 1) ++
      (if r.memberCount <= r.maxBlockSize then
         List(
           CoreError.InvalidField(
             "memberCount",
             s"${r.memberCount} does not exceed maxBlockSize ${r.maxBlockSize}"
           )
         )
       else Nil) ++
      Checks.uri("membersUri", r.membersUri) ++ Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[OversizeBlock] =
    RecordContract.of[OversizeBlock](
      "OversizeBlock",
      SchemaVersions.OversizeBlock,
      provenance = true
    )(_.schemaVersion)(rules)
