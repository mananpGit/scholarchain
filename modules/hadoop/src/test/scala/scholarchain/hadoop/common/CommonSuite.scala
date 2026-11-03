package scholarchain.hadoop.common

import munit.FunSuite
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{DataOutputBuffer, Text}
import scholarchain.core.ids.StableIds
import scholarchain.core.model.*
import scholarchain.core.wire.Wire
import scholarchain.hadoop.jobs.{BlockGroups, GraphExport, IdentifierIndex, JsonLines, Uris}
import scholarchain.hadoop.pipeline.{JobRunner, ManifestInfo, PipelineConfig}
import scholarchain.hadoop.testsupport.Fixtures

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

class CommonSuite extends FunSuite:
  // ---- Shuffle keys and partitioning -------------------------------------------------------

  test("FNV-1a matches its published test vectors, so it cannot drift with the JVM") {
    assertEquals(StableKeyHash.fnv1a64(""), 0xcbf29ce484222325L)
    assertEquals(StableKeyHash.fnv1a64("a"), 0xaf63dc4c8601ec8cL)
    assertEquals(StableKeyHash.fnv1a64("foobar"), 0x85944171f73967e8L)
  }

  test("partitions are fixed values: a change here would move data between part files") {
    val pinned = Seq(
      ("R|dblp-work|k/1", 4),
      ("C|venues|conf/x/2020", 4),
      ("B|researcher|normalized-name|wei wang", 7)
    ).map((k, n) => StableKeyHash.partition(StableKeyHash.fnv1a64(k), n))
    assertEquals(pinned, Seq(0, 0, 1))
  }

  test("a negative hash still gives a valid partition") {
    (1 to 64).foreach { n =>
      val p = StableKeyHash.partition(-1L, n)
      assert(p >= 0 && p < n)
    }
  }

  test("the partitioner hashes only the group, so a group's values reach one reducer") {
    val partitioner = new StableGroupPartitioner
    val a = new Text(ShuffleKey("R|k", "first"))
    val b = new Text(ShuffleKey("R|k", "second"))
    val v = new Text("")
    (1 to 16).foreach(n =>
      assertEquals(partitioner.getPartition(a, v, n), partitioner.getPartition(b, v, n))
    )
    assertEquals(
      partitioner.getPartition(a, v, 4),
      StableKeyHash.partition(StableKeyHash.fnv1a64("R|k"), 4)
    )
  }

  test("a key holding a multi-byte group partitions on its UTF-8 bytes") {
    val partitioner = new StableGroupPartitioner
    val key = new Text(ShuffleKey("T|dblp|ü", "0"))
    assertEquals(
      partitioner.getPartition(key, new Text(""), 9),
      StableKeyHash.partition(StableKeyHash.fnv1a64("T|dblp|ü"), 9)
    )
  }

  test("a key's parts can be read back") {
    val k = ShuffleKey("B|researcher|name|a b", "sort\u0001x")
    assertEquals(ShuffleKey.group(k), "B|researcher|name|a b")
    assertEquals(ShuffleKey.sort(k), "sort\u0001x")
    assertEquals(ShuffleKey.kind(k), "B")
  }

  test("a group holding NUL is refused, because it could not be split back") {
    intercept[IllegalArgumentException](ShuffleKey("a\u0000b", "s"))
  }

  private def rawCompare(comparator: GroupOnlyComparator, a: Text, b: Text): Int =
    val bufferA = new DataOutputBuffer()
    a.write(bufferA)
    val bufferB = new DataOutputBuffer()
    b.write(bufferB)
    comparator.compare(bufferA.getData, 0, bufferA.getLength, bufferB.getData, 0, bufferB.getLength)

  test("grouping compares only the group, in raw and object forms") {
    val comparator = new GroupOnlyComparator
    val a = new Text(ShuffleKey("g1", "aaa"))
    val b = new Text(ShuffleKey("g1", "zzz"))
    val c = new Text(ShuffleKey("g2", "aaa"))
    assertEquals(rawCompare(comparator, a, b), 0)
    assert(rawCompare(comparator, a, c) < 0)
    assert(rawCompare(comparator, c, a) > 0)
    assertEquals(comparator.compare(a, b), 0)
    assert(comparator.compare(a, c) < 0)
  }

  test("a shorter group sorts before a longer one sharing its prefix, so groups stay together") {
    val comparator = new org.apache.hadoop.io.Text.Comparator
    def rawText(t: Text): (Array[Byte], Int) =
      val b = new DataOutputBuffer()
      t.write(b)
      (b.getData, b.getLength)
    val (a, la) = rawText(new Text(ShuffleKey("a", "z")))
    val (b, lb) = rawText(new Text(ShuffleKey("a!", "a")))
    assert(comparator.compare(a, 0, la, b, 0, lb) < 0)
  }

  test("a long key's length prefix does not disturb raw grouping") {
    val comparator = new GroupOnlyComparator
    val longGroup = "x" * 400
    assertEquals(
      rawCompare(
        comparator,
        new Text(ShuffleKey(longGroup, "a")),
        new Text(ShuffleKey(longGroup, "b"))
      ),
      0
    )
    assert(
      rawCompare(
        comparator,
        new Text(ShuffleKey(longGroup, "a")),
        new Text(ShuffleKey(longGroup + "y", "a"))
      ) < 0
    )
  }

  test("block groups round trip, including a value holding the separator") {
    val key = BlockKey(BlockingKeyType.Composite, "normalized-name:a|year=2020")
    val group = BlockGroups.group(MatchEntityKind.Researcher, key)
    assertEquals(BlockGroups.parse(group), (MatchEntityKind.Researcher, key))
  }

  // ---- Rejected records --------------------------------------------------------------------

  private val run = RunContext(Fixtures.provenance(), Fixtures.OutputUri)

  test("rejected format: version, reason, offset, and a full checksum of a cut raw record") {
    val raw = "x" * (RejectedRecord.MaxRawChars + 10)
    val r = Rejects.build(
      run,
      Rejects.record(RejectReason.MissingTitle, "no title"),
      "file:///in",
      42L,
      raw
    )
    assertEquals(r.schemaVersion, 1)
    assertEquals(r.reason, "missing-title")
    assertEquals(r.scope, "record")
    assertEquals(r.sourceOffset, 42L)
    assertEquals(r.raw.length, RejectedRecord.MaxRawChars)
    assert(r.rawTruncated)
    assertEquals(r.rawSha256, "sha256:" + Digests.sha256Hex(raw))
    assert(Wire.encodeValidated(r).isRight)
    assertEquals(Wire.decode[RejectedRecord](Wire.encode(r)), Right(r))
  }

  test("rejected format: unknown reason, bad URI, and a negative offset are refused") {
    val r = Rejects.build(
      run,
      Rejects.field(RejectReason.InvalidIdentifier, "d"),
      "file:///in",
      1L,
      "raw"
    )
    assertEquals(r.scope, "field")
    assert(!r.rawTruncated)
    assert(Wire.validate(r.copy(reason = "bored")).isLeft)
    assert(Wire.validate(r.copy(sourceUri = "not a uri")).isLeft)
    assert(Wire.validate(r.copy(sourceOffset = -1L)).isLeft)
  }

  test("rejected format: every reason wire name is distinct") {
    val names = RejectReason.values.map(_.wire).toSeq
    assertEquals(names.distinct, names)
  }

  test("reject keys sort by source offset inside one source") {
    val a =
      Rejects.build(run, Rejects.record(RejectReason.MissingTitle, "d"), "file:///in", 9L, "a")
    val b =
      Rejects.build(run, Rejects.record(RejectReason.MissingTitle, "d"), "file:///in", 10L, "b")
    assert(Rejects.shuffleKey(a) < Rejects.shuffleKey(b))
    assertEquals(Rejects.scopeAndReason(Rejects.shuffleKey(a)), ("record", "missing-title"))
  }

  // ---- Provenance rule ---------------------------------------------------------------------

  private def conf(): Configuration =
    val c = new Configuration(false)
    c.set(ConfKeys.Stage, "J01-DblpExtract")
    c.set(ConfKeys.DatasetId, "dblp")
    c.set(ConfKeys.ManifestVersion, "m")
    c.set(ConfKeys.ManifestChecksum, Fixtures.Manifest)
    c.set(ConfKeys.ConfigHash, Fixtures.ConfigHash)
    c.set(ConfKeys.GitCommit, Fixtures.Commit)
    c.set(ConfKeys.InputUris, "file:///a\nfile:///b")
    c.set(ConfKeys.OutputUri, "file:///out/run=1")
    c

  test("a task's provenance states its own transformation, from job configuration only") {
    val r = RunContext.fromConf(conf())
    val p = r.provenance()
    assertEquals(p.stage, "J01-DblpExtract")
    assertEquals(p.inputUris, Seq("file:///a", "file:///b"))
    assertEquals(p.outputUris, Seq("file:///out/run=1"))
    assertEquals((p.inputRecordCount, p.outputRecordCount, p.rejectedRecordCount), (1L, 1L, 0L))
    assertEquals(r.provenance(7L).inputRecordCount, 7L)
    assert(Provenance.contract.validate(r.provenance(7L)).isEmpty, "the run ID still validates")
  }

  test("two tasks on the same configuration get the same run ID") {
    assertEquals(RunContext.fromConf(conf()).runId, RunContext.fromConf(conf()).runId)
  }

  test("a task refuses to start without its provenance configuration") {
    val c = conf()
    c.unset(ConfKeys.GitCommit)
    intercept[IllegalStateException](RunContext.fromConf(c))
  }

  test("a reducer's group count is written without disturbing the rest of the line") {
    val json = Wire.encode(
      Topic(
        3,
        StableIds.topicId(
          scholarchain.core.ids.SourceKey.of(SourceType.OpenAlex, "T1").toOption.get
        ),
        SourceType.OpenAlex,
        "T1",
        "N",
        None,
        Fixtures.provenance()
      )
    )
    val updated = JsonLines.withInputCount(json, 5L)
    val decoded = Wire.decode[Topic](updated).toOption.get
    assertEquals(decoded.provenance.inputRecordCount, 5L)
    assertEquals(updated, json.replace("\"inputRecordCount\":1", "\"inputRecordCount\":5"))
    assertEquals(JsonLines.withInputCount(json, 1L), json)
  }

  // ---- Paths, arguments, and the manifest --------------------------------------------------

  test("output paths hold the run ID and snapshot and are functions of them") {
    val a =
      JobRunner.outputUri("s3://b/curated", "J01-DblpExtract", "dblp", "dblp-2026-10-03", "abc")
    assertEquals(a, "s3://b/curated/J01-DblpExtract/dataset=dblp/snapshot=dblp-2026-10-03/run=abc")
    new Path(a) // Path refuses a colon in a segment; a run ID's prefix is left out for that reason.
    assertEquals(JobRunner.runHex("run:0123"), "0123")
  }

  test("Hadoop's file:/x form becomes a URI that core's rule accepts") {
    assertEquals(Uris.of(new Path("file:/a/b.xml")), "file:///a/b.xml")
    assertEquals(Uris.of(new Path("s3://bucket/a")), "s3://bucket/a")
  }

  private val required = Seq(
    "--output-root",
    "file:///root/",
    "--manifest",
    "file:///m.yaml",
    "--git-commit",
    Fixtures.Commit,
    "--git-dirty",
    "true",
    "--input",
    "dblp=file:///a,file:///b"
  )

  test("arguments parse, with defaults, and the root loses a trailing slash") {
    val c = PipelineConfig.parse(required).toOption.get
    assertEquals(c.outputRoot, "file:///root")
    assertEquals(c.inputs("dblp"), Seq("file:///a", "file:///b"))
    assertEquals(c.gitDirty, true)
    assertEquals(c.maxBlockSize, 1000)
    assertEquals(c.oversizeTeamThreshold, 100)
    assertEquals(c.teamExpansionLimit, 5000)
    assertEquals(c.mapOutputCodec, "org.apache.hadoop.io.compress.DefaultCodec")
  }

  test("bad arguments are refused: an unselected dataset, a missing flag, a non-positive size") {
    assert(PipelineConfig.parse(required ++ Seq("--input", "orcid=file:///x")).isLeft)
    assert(PipelineConfig.parse(required.drop(2)).isLeft)
    assert(PipelineConfig.parse(required ++ Seq("--max-block-size", "0")).isLeft)
    assert(PipelineConfig.parse(required ++ Seq("stray")).isLeft)
  }

  test("every parameter that changes output feeds the config hash") {
    val base = PipelineConfig.parse(required).toOption.get
    val variants = Seq(
      base.copy(maxBlockSize = 7),
      base.copy(reducers = 7),
      base.copy(oversizeTeamThreshold = 7),
      base.copy(teamExpansionLimit = 7),
      base.copy(yearMax = 7),
      base.copy(gitDirty = false),
      base.copy(maxExactGroupSize = 7),
      base.copy(yearMin = 7),
      base.copy(dblpEncoding = "UTF-8"),
      base.copy(allowTruncatedGzip = true),
      base.copy(mapOutputCodec = "x")
    )
    val hashes = (base +: variants).map(c => StableIds.runConfigHash(c.parameters))
    assertEquals(hashes.distinct.size, hashes.size)
  }

  test("repeated and unknown arguments are refused, naming the argument") {
    assertEquals(
      PipelineConfig.parse(required ++ Seq("--reducers", "1", "--reducers", "2")).left.toOption,
      Some("repeated argument --reducers")
    )
    assertEquals(
      PipelineConfig.parse(required ++ Seq("--reducer", "1")).left.toOption,
      Some("unknown argument '--reducer'")
    )
    assert(
      PipelineConfig.parse(required ++ Seq("--input", "dblp=file:///c")).isLeft,
      "one dataset twice"
    )
    assert(
      PipelineConfig
        .parse(required ++ Seq("--allow-truncated-gzip", "--allow-truncated-gzip"))
        .isLeft
    )
  }

  test("D25 a space or control character in any path is refused before a job starts") {
    assert(PipelineConfig.parse(required ++ Seq("--input", "ror=file:///a b.jsonl")).isLeft)
    assert(PipelineConfig.parse(required ++ Seq("--input", "ror=file:///a\u0001b")).isLeft)
    val other = required.updated(1, "file:///a b")
    assert(PipelineConfig.parse(other).isLeft)
  }

  test("D25 why it is refused: Hadoop takes %20 literally, so encoding would name another file") {
    assertEquals(new Path("file:///a/b%20c").toUri.getPath, "/a/b%20c")
  }

  test(
    "Digests keeps strings apart that UTF-8 would merge, and leaves well-formed text as it was"
  ) {
    val distinct = Seq("a\ud800", "a\ud801", "a\udc00", "a?", "a�", "\ud800a", "\udc00\ud800")
    val digests = distinct.map(Digests.sha256Hex)
    assertEquals(digests.distinct.size, distinct.size, digests.toString)
    Seq("", "a?", "plain", "é", "a😀", "a�").foreach { s =>
      assertEquals(
        Digests.sha256Hex(s),
        scholarchain.core.ids.StableHash.textSha256(s).stripPrefix("sha256:"),
        s
      )
    }
    assert(digests.forall(_.matches("[0-9a-f]{64}")), digests.toString)
  }

  test(
    "known limit, pinned: an output and rawSha256 still see a lone surrogate as a question mark"
  ) {
    assertEquals(new Text("a\ud800").toString, "a?")
    assertEquals(
      scholarchain.core.ids.StableHash.textSha256("a\ud800"),
      scholarchain.core.ids.StableHash.textSha256("a?")
    )
  }

  test("every shuffle group check refuses controls, and safe cuts never split a surrogate pair") {
    assert(ShuffleKey.clean("R|ok key"))
    assert(!ShuffleKey.clean("R|a\u0000b"))
    assert(!ShuffleKey.clean("R|a\u0085b"))
    assertEquals(Rejects.safeTake("ab𠮷c", 3), "ab")
    assertEquals(Rejects.safeTake("ab𠮷c", 4), "ab𠮷")
    assertEquals(Rejects.safeTake("abc", 9), "abc")
  }

  test("the real manifest gives its version and each selected dataset's snapshot") {
    val text =
      new String(Files.readAllBytes(Paths.get("../../datasets/dataset-manifest.yaml")), UTF_8)
    val m = ManifestInfo.parse(text, Fixtures.Manifest).toOption.get
    // Read without the parser, so that a bumped version does not need this test edited.
    val declared = text.linesIterator.collectFirst {
      case l if l.startsWith("manifest_version:") => l.split('"')(1)
    }.get
    assert(declared.matches("""\d{4}-\d{2}-\d{2}\.\d+"""), declared)
    assertEquals(m.version, declared)
    assertEquals(
      PipelineConfig.Selected.map(m.snapshots),
      Seq(
        "dblp-2026-10-03",
        "openalex-api-2026-10-27",
        "crossref-api-2026-10-27",
        "opencitations-api-2026-10-28",
        "ror-api-2026-10-27"
      )
    )
    assert(!m.snapshots.contains("orcid"), "an excluded dataset has no snapshot")
  }

  // ---- Index and export helpers ------------------------------------------------------------

  test("an exact index entry's join key is entity kind, type, and value") {
    val a = Fixtures.provenance()
    val ref = RecordRef(
      StableIds.workId(scholarchain.core.ids.WorkAnchor.doi("10.5555/a").toOption.get).asRef,
      SourceType.Dblp,
      "k/1"
    )
    val e = ExactIdentifierEntry
      .create(MatchEntityKind.Work, IdentifierType.Doi, "10.5555/A", ref, a)
      .toOption
      .get
    assertEquals(IdentifierIndex.joinGroup("J", e), "J|work|doi|10.5555/a")
  }

  test("export refuses a line that fails its contract, and an unknown directory") {
    assert(GraphExport.identify(Outputs.Works, """{"schemaVersion":3}""").isLeft)
    assert(GraphExport.identify("unknown", "{}").isLeft)
  }
