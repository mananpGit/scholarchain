package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}

/** Contract tests for [[MatchCandidate]], the Hadoop-to-entity-resolution exchange record. */
class MatchCandidateSuite extends munit.FunSuite:
  import Fixtures.*

  private val c = matchCandidate

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def create(
      a: RecordRef = dblpMentionRef,
      b: RecordRef = openAlexMentionRef,
      kind: MatchEntityKind = MatchEntityKind.Researcher,
      keys: Seq[BlockKey] = Seq(nameKey),
      version: String = FeatureSet,
      numeric: Map[String, Double] = Map("n" -> 1.0),
      categorical: Map[String, String] = Map.empty
  ) = MatchCandidate.create(kind, a, b, keys, version, numeric, categorical, candidateProvenance)

  // ---- golden values -------------------------------------------------------------------
  // Cross-checked outside the JVM with macOS `shasum -a 256`, as in StableIdSuite.
  // Mention on the OpenAlex work:
  //   printf '%s' '23:scholarchain/mention/v18:openalex11:W27418098071:0' | shasum -a 256
  //   -> 9294f790fe9d0a242be214c33514d471457c417ee5093f4b7e1939f4b63d71e5
  // Candidate (kind, left ID, source, key, right ID, source, key, feature-set version):
  //   printf '%s' '31:scholarchain/match-candidate/v110:researcher36:mnt:44fed180be51eaeb9bd44125036782324:dblp20:conf/kdd/CarberryL2036:mnt:9294f790fe9d0a242be214c33514d4718:openalex11:W274180980722:hadoop-features-2026.1' | shasum -a 256
  //   -> 42de62dc5cdd6d217b64d008dc9ca388168ab240c07d8be70961b40dce432da2
  // Run ID of the fixture candidate provenance:
  //   printf '%s' '19:scholarchain/run/v221:hadoop-candidate-join40:0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c22:crossref+dblp+openalex10:2026-10-0171:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef71:sha256:570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f1:141:s3://scholarchain-curated-example/blocks/' | shasum -a 256
  //   -> 95ae4d558f1f6ef03442c0aece42fcdc5efe468f74acad7b9644bcc6955ee446
  test("candidate, mention, and run ID golden values") {
    assertEquals(IdKind.Candidate.tag, "scholarchain/match-candidate/v1")
    assertEquals(m1.value, "mnt:9294f790fe9d0a242be214c33514d471")
    assertEquals(c.candidateId.value, "mcand:42de62dc5cdd6d217b64d008dc9ca388")
    assertEquals(candidateProvenance.runId.value, "run:95ae4d558f1f6ef03442c0aece42fcdc")
  }

  // ---- ID ------------------------------------------------------------------------------

  test("either argument order gives the same record, with the pair in canonical order") {
    assert(dblpMentionRef.recordId.value < openAlexMentionRef.recordId.value)
    assertEquals(create(), create(openAlexMentionRef, dblpMentionRef))
    assertEquals(c.left, dblpMentionRef)
    assertEquals(c.right, openAlexMentionRef)
  }

  test("the ID depends on the entity kind, the two records, and the feature-set version") {
    def id(kind: MatchEntityKind, a: RecordRef, b: RecordRef, version: String) =
      StableIds.candidateId(kind, a, b, version)
    val base = id(MatchEntityKind.Researcher, dblpMentionRef, openAlexMentionRef, FeatureSet)
    assertNotEquals(id(MatchEntityKind.Work, dblpMentionRef, openAlexMentionRef, FeatureSet), base)
    assertNotEquals(
      id(MatchEntityKind.Researcher, dblpMentionRef, openAlexMentionRef, "hadoop-features-2026.2"),
      base
    )
    val otherMention = StableIds.mentionId(workKey, 1).orFail
    assertNotEquals(
      id(
        MatchEntityKind.Researcher,
        dblpMentionRef.copy(recordId = otherMention.asRef),
        openAlexMentionRef,
        FeatureSet
      ),
      base
    )
  }

  test("two source records of one DOI-anchored work paired with one work are two candidates") {
    // The DBLP and Crossref records share the work: ID and may give different features.
    assertEquals(dblpWorkRef.recordId, crossrefWorkRef.recordId)
    val other = RecordRef(citedWork.asRef, SourceType.Dblp, "journals/cacm/Turing50")
    def id(ref: RecordRef) = StableIds.candidateId(MatchEntityKind.Work, ref, other, FeatureSet)
    assertNotEquals(id(dblpWorkRef), id(crossrefWorkRef))
  }

  test("the ID ignores the run, the blocking keys, and the feature values") {
    val otherProvenance = provenance
    val rerun = MatchCandidate
      .create(
        c.entityKind,
        c.left,
        c.right,
        Seq(BlockKey(BlockingKeyType.Year, "2020")),
        c.featureSetVersion,
        Map("other" -> 0.0),
        Map.empty,
        otherProvenance
      )
      .orFail
    assertNotEquals(rerun.provenance.runId, c.provenance.runId)
    assertEquals(rerun.candidateId, c.candidateId)
  }

  test("candidate IDs parse only as their own kind and are never generic references") {
    assertEquals(CandidateId.parse(c.candidateId.value), Right(c.candidateId))
    assertRejects(CandidateId.parse(w1.value).left.map(List(_))) {
      case CoreError.MalformedId("mcand", _, _) => true
    }
    assertRejects(StableRef.parse(c.candidateId.value).left.map(List(_))) {
      case CoreError.MalformedId("any", _, _) => true
    }
  }

  test("existing records still reject a candidate ID in a generic reference field") {
    val v = ujson.read(Wire.encode(textEvidence))
    v("sourceRecordIds")(0) = c.candidateId.value
    assertRejects(Wire.decode[EvidenceItem](v.render())) {
      case CoreError.MalformedId("any", _, _) => true
    }
  }

  test("a stored ID that does not match the fields is rejected") {
    assertRejects(Wire.validate(c.copy(featureSetVersion = "hadoop-features-2026.2"))) {
      case CoreError.IdMismatch("candidateId", _, _) => true
    }
    val other =
      RecordRef(StableIds.mentionId(workKey, 1).orFail.asRef, SourceType.Dblp, DblpWorkKey)
    assertRejects(Wire.validate(c.copy(right = other))) {
      case CoreError.IdMismatch("candidateId", _, _) => true
    }
  }

  // ---- the pair ------------------------------------------------------------------------

  test("decode rejects a pair in non-canonical order") {
    val v = ujson.read(Wire.encode(c))
    val left = v("left")
    v("left") = v("right")
    v("right") = left
    assertEquals(
      Wire.decode[MatchCandidate](v.render()),
      Left(List(CoreError.NonCanonicalPair(c.right.recordId.value, c.left.recordId.value)))
    )
  }

  test("a pair of one record ID is rejected, even from two sources") {
    assertEquals(
      create(dblpWorkRef, crossrefWorkRef, MatchEntityKind.Work),
      Left(List(CoreError.SelfPair(w1.value)))
    )
    assertEquals(
      Wire.validate(c.copy(right = c.left)),
      Left(List(CoreError.SelfPair(c.left.recordId.value)))
    )
  }

  test("both records must have the ID kind of the entity kind") {
    val workRef = RecordRef(citedWork.asRef, SourceType.Dblp, "journals/cacm/Turing50")
    assertRejects(create(dblpMentionRef, workRef)) { case CoreError.MalformedId("mnt", _, _) =>
      true
    }
    assertRejects(create(dblpMentionRef, openAlexMentionRef, MatchEntityKind.Work)) {
      case CoreError.MalformedId("work", _, _) => true
    }
  }

  test("work candidates are supported; institution candidates are not") {
    val workRef = RecordRef(citedWork.asRef, SourceType.Dblp, "journals/cacm/Turing50")
    assert(create(dblpWorkRef, workRef, MatchEntityKind.Work).isRight)
    val a = RecordRef.ofInstitution(institution)
    val otherKey = SourceKey.of(SourceType.OpenAlex, "I27837315").orFail
    val b = RecordRef(StableIds.institutionId(otherKey).asRef, SourceType.OpenAlex, "I27837315")
    assertRejects(create(a, b, MatchEntityKind.Institution)) {
      case CoreError.InvalidField("entityKind", _) => true
    }
  }

  test("a source key that is not normalised for its source is rejected") {
    val bad = openAlexMentionRef.copy(sourceKey = s" $OpenAlexWorkKey")
    assertRejects(Wire.validate(c.copy(right = bad))) {
      case CoreError.InvalidField("right.sourceKey", _) => true
    }
  }

  // ---- blocking keys --------------------------------------------------------------------

  test("create sorts and de-duplicates blocking keys") {
    val keys = create(keys = Seq(nameKey, initialsKey, nameKey)).orFail.blockingKeys
    assertEquals(keys, Seq(initialsKey, nameKey))
  }

  test("blocking keys must be present, sorted, distinct, and well formed") {
    assertRejects(Wire.validate(c.copy(blockingKeys = Nil))) {
      case CoreError.InvalidField("blockingKeys", _) => true
    }
    assertRejects(Wire.validate(c.copy(blockingKeys = c.blockingKeys.reverse))) {
      case CoreError.InvalidField("blockingKeys", reason) => reason.contains("sorted")
    }
    assertRejects(Wire.validate(c.copy(blockingKeys = Seq(nameKey, nameKey)))) {
      case CoreError.InvalidField("blockingKeys", reason) => reason.contains("duplicate")
    }
    assertRejects(Wire.validate(c.copy(blockingKeys = Seq(nameKey.copy(keyValue = " x"))))) {
      case CoreError.InvalidField("blockingKeys.keyValue", _) => true
    }
    assertRejects(Wire.validate(c.copy(blockingKeys = Seq(nameKey.copy(keyValue = "  "))))) {
      case CoreError.MalformedId("source-key", _, _) => true
    }
    val tooLong = BlockKey(BlockingKeyType.Title, "x" * 1025)
    assertRejects(Wire.validate(c.copy(blockingKeys = Seq(tooLong)))) {
      case CoreError.MalformedId("source-key", _, reason) => reason.contains("1024")
    }
  }

  // ---- features -------------------------------------------------------------------------

  test("numeric features must be finite, and categorical values and all names must be tokens") {
    Seq(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { v =>
      assertRejects(create(numeric = Map("x" -> v))) {
        case CoreError.InvalidField("numericFeatures.x", _) => true
      }
    }
    assertRejects(create(numeric = Map(" " -> 1.0))) {
      case CoreError.InvalidField("numericFeatures.key", _) => true
    }
    assertRejects(create(categorical = Map(" a" -> "b"))) {
      case CoreError.InvalidField("categoricalFeatures.key", _) => true
    }
    assertRejects(create(categorical = Map("a" -> " "))) {
      case CoreError.InvalidField("categoricalFeatures.a", _) => true
    }
  }

  test("a candidate needs a feature, and one name cannot be both numeric and categorical") {
    assertRejects(create(numeric = Map.empty)) {
      case CoreError.InvalidField("numericFeatures", _) => true
    }
    assert(create(numeric = Map.empty, categorical = Map("a" -> "b")).isRight)
    assert(create(numeric = Map("a" -> 1.0)).isRight)
    assertRejects(create(numeric = Map("a" -> 1.0), categorical = Map("a" -> "b"))) {
      case CoreError.InvalidField("categoricalFeatures", reason) => reason.contains("a")
    }
  }

  test("the feature-set version must be a token") {
    Seq("", " ", " v1", "v\u00011").foreach { v =>
      assertRejects(create(version = v)) { case CoreError.InvalidField("featureSetVersion", _) =>
        true
      }
    }
  }

  test("feature maps are written in ascending key order, whatever the insertion order") {
    def many[V](value: Int => V) =
      (1 to 12).map(i => s"f${(12 - i).toString.reverse}" -> value(i)).toMap
    val json = Wire.encode(
      create(
        numeric = many(_.toDouble),
        categorical = many(i => s"v$i").map((k, v) => s"c$k" -> v)
      ).orFail
    )
    Seq("numericFeatures", "categoricalFeatures").foreach { field =>
      val keys = ujson.read(json)(field).obj.keys.toSeq
      assertEquals(keys.size, 12)
      assertEquals(keys, keys.sorted, field)
    }
  }

  test("the same candidate built from differently ordered inputs encodes to the same bytes") {
    val numeric = (1 to 12).map(i => s"f$i" -> i.toDouble)
    val a = create(keys = Seq(nameKey, initialsKey), numeric = numeric.toMap).orFail
    val b = create(
      openAlexMentionRef,
      dblpMentionRef,
      keys = Seq(initialsKey, nameKey),
      numeric = numeric.reverse.toMap
    ).orFail
    assertEquals(Wire.encode(a), Wire.encode(b))
  }

  // ---- no decision ----------------------------------------------------------------------

  test("the wire form has exactly the contract's fields, none of them a decision or a score") {
    val keys = ujson.read(Wire.encode(c)).obj.keys.toSeq
    assertEquals(
      keys,
      Seq(
        "schemaVersion",
        "candidateId",
        "entityKind",
        "left",
        "right",
        "blockingKeys",
        "featureSetVersion",
        "numericFeatures",
        "categoricalFeatures",
        "provenance"
      )
    )
  }

  // ---- envelope -------------------------------------------------------------------------

  test("a candidate without provenance is rejected") {
    val v = ujson.read(Wire.encode(c))
    v.obj.remove("provenance")
    assertEquals(
      Wire.decode[MatchCandidate](v.render()),
      Left(List(CoreError.MissingProvenance("MatchCandidate")))
    )
  }

  test("create produces the current version") {
    assertEquals(c.schemaVersion, SchemaVersions.MatchCandidate.current)
    assertEquals(ujson.read(Wire.encode(c))("schemaVersion").num, 1.0)
  }
