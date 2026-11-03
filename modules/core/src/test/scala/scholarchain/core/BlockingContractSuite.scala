package scholarchain.core

import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Contract tests for [[BlockingKeyRecord]] and [[OversizeBlock]]. */
class BlockingContractSuite extends munit.FunSuite:
  import Fixtures.*

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  // ---- BlockingKeyRecord ----------------------------------------------------------------

  test("a blocking-key member must have the ID kind of the entity kind") {
    assertRejects(Wire.validate(blockingKeyRecord.copy(member = dblpWorkRef))) {
      case CoreError.MalformedId("mnt", _, _) => true
    }
    val work = blockingKeyRecord.copy(entityKind = MatchEntityKind.Work, member = dblpWorkRef)
    assertEquals(Wire.validate(work), Right(work))
  }

  test("institutions are not blocked") {
    val member = RecordRef.ofInstitution(institution)
    assertRejects(
      Wire.validate(
        blockingKeyRecord.copy(entityKind = MatchEntityKind.Institution, member = member)
      )
    ) { case CoreError.InvalidField("entityKind", _) => true }
  }

  test("a blocking key value must be in normalised form") {
    val padded = nameKey.copy(keyValue = "josiah carberry ")
    assertRejects(Wire.validate(blockingKeyRecord.copy(key = padded))) {
      case CoreError.InvalidField("key.keyValue", reason) => reason.contains("josiah carberry")
    }
  }

  test("decode rejects an unknown key type") {
    val v = ujson.read(Wire.encode(blockingKeyRecord))
    v("key")("keyType") = "soundex"
    assertEquals(
      Wire.decode[BlockingKeyRecord](v.render()),
      Left(List(CoreError.UnknownEnumValue("BlockingKeyType", "soundex")))
    )
  }

  test("a blocking-key record without provenance is rejected") {
    val v = ujson.read(Wire.encode(blockingKeyRecord))
    v("provenance") = ujson.Null
    assertEquals(
      Wire.decode[BlockingKeyRecord](v.render()),
      Left(List(CoreError.MissingProvenance("BlockingKeyRecord")))
    )
  }

  // ---- OversizeBlock --------------------------------------------------------------------

  test("an oversize block must exceed the maximum") {
    assertRejects(Wire.validate(oversizeBlock.copy(memberCount = 1000L))) {
      case CoreError.InvalidField("memberCount", _) => true
    }
    assert(Wire.validate(oversizeBlock.copy(memberCount = 1001L)).isRight)
  }

  test("the maximum must be positive") {
    assertRejects(Wire.validate(oversizeBlock.copy(maxBlockSize = 0L))) {
      case CoreError.InvalidField("maxBlockSize", _) => true
    }
  }

  test("the members pointer must be an absolute URI") {
    assertRejects(Wire.validate(oversizeBlock.copy(membersUri = "blocks/part-00000"))) {
      case CoreError.InvalidField("membersUri", _) => true
    }
  }

  test("both dispositions round-trip") {
    OversizeBlockDisposition.all.foreach { d =>
      val b = oversizeBlock.copy(disposition = d)
      assertEquals(Wire.decode[OversizeBlock](Wire.encode(b)), Right(b))
    }
  }

  test("an oversize block cannot be recorded without its key") {
    val v = ujson.read(Wire.encode(oversizeBlock))
    v.obj.remove("key")
    assertRejects(Wire.decode[OversizeBlock](v.render())) {
      case CoreError.DecodeFailure("OversizeBlock", reason) => reason.contains("key")
    }
  }
