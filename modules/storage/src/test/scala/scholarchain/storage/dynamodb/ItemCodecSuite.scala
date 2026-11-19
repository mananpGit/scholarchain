package scholarchain.storage.dynamodb

import scholarchain.storage.ports.{AttrValue, Item, KeyValueTable}
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.{StorageError, orThrow}

/** Serialization round trips of every table's items, the SDK attribute mapping, and decode
  * failures on missing or malformed attributes.
  */
class ItemCodecSuite extends munit.FunSuite:
  private val T0 = java.time.Instant.parse("2026-11-17T10:00:00Z")

  test("instant keys are fixed-width and sort like the instants (ISO text does not)") {
    val a = "2026-11-17T10:00:00Z"
    val b = "2026-11-17T10:00:00.500Z"
    assert(a > b, "ISO text sorts the later instant first")
    assert(ItemCodecs.instantKey(a) < ItemCodecs.instantKey(b))
    assertEquals(ItemCodecs.instantKey(a).length, 13)
    val e = ItemCodecs.runLedger(ledgerStarted()).orThrow
    assertEquals(e.string("startedKey"), Some(ItemCodecs.instantKey(ledgerStarted().startedAt)))
  }

  private def viaSdk(i: Item): Item =
    DynamoAttrs.item(DynamoAttrs.sdkItem(i)).fold(e => fail(e), identity)

  test("round trips through the item model and the SDK attribute values") {
    val b = bundle()
    val c = claim("Alice coauthored with Bob.", Seq(e1))
    assertEquals(
      ItemCodecs.runLedger(viaSdk(ItemCodecs.runLedger(ledgerStarted()).orThrow)),
      Right(ledgerStarted())
    )
    assertEquals(
      ItemCodecs.artifact(viaSdk(ItemCodecs.artifact(artifact(), T0).orThrow)),
      Right(artifact())
    )
    assertEquals(ItemCodecs.bundle(viaSdk(ItemCodecs.bundle(b).orThrow)), Right(b))
    assertEquals(
      ItemCodecs.claimSupport(viaSdk(ItemCodecs.claimSupport(b.bundleId, c).orThrow)),
      Right(c)
    )
    assertEquals(
      ItemCodecs.querySessionTurn(viaSdk(ItemCodecs.querySessionTurn(turn(3), 60).orThrow)),
      Right(turn(3))
    )
    assertEquals(
      ItemCodecs.entityLink(viaSdk(ItemCodecs.entityLink(link()).orThrow)),
      Right(link())
    )
    assertEquals(
      ItemCodecs.researcherMetric(viaSdk(ItemCodecs.researcherMetric(metric()).orThrow)),
      Right(metric())
    )
  }

  test("numbers use DynamoDB's canonical text: in num, the content hash, and batch dedupe") {
    assertEquals(AttrValue.num(1.0), AttrValue.N("1"))
    assertEquals(AttrValue.num(3.0), AttrValue.N("3"))
    assertEquals(AttrValue.num(0.5), AttrValue.N("0.5"))
    assertEquals(AttrValue.num(-0.0), AttrValue.N("0"))
    assertEquals(AttrValue.num(1e-7), AttrValue.N("0.0000001"))
    Seq(
      "1.0" -> "1",
      "007" -> "7",
      "1.50" -> "1.5",
      "1E+2" -> "100",
      "12.5e3" -> "12500",
      "-0.0" -> "0",
      "-1.250" -> "-1.25",
      "100000000000000000000" -> "100000000000000000000"
    )
      .foreach((in, out) => assertEquals(AttrValue.canonicalNumber(in), out, in))
    assertEquals(
      Item.contentHash(Map("x" -> AttrValue.N("1.0"))),
      Item.contentHash(Map("x" -> AttrValue.N("1"))),
      "the hash does not depend on number text"
    )
    val m = ItemCodecs.researcherMetric(metric()).orThrow
    assertEquals(m.attrs("averageCoauthorsPerPaper"), AttrValue.N("1"))
    val other = Item(m.attrs + ("weightedDegree" -> AttrValue.N("3.00")))
    assertEquals(
      KeyValueTable.dedupeByKey(TableSchemas.ResearcherMetricCache, Seq(m, other)).map(_.size),
      Right(1),
      "copies that differ only in number text are one item to DynamoDB"
    )
    val sdk = viaSdk(Item(Map("x" -> AttrValue.N("1.50"))))
    assertEquals(sdk.attrs("x"), AttrValue.N("1.5"), "sent and read back canonical")
  }

  test("canonicalNumber is total: overflowing or huge exponents never throw or expand") {
    Seq("100E+2147483647", "1E+2147483648", "1E+999999999", "1E-999999999", "abc", " 1", "")
      .foreach { t =>
        assert(AttrValue.checkNumber(t).isLeft, t)
        assertEquals(AttrValue.canonicalNumber(t), t, s"invalid text is kept as is: $t")
      }
    assert(AttrValue.checkNumber("9" * 2000).isLeft, "text over the length cap")
    assertEquals(AttrValue.checkNumber("0E+999999999"), Right("0"))
  }

  test("DynamoDB number limits: 38 digits, magnitude 1E-130 to 9.99...E+125, in num(Double) too") {
    val maxText = "9.9999999999999999999999999999999999999E+125"
    Seq("1E-130", "-1E-130", maxText, "-" + maxText, "0", "12345678901234567890123456789012345678")
      .foreach(t => assert(AttrValue.checkNumber(t).isRight, t))
    Seq("1E-131", "-1E-131", "1E+126", "-1E+126", "123456789012345678901234567890123456789")
      .foreach(t => assert(AttrValue.checkNumber(t).isLeft, t))
    Seq(1e300, 1e-200, -1e300, Double.NaN, Double.PositiveInfinity).foreach { d =>
      assert(AttrValue.checkDouble(d).isLeft, d.toString)
      intercept[IllegalArgumentException](AttrValue.num(d))
    }
    assertEquals(
      ItemCodecs.researcherMetric(metric().copy(weightedDegree = 1e300)).left.map(_.getClass),
      Left(classOf[StorageError.InvalidRecord]),
      "the codec refuses, never throws"
    )
  }

  test("numerically different values keep different canonical text, hashes, and conflict") {
    val longOne = "1.0000000000000000000000000000000000001" // 38 significant digits
    Seq("1.5" -> "1.50001", "1" -> longOne).foreach { (a, b) =>
      assertNotEquals(AttrValue.canonicalNumber(a), AttrValue.canonicalNumber(b), s"$a vs $b")
      assertNotEquals(
        Item.contentHash(Map("x" -> AttrValue.N(a))),
        Item.contentHash(Map("x" -> AttrValue.N(b))),
        s"$a vs $b"
      )
    }
    assertEquals(AttrValue.canonicalNumber(longOne), longOne)
    val t = scholarchain.storage.fakes.InMemoryKvTable(TableSchemas.ArtifactRegistry)
    val base = ItemCodecs.artifact(artifact(), T0).orThrow.attrs - Item.ContentHashAttr
    def withX(v: String) = Item.withHash(base + ("x" -> AttrValue.N(v)))
    assertEquals(
      t.put(withX("1"), scholarchain.storage.ports.WriteCondition.CreateOnce).map(_.toString),
      Right("Created")
    )
    assert(
      t.put(withX(longOne), scholarchain.storage.ports.WriteCondition.CreateOnce)
        .left
        .exists(_.isInstanceOf[StorageError.Conflict])
    )
  }

  test("reading an SDK item refuses sets, binary and unset types, never maps them silently") {
    import software.amazon.awssdk.core.SdkBytes
    import software.amazon.awssdk.services.dynamodb.model.AttributeValue as AV
    import scala.jdk.CollectionConverters.*
    val bad = Seq(
      "SS" -> AV.builder().ss("a", "b").build(),
      "NS" -> AV.builder().ns("1", "2").build(),
      "BS" -> AV.builder().bs(SdkBytes.fromUtf8String("x")).build(),
      "B" -> AV.builder().b(SdkBytes.fromUtf8String("x")).build(),
      "unset" -> AV.builder().build()
    )
    bad.foreach { (label, v) =>
      val r = DynamoAttrs.item(Map("pk" -> AV.builder().s("k").build(), "x" -> v).asJava)
      assert(r.left.exists(_.startsWith("x:")), s"$label: $r")
      val nested = DynamoAttrs.item(Map("m" -> AV.builder().m(Map("y" -> v).asJava).build()).asJava)
      assert(nested.left.exists(_.startsWith("m.y:")), s"nested $label: $nested")
      assert(
        DynamoAttrs
          .item("T", Map("x" -> v).asJava)
          .left
          .exists(_.isInstanceOf[StorageError.InvalidRecord]),
        label
      )
    }
    assertEquals(
      DynamoAttrs.item(Map("n" -> AV.builder().nul(true).build()).asJava),
      Right(Item(Map("n" -> AttrValue.Null)))
    )
  }

  test("every item carries a content hash that ignores version and TTL") {
    val a = ItemCodecs.researcherMetric(metric(version = 1)).orThrow
    val b = ItemCodecs.researcherMetric(metric(version = 2)).orThrow
    assertEquals(a.string(Item.ContentHashAttr), b.string(Item.ContentHashAttr))
    val c = ItemCodecs.researcherMetric(metric(publications = 9)).orThrow
    assertNotEquals(a.string(Item.ContentHashAttr), c.string(Item.ContentHashAttr))
  }

  test("SUPPORTED_BY items are typed and keyed under their bundle") {
    val i = ItemCodecs
      .claimSupport(bundle().bundleId, claim("Alice coauthored with Bob.", Seq(e1)))
      .orThrow
    assertEquals(i.string("edgeType"), Some("SUPPORTED_BY"))
    assert(i.string("recordKey").exists(_.startsWith("CLAIM#clm:")))
    assertEquals(i.strings("evidenceIds"), Some(Seq(e1.evidenceId.value)))
  }

  test("missing and malformed attributes are decode errors, never defaults") {
    val good = ItemCodecs.artifact(artifact(), T0).orThrow
    assert(
      ItemCodecs
        .artifact(Item(good.attrs - ItemCodecs.Payload))
        .left
        .exists(_.isInstanceOf[StorageError.InvalidRecord])
    )
    assert(ItemCodecs.artifact(good + ("payload" -> AttrValue.S("{not json"))).isLeft)
    assert(
      ItemCodecs.artifact(good + ("runId" -> AttrValue.S(run(9).value))).isLeft,
      "key attributes must agree with the payload"
    )
    val m = ItemCodecs.researcherMetric(metric()).orThrow
    assert(ItemCodecs.researcherMetric(Item(m.attrs - "componentId")).isLeft)
    assert(ItemCodecs.researcherMetric(m + ("researcherId" -> AttrValue.S("res:bad"))).isLeft)
    assert(
      ItemCodecs.entityLink(Item(ItemCodecs.entityLink(link()).orThrow.attrs - "edgeId")).isLeft
    )
  }

  test("invalid records are refused before encoding") {
    assert(ItemCodecs.artifact(artifact().copy(recordCount = -1), T0).isLeft)
    assert(ItemCodecs.querySessionTurn(turn(1).copy(sessionId = "x"), 60).isLeft)
    assert(ItemCodecs.querySessionTurn(turn(1).copy(createdAt = "yesterday"), 60).isLeft)
    assert(ItemCodecs.researcherMetric(metric().copy(maximumTeamWorksUri = None)).isLeft)
    assert(ItemCodecs.entityLink(link(resolution = " padded ")).isLeft)
  }

  test("size bound is conservative and the 400 KB guard is shared") {
    val i = Item(Map("k" -> AttrValue.S("é" * 10), "n" -> AttrValue.num(12345L)))
    assert(i.sizeBound >= 1 + 20 + 1 + 6)
    assertEquals(Item.MaxItemBytes, 409600L)
    assertEquals(KeyValueTable.MaxBatchItems, 25)
  }
