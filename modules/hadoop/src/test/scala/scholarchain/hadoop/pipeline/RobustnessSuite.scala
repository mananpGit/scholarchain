package scholarchain.hadoop.pipeline

import munit.FunSuite
import org.apache.hadoop.conf.Configuration
import scholarchain.core.model.*
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpXmlInputFormat
import scholarchain.hadoop.jobs.*
import scholarchain.hadoop.testsupport.{DeleteFaultFileSystem, Fixtures, LocalHadoop}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Hostile and unusual inputs through real jobs. Each test names the defect it pins. */
class RobustnessSuite extends FunSuite:
  private lazy val scratch: Path = Fixtures.tempDir("robustness")
  private val serial = new AtomicInteger()
  private val manifest = Paths.get("../../datasets/dataset-manifest.yaml").toAbsolutePath.normalize
  private val soloManifest =
    ManifestInfo("m", Fixtures.Manifest, PipelineConfig.Selected.map(i => i -> s"$i-snap").toMap)

  private def fresh(name: String): Path =
    val p = scratch.resolve(f"${serial.incrementAndGet()}%03d-$name")
    Files.createDirectories(p)
    p

  private def write(
      dir: Path,
      name: String,
      text: String,
      encoding: java.nio.charset.Charset = ISO_8859_1
  ): Path =
    val p = dir.resolve(name)
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(encoding))
    p

  private def dblp(records: String*) = "<dblp>\n" + records.mkString("\n") + "\n</dblp>\n"

  private def art(
      key: String,
      title: String = "A Title.",
      mdate: String = "2020-01-01",
      authors: Seq[String] = Seq("Ann Lee"),
      tag: String = "article",
      extra: String = ""
  ) =
    val a = authors.map(n => s"<author>$n</author>").mkString
    s"""<$tag mdate="$mdate" key="$key">$a<title>$title</title><year>2020</year>$extra</$tag>"""

  private def config(root: Path, inputs: Map[String, Seq[Path]], extra: String*): PipelineConfig =
    val defaults =
      Seq("--reducers" -> "2", "--git-commit" -> Fixtures.Commit, "--git-dirty" -> "true")
        .filterNot((k, _) => extra.contains(k))
        .flatMap((k, v) => Seq(k, v))
    PipelineConfig
      .parse(
        Seq(
          "--output-root",
          LocalHadoop.uri(root),
          "--manifest",
          LocalHadoop.uri(manifest),
          "--unverified-inputs" // Every input here is generated, so it is in no manifest.
        ) ++ defaults ++
          inputs.toSeq
            .flatMap((id, ps) => Seq("--input", s"$id=${ps.map(LocalHadoop.uri).mkString(",")}")) ++
          extra
      )
      .fold(m => throw IllegalArgumentException(m), identity)

  private def chain(base: Path, inputs: Map[String, Seq[Path]], extra: String*): Seq[JobResult] =
    PipelineDriver.runChain(
      LocalHadoop.conf(base.resolve("s"), 4),
      config(base.resolve("p"), inputs, extra*)
    )

  private def runner(
      base: Path,
      conf: Option[Configuration] = None,
      extra: Seq[String] = Nil
  ): JobRunner =
    new JobRunner(
      conf.getOrElse(LocalHadoop.conf(base.resolve("s"), 4)),
      config(base.resolve("p"), Map("dblp" -> Seq(base)), extra*),
      soloManifest
    )

  private def j01(
      base: Path,
      input: Path,
      conf: Option[Configuration] = None,
      extra: Seq[String] = Nil
  ): JobResult =
    runner(base, conf, extra).run(
      JobSpec(
        "J01-DblpExtract",
        "dblp",
        "dblp-snap",
        Seq(LocalHadoop.uri(input)),
        Nil,
        classOf[DblpXmlInputFormat],
        classOf[DblpExtractMapper],
        classOf[NormalizeReducer]
      )
    )

  private def j02(
      base: Path,
      dataset: String,
      input: Path,
      conf: Option[Configuration] = None,
      extra: Seq[String] = Nil
  ): JobResult =
    runner(base, conf, extra).run(
      JobSpec(
        "J02-SourceNormalize",
        dataset,
        s"$dataset-snap",
        Seq(LocalHadoop.uri(input)),
        Nil,
        JobInputs.Text,
        classOf[SourceNormalizeMapper],
        classOf[NormalizeReducer]
      )
    )

  private def lines(r: JobResult, output: String): Vector[String] =
    LocalHadoop.partLines(Paths.get(java.net.URI.create(s"${r.outputUri}/$output")))

  private def counter(r: JobResult, group: String, name: String): Long =
    r.provenance.counters.find(c => c.group == group && c.name == name).fold(0L)(_.value)

  private def scholar(r: JobResult, name: String): Long = counter(r, Counters.Group, name)
  private def reason(r: JobResult, name: String): Long = counter(r, Counters.RejectedByReason, name)

  private def rejects(r: JobResult): Vector[RejectedRecord] =
    lines(r, Outputs.RejectedDir).map(j => Wire.decode[RejectedRecord](j).toOption.get)

  private def works(r: JobResult): Vector[WorkRecord] =
    lines(r, Outputs.Works).map(j => Wire.decode[WorkRecord](j).toOption.get)

  private def stage(rs: Seq[JobResult], name: String, dataset: String = ""): JobResult =
    rs.find(r => r.stage == name && (dataset.isEmpty || r.datasetId == dataset)).get

  // ---- Scanner through a job --------------------------------------------------------------------

  test("D01 D03 D04 valid XML with awkward text parses through a real job") {
    val base = fresh("valid")
    val input = write(
      base,
      "in.xml",
      dblp(
        """<article key="a"><title><![CDATA[About </article> tags]]></title><year>2020</year></article>""",
        """<article key="b"><title><![CDATA[AT&T; R&D; caf&eacute;]]></title><year>2020</year></article>""",
        """<article key="c"><!-- old </article> &undefined; --><title>Three.</title><year>2020</year></article>"""
      )
    )
    val r = j01(base, input)
    assertEquals(rejects(r), Vector.empty)
    val titles = works(r).map(w => w.sourceWorkKey -> w.title).toMap
    assertEquals(titles("a"), "About </article> tags")
    assertEquals(titles("b"), "AT&T; R&D; caf&eacute;")
    assertEquals(titles("c"), "Three.")
  }

  test("D07 D08 D09 a broken or unknown record costs only itself, and every one is rejected") {
    val base = fresh("broken")
    val input = write(
      base,
      "in.xml",
      dblp(
        """<article key="open"><title>Never closed.</title><year>2020</year>""",
        art("after-open"),
        """<article key="quote><title>Q.</title><year>2020</year></article>""",
        art("after-quote"),
        """<software key="s"><title>Tool.</title><year>2020</year></software>""",
        """<ARTICLE key="u"><title>Caps.</title><year>2020</year></ARTICLE>""",
        art("last")
      )
    )
    val r = j01(base, input)
    assertEquals(scholar(r, Counters.Input), 7L)
    assertEquals(works(r).map(_.sourceWorkKey).toSet, Set("after-open", "after-quote", "last"))
    assertEquals(reason(r, "truncated-record"), 1L)
    assertEquals(reason(r, "malformed-xml"), 1L)
    assertEquals(reason(r, "unsupported-record-type"), 2L)
    assertEquals(
      scholar(r, Counters.Input),
      scholar(r, Counters.Accepted) + scholar(r, Counters.Rejected)
    )
  }

  test("gzip input also resynchronises, and does not lose the rest of the file") {
    val base = fresh("gzip-resync")
    val text = dblp("""<article key="open"><title>Never closed.""", art("n"), art("l"))
    val out = new java.io.ByteArrayOutputStream()
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(text.getBytes(ISO_8859_1))
    gz.close()
    val input = base.resolve("in.xml.gz")
    Files.write(input, out.toByteArray)
    val r = j01(base, input)
    assertEquals(works(r).map(_.sourceWorkKey).toSet, Set("n", "l"))
    assertEquals(reason(r, "truncated-record"), 1L)
  }

  test("an input cut inside a tag name is flagged by a counter, in a real job") {
    val base = fresh("cut-tag")
    val r = j01(base, write(base, "in.xml", "<dblp>\n" + art("a") + "\n<artic"))
    assertEquals(scholar(r, Counters.Input), 1L)
    assertEquals(counter(r, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 1L)
    val clean = fresh("clean-end")
    val c = j01(clean, write(clean, "in.xml", dblp(art("a"))))
    assertEquals(counter(c, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 0L)
  }

  test("D14 D15 D16 entity declarations through a real job") {
    val hidden = fresh("hidden")
    val a = j01(
      hidden,
      write(
        hidden,
        "in.xml",
        """<!DOCTYPE dblp [ <!-- <!ENTITY h "x"> --> ]><dblp><article key="a"><title>&h;</title><year>2020</year></article></dblp>"""
      )
    )
    assertEquals(rejects(a).map(_.reason), Vector("undefined-entity"))

    val inject = fresh("inject")
    val b = j01(
      inject,
      write(
        inject,
        "in.xml",
        """<!DOCTYPE dblp [ <!ENTITY inj '" mdate="9999-12-31'> ]><dblp>""" +
          """<article mdate="2020-01-01" key="k"><title>Legit.</title><year>2020</year></article>""" +
          """<article key="k&inj;"><title>Injected.</title><year>2020</year></article></dblp>"""
      )
    )
    assert(works(b).exists(w => w.sourceWorkKey == "k" && w.title == "Legit."))

    val big = fresh("big")
    val conf = LocalHadoop.conf(big.resolve("s"), 4)
    conf.setInt(ConfKeys.MaxRecordBytes, 4096)
    val value = "x" * 100000
    val c = j01(
      big,
      write(
        big,
        "in.xml",
        s"""<!DOCTYPE dblp [ <!ENTITY big "$value"> ]><dblp><article key="a"><title>${"&big;" * 200}</title><year>2020</year></article></dblp>"""
      ),
      Some(conf)
    )
    assertEquals(reason(c, "record-too-large"), 1L)
    assertEquals(works(c), Vector.empty)
  }

  test("D17 a declared encoding outranks the option; without one, the option applies") {
    val base = fresh("declared-utf8")
    val utf8 = j01(
      base,
      write(
        base,
        "in.xml",
        """<?xml version="1.0" encoding="UTF-8"?><dblp>""" + art(
          "a",
          title = "José.",
          authors = Seq("José Lee")
        ) + "</dblp>",
        UTF_8
      )
    )
    assertEquals(works(utf8).map(_.title), Vector("José."))

    val plain = fresh("undeclared-latin1")
    val latin1 = j01(plain, write(plain, "in.xml", dblp(art("a", title = "José."))))
    assertEquals(works(latin1).map(_.title), Vector("José."))

    val bom = fresh("bom")
    val input = bom.resolve("in.xml")
    Files.write(
      input,
      Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte) ++ dblp(art("a", title = "José."))
        .getBytes(UTF_8)
    )
    assertEquals(works(j01(bom, input)).map(_.title), Vector("José."))
  }

  test(
    "D17 an encoding this reader cannot honour fails the job, with its cause, rather than mangling"
  ) {
    val unknown = fresh("unknown-encoding")
    val a = intercept[IllegalStateException] {
      j01(
        unknown,
        write(
          unknown,
          "in.xml",
          """<?xml version="1.0" encoding="NOT-A-CHARSET"?><dblp>""" + art("a") + "</dblp>"
        )
      )
    }
    assert(a.getMessage.contains("NOT-A-CHARSET"), a.getMessage)

    val utf16 = fresh("utf16")
    val input = utf16.resolve("in.xml")
    Files.write(input, dblp(art("a")).getBytes(java.nio.charset.StandardCharsets.UTF_16))
    val b = intercept[IllegalStateException](j01(utf16, input))
    assert(b.getMessage.contains("UTF-16"), b.getMessage)
  }

  test("P13 a declared UTF-16 in ASCII-compatible bytes fails the job, with its cause") {
    val base = fresh("declared-utf16")
    val failure = intercept[IllegalStateException] {
      j01(
        base,
        write(base, "in.xml", """<?xml version="1.0" encoding="UTF-16"?>""" + dblp(art("a")))
      )
    }
    assert(failure.getMessage.contains("UTF-16"), failure.getMessage)
  }

  test("P13 an option naming a non-ASCII-compatible encoding fails the job too") {
    val base = fresh("option-utf16")
    val failure = intercept[IllegalStateException] {
      j01(base, write(base, "in.xml", dblp(art("a"))), extra = Seq("--dblp-encoding", "UTF-16"))
    }
    assert(failure.getMessage.contains("UTF-16"), failure.getMessage)
  }

  test("P14 UTF-16 with no byte order mark or declaration fails the job, with its cause") {
    Seq(
      "le" -> java.nio.charset.StandardCharsets.UTF_16LE,
      "be" -> java.nio.charset.StandardCharsets.UTF_16BE
    )
      .foreach { (name, charset) =>
        val base = fresh(s"bare-utf16-$name")
        val failure = intercept[IllegalStateException] {
          j01(base, write(base, "in.xml", dblp(art("a")), charset))
        }
        assert(failure.getMessage.contains("UTF-16"), failure.getMessage)
      }
  }

  test("P04 an unterminated comment inside a record sets the counter, as later records were lost") {
    val base = fresh("open-comment")
    val r = j01(
      base,
      write(
        base,
        "in.xml",
        dblp(
          """<article key="a"><!-- oops<title>T.</title><year>2020</year></article>""",
          art("b"),
          art("c")
        )
      )
    )
    assertEquals(scholar(r, Counters.Input), 1L)
    assertEquals(reason(r, "truncated-record"), 1L)
    assertEquals(counter(r, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 1L)
  }

  test("P04 the counter is the same however many splits read to the end of the file") {
    val base = fresh("open-comment-splits")
    val input =
      write(base, "in.xml", dblp(art("a"), art("b"), """<article key="c"><!-- oops""", art("d")))
    val conf = LocalHadoop.conf(base.resolve("s"), 4)
    conf.setLong("mapreduce.input.fileinputformat.split.maxsize", 40L)
    conf.setLong("mapreduce.input.fileinputformat.split.minsize", 1L)
    conf.setLong("fs.local.block.size", 40L)
    val r = j01(base, input, Some(conf))
    assertEquals(counter(r, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 1L)
    assertEquals(scholar(r, Counters.Input), 3L)
  }

  test("pinned limit: P01 P02 a nested key or mdate attribute splits its record, in a real job") {
    val cite = fresh("nested-key")
    val a = j01(
      cite,
      write(
        cite,
        "in.xml",
        dblp(
          """<article key="a"><title>See <cite key="b">ref</cite>.</title><year>2020</year></article>""",
          art("next")
        )
      )
    )
    assertEquals(scholar(a, Counters.Input), 4L)
    assertEquals(works(a).map(_.sourceWorkKey), Vector("next"))
    assertEquals(reason(a, "truncated-record"), 1L)
    assertEquals(reason(a, "unsupported-record-type"), 2L)
    val note = fresh("nested-mdate")
    val b = j01(
      note,
      write(
        note,
        "in.xml",
        dblp(
          """<article key="a"><title>T.</title><note mdate="2020-01-01">n</note><year>2020</year></article>"""
        )
      )
    )
    assertEquals(scholar(b, Counters.Input), 3L)
    assertEquals(works(b), Vector.empty)
  }

  test("D18 a too-large reject states its real size, limit, and whole-record checksum") {
    val base = fresh("too-large")
    val conf = LocalHadoop.conf(base.resolve("s"), 4)
    conf.setInt(ConfKeys.MaxRecordBytes, 100)
    val one = art("big1", title = "x" * 500)
    val two = art("big2", title = "y" * 500)
    val r = j01(base, write(base, "in.xml", dblp(one, two)), Some(conf))
    val rs = rejects(r)
    assertEquals(rs.map(_.reason), Vector("record-too-large", "record-too-large"))
    assertEquals(
      rs.map(_.rawSha256).toSet,
      Set(one, two).map(scholarchain.core.ids.StableHash.textSha256)
    )
    assert(rs.forall(_.rawTruncated))
    assert(rs.forall(_.detail.contains("over the limit of 100 bytes")), rs.map(_.detail).toString)
    assert(rs.exists(_.detail.contains(s"${one.length} bytes")))
    assert(rs.forall(_.raw.contains("""mdate="2020-01-01"""")), "the preview names the record")
  }

  // ---- Control characters in anything that reaches a shuffle key --------------------------------

  test("D19 a NUL in an OpenCitations OCI rejects the row, and the job finishes") {
    val base = fresh("oci")
    val input = write(
      base,
      "in.jsonl",
      """{"oci":"a\u0000b","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}""" + "\n" +
        """{"oci":"ok","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}""" + "\n",
      UTF_8
    )
    val r = j02(base, "opencitations", input)
    assertEquals(
      (scholar(r, Counters.Input), scholar(r, Counters.Accepted), scholar(r, Counters.Rejected)),
      (2L, 1L, 1L)
    )
  }

  test("D20 D21 a NUL in a DOI costs that identifier, and the chain finishes") {
    val base = fresh("doi-nul")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"T","publication_year":2020,"doi":"10.1000/a\u0000b"}""" + "\n" +
        """{"id":"W2","title":"T","publication_year":2020}""" + "\n",
      UTF_8
    )
    val rs = chain(base, Map("openalex" -> Seq(input)))
    val j02r = stage(rs, "J02-SourceNormalize")
    assertEquals(works(j02r).map(_.sourceWorkKey).toSet, Set("W1", "W2"))
    assertEquals(works(j02r).find(_.sourceWorkKey == "W1").flatMap(_.doi), None)
    assertEquals(reason(j02r, "invalid-identifier"), 1L)

    val base2 = fresh("oc-doi-nul")
    val oc = write(
      base2,
      "in.jsonl",
      """{"oci":"o","citing":"doi:10.1000/a\u0000b omid:br/1","cited":"doi:10.1000/b"}""" + "\n",
      UTF_8
    )
    assert(
      chain(base2, Map("opencitations" -> Seq(oc))).exists(_.stage == "J09-GraphCandidateExport")
    )
  }

  test("B1 a control character in an attribute value costs that attribute at the source") {
    val base = fresh("attribute-nul")
    val input = write(
      base,
      "in.jsonl",
      """{"oci":"o","citing":"doi:10.1000/a omid:br/1 pmid:12\u00003","cited":"doi:10.1000/b omid:br/2"}""" + "\n",
      UTF_8
    )
    val r = j02(base, "opencitations", input)
    assertEquals(scholar(r, Counters.Accepted), 1L)
    assertEquals(scholar(r, Counters.SchemaFailure), 1L)
    assertEquals(rejects(r).map(_.scope), Vector("field"))
    assert(!lines(r, Outputs.Attributes).exists(_.contains("pmid")))
  }

  test("B1 J09 rejects a record whose identity holds a control character, and the job finishes") {
    val base = fresh("j09-nul")
    val ref = RecordRef(
      scholarchain.core.ids.StableIds
        .workId(scholarchain.core.ids.WorkAnchor.doi("10.1000/a").toOption.get)
        .asRef,
      SourceType.Crossref,
      "10.1000/a"
    )
    def attribute(value: String) = Wire.encode(
      SourceAttributeRecord(
        SchemaVersions.SourceAttributeRecord.current,
        ref,
        "crossref-x",
        value,
        Fixtures.provenance("crossref")
      )
    )
    val file = write(
      base,
      "in/attributes/part-r-00000",
      attribute("a\u0000b") + "\n" + attribute("fine") + "\n",
      UTF_8
    )
    val r = runner(base).run(
      JobSpec(
        "J09-GraphCandidateExport",
        "crossref",
        "crossref-snap",
        Seq(LocalHadoop.uri(file.getParent)),
        Nil,
        JobInputs.Text,
        classOf[GraphExportMapper],
        classOf[GraphExportReducer]
      )
    )
    assertEquals(
      (scholar(r, Counters.Input), scholar(r, Counters.Accepted), scholar(r, Counters.Rejected)),
      (2L, 1L, 1L)
    )
    assertEquals(lines(r, "enrichment-attribute").size, 1)
  }

  // ---- The open-tag cap and malformed declarations ----------------------------------------------

  private val TagCap = 1024 * 1024

  private def keysKept(r: JobResult): Set[String] = works(r).map(_.sourceWorkKey).toSet

  test("R04 a self-closed nested tag of the record's name, past the cap, opens no level") {
    val base = fresh("r04")
    val nested = "<article pad=\"" + "x" * TagCap + "\"/>"
    val record = s"""<article key="a"><title>T.</title>$nested<year>2020</year></article>"""
    val r = j01(base, write(base, "in.xml", dblp(record, art("next"))))
    assertEquals(scholar(r, Counters.Input), 2L)
    assertEquals(keysKept(r), Set("a", "next"))
  }

  test("R05 a self-closed record past the cap ends at its own tag, and takes no successor") {
    val base = fresh("r05")
    val head = """<article key="a" pad=""""
    val capped = head + "x" * (TagCap + 100 - head.length) + "\"/>"
    val input = write(
      base,
      "in.xml",
      dblp(capped, """<article><title>No Key.</title><year>2020</year></article>""", art("next"))
    )
    val r = j01(base, input)
    assertEquals(scholar(r, Counters.Input), 3L, "self-closed, no key, and next")
    assertEquals(rejects(r).map(_.reason).sorted, Vector("missing-key", "missing-title"))
    assertEquals(keysKept(r), Set("next"))
  }

  test("a tag ending exactly at the cap, and an open tag past it, each stay one tag") {
    Seq(TagCap - 1, TagCap, TagCap + 1, TagCap + 5000).foreach { size =>
      val base = fresh(s"cap-$size")
      val head = """<article key="a" pad=""""
      val tail = "\">"
      val tag = head + "x" * (size - head.length - tail.length) + tail
      val record = tag + "<title>T.</title><year>2020</year></article>"
      val r = j01(base, write(base, "in.xml", dblp(record, art("next"))))
      assertEquals(scholar(r, Counters.Input), 2L, s"tag of $size bytes")
      assertEquals(keysKept(r), Set("a", "next"), s"tag of $size bytes")
    }
  }

  test("a root tag past the cap is still only the root") {
    val base = fresh("cap-root")
    val root = "<dblp pad=\"" + "x" * (TagCap + 100) + "\">"
    val r = j01(base, write(base, "in.xml", s"$root${art("a")}</dblp>"))
    assertEquals(keysKept(r), Set("a"))
    assertEquals(scholar(r, Counters.Input), 1L)
  }

  test("a capped tag cut by the end of the input still ends its record as incomplete") {
    val base = fresh("cap-eof")
    val cut = "<dblp>" + art("a") + """<article key="b" pad="""" + "x" * (TagCap + 100)
    val r = j01(base, write(base, "in.xml", cut))
    assertEquals(keysKept(r), Set("a"))
    assertEquals(reason(r, "truncated-record"), 1L)
  }

  test("known limit, pinned (R06): a key past the cap does not interrupt an unclosed record") {
    val base = fresh("r06")
    val capped =
      "<article pad=\"" + "x" * TagCap + """" key="b"><title>B.</title><year>2020</year></article>"""
    val input =
      write(base, "in.xml", dblp("""<article key="a"><title>Unclosed.</title>""", capped, art("c")))
    val r = j01(base, input)
    assertEquals(scholar(r, Counters.Input), 2L, "a and b end as one record, then c")
    assertEquals(keysKept(r), Set("c"))
    assertEquals(rejects(r).map(_.reason), Vector("truncated-record"))
    assert(rejects(r).head.raw.startsWith("""<article key="a">"""))
    assert(rejects(r).head.rawTruncated, "the reject holds a preview, and a checksum of all of it")
  }

  test(
    "a key past the cap under the root is still a record: only an unclosed one before it costs"
  ) {
    val base = fresh("r06-root")
    val capped =
      "<article pad=\"" + "x" * TagCap + """" key="b"><title>B.</title><year>2020</year></article>"""
    val r = j01(base, write(base, "in.xml", dblp(art("a"), capped, art("c"))))
    assertEquals(keysKept(r), Set("a", "b", "c"))
  }

  test("R08 a malformed '<![' that is not CDATA, between or in records, costs no later record") {
    Seq("<![oops>", "<![>", "<![CDAT>", "<![CDATA>", "<![INCLUDE x>").foreach { junk =>
      val base = fresh("r08")
      val r = j01(base, write(base, "in.xml", dblp(art("a"), junk, art("b"), art("c"))))
      assertEquals(keysKept(r), Set("a", "b", "c"), junk)
      assertEquals(counter(r, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 0L, junk)
    }
    val base = fresh("r08-inside")
    val inside = """<article key="m"><![oops><title>T.</title><year>2020</year></article>"""
    val r = j01(base, write(base, "in.xml", dblp(inside, art("b"))))
    assertEquals(scholar(r, Counters.Input), 2L)
    assert(keysKept(r).contains("b"))
  }

  test("a real CDATA section still hides a tag, and an unterminated one still sets the counter") {
    val base = fresh("cdata")
    val r = j01(
      base,
      write(
        base,
        "in.xml",
        dblp(
          """<article key="a"><title><![CDATA[x</article>y]]></title><year>2020</year></article>"""
        )
      )
    )
    assertEquals(works(r).map(_.title), Vector("x</article>y"))
    val cutBase = fresh("cdata-cut")
    val cut = j01(cutBase, write(cutBase, "in.xml", "<dblp><article key=\"a\"><![CDATA[x"))
    assertEquals(counter(cut, Counters.Detail, "DBLP_INPUT_ENDED_INSIDE_MARKUP"), 1L)
  }

  // ---- A work with no year, through every later job ---------------------------------------------

  test("an enrichment work with no year stays None through every job, and dblp still refuses one") {
    val base = fresh("no-year")
    val team = """"author":[{"given":"Ann","family":"Lee"},{"given":"Bo","family":"Wu"}]"""
    val crossref = write(
      base,
      "c.jsonl",
      Seq(
        s"""{"DOI":"10.5555/none","title":["Shared Title"],"issued":{"date-parts":[[null]]},$team}""",
        s"""{"DOI":"10.5555/dated","title":["Shared Title"],"issued":{"date-parts":[[2020]]},$team}"""
      ).mkString("\n") + "\n",
      UTF_8
    )
    val openalex = write(
      base,
      "o.jsonl",
      """{"id":"W1","doi":"10.5555/none","title":"Shared Title","authorships":[{"raw_author_name":"Ann Lee"},{"raw_author_name":"Bo Wu"}]}""" + "\n",
      UTF_8
    )
    val dblpInput = write(
      base,
      "d.xml",
      dblp(
        art("dated", title = "Shared Title", authors = Seq("Ann Lee", "Bo Wu")),
        """<article key="noyear"><title>Shared Title</title><author>Ann Lee</author></article>"""
      )
    )
    val rs = chain(
      base,
      Map("crossref" -> Seq(crossref), "openalex" -> Seq(openalex), "dblp" -> Seq(dblpInput))
    )

    val j01Result = stage(rs, "J01-DblpExtract")
    assertEquals(reason(j01Result, "missing-year"), 1L, "dblp still refuses a work with no year")
    assertEquals(counter(j01Result, Counters.Detail, "WORK_WITHOUT_YEAR"), 0L)

    val cr = stage(rs, "J02-SourceNormalize", "crossref")
    assertEquals(reason(cr, "missing-year"), 0L)
    assertEquals(counter(cr, Counters.Detail, "WORK_WITHOUT_YEAR"), 1L)
    assertEquals(
      works(cr).map(w => w.sourceWorkKey -> w.year).toMap,
      Map("10.5555/none" -> None, "10.5555/dated" -> Some(2020))
    )
    val oa = stage(rs, "J02-SourceNormalize", "openalex")
    assertEquals(works(oa).map(_.year), Vector(None))

    // Exact identifiers: the no-year works still join on their DOI.
    val joined = lines(stage(rs, "J04b-ExactIdentifierJoin"), Outputs.ExactMatches)
      .map(j => Wire.decode[ExactIdentifierMatch](j).toOption.get)
    assert(
      joined.exists(_.identifierValue == "10.5555/none"),
      joined.map(_.identifierValue).toString
    )

    // Blocking: no `year` key from a no-year work; its title key still blocks it with the others.
    val members = lines(stage(rs, "J05a-BlockMembers"), Outputs.Members)
      .map(upickle.default.read[BlockMember](_))
    val noYear = members.find(m => m.ref.sourceKey == "10.5555/none").get
    assertEquals(noYear.year, None)
    assertEquals(
      scholarchain.hadoop.blocking.BlockingKeys.primary(noYear).map(_.keyType),
      Seq(BlockingKeyType.Title)
    )

    // Candidate features: `year_gap` is absent, not zero, when either year is unknown.
    val candidates = lines(stage(rs, "J06b-CandidateJoin"), Outputs.Candidates)
      .map(j => Wire.decode[MatchCandidate](j).toOption.get)
    def holds(c: MatchCandidate, key: String) =
      c.left.sourceKey == key || c.right.sourceKey == key
    val withNone = candidates.filter(c =>
      c.entityKind == MatchEntityKind.Work && holds(c, "10.5555/none") && holds(c, "10.5555/dated")
    )
    assert(withNone.nonEmpty, "the no-year work is a candidate for the same title")
    withNone.foreach(c => assert(!c.numericFeatures.contains("year_gap"), c.toString))
    val bothDated = candidates.filter(c =>
      c.entityKind == MatchEntityKind.Work && holds(c, "10.5555/dated") && holds(c, "dated")
    )
    assert(bothDated.exists(_.numericFeatures.contains("year_gap")), candidates.size.toString)

    // Teams, author-paper records, and every pair record keep the year as it is.
    val j07 = stage(rs, "J07-PublicationTeam", "crossref")
    val teams = lines(j07, Outputs.Teams).map(j => Wire.decode[MentionTeamRecord](j).toOption.get)
    assertEquals(teams.find(_.sourceWorkKey == "10.5555/none").get.year, None)
    assertEquals(teams.find(_.sourceWorkKey == "10.5555/dated").get.year, Some(2020))
    val papers =
      lines(j07, Outputs.AuthorPapers).map(j => Wire.decode[AuthorPaperRecord](j).toOption.get)
    assertEquals(papers.filter(_.sourceWorkKey == "10.5555/none").map(_.year), Vector(None, None))
    val pairs = lines(stage(rs, "J08-CoauthorPairExpansion", "crossref"), Outputs.Pairs)
      .map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    assertEquals(pairs.filter(_.sourceWorkKey == "10.5555/none").map(_.year), Vector(None))
    assertEquals(pairs.filter(_.sourceWorkKey == "10.5555/dated").map(_.year), Vector(Some(2020)))

    // Export: the same records, unchanged, with nothing refused for the missing year.
    val j09 = stage(rs, "J09-GraphCandidateExport")
    assertEquals(scholar(j09, Counters.Rejected), 0L)
    val exportedPairs = lines(j09, "pair-candidate")
      .map(j => Wire.decode[MentionPairCandidate](j).toOption.get)
    assertEquals(exportedPairs.filter(_.sourceWorkKey == "10.5555/none").map(_.year), Vector(None))
    val exportedWorks = lines(j09, "work").map(j => Wire.decode[WorkRecord](j).toOption.get)
    assertEquals(
      exportedWorks.filter(_.sourceWorkKey == "10.5555/none").map(_.year),
      Vector(None)
    )
  }

  // ---- A job's working files must be gone before it can look finished ---------------------------

  private val withVenue =
    """{"id":"W1","title":"T","publication_year":2020,"primary_location":{"source":{"id":"S1","display_name":"V"}}}""" + "\n"

  private def faulty(base: Path, directory: String, mode: String): Configuration =
    DeleteFaultFileSystem.on(LocalHadoop.conf(base.resolve("s"), 4), directory, mode)

  private def outputDirOf(base: Path): Path =
    Using.resource(Files.walk(base.resolve("p"))) { paths =>
      paths.iterator.asScala
        .find(p => Files.isDirectory(p) && p.getFileName.toString.startsWith("run="))
        .get
    }

  Seq("enrichment-pending", "_consolidate").foreach { directory =>
    Seq(DeleteFaultFileSystem.Refuse, DeleteFaultFileSystem.LieDeleted).foreach { mode =>
      test(s"a $directory that is not removed ($mode) fails the job, with no sidecar") {
        val base = fresh(s"left-$mode$directory")
        val input = write(base, "in.jsonl", withVenue, UTF_8)
        val failure = intercept[IllegalStateException] {
          j02(base, "openalex", input, Some(faulty(base, directory, mode)))
        }
        assert(failure.getMessage.contains(directory), failure.getMessage)
        assert(failure.getMessage.contains("could not be removed"), failure.getMessage)
        val output = outputDirOf(base)
        assert(!Files.exists(output.resolve(JobRunner.JobSidecar)), "it must not look finished")
        assert(Files.exists(output.resolve(directory)), "the leftovers stay for inspection")
      }
    }

    test(s"a $directory already gone when deleted is not a failure") {
      val base = fresh(s"gone-$directory")
      val input = write(base, "in.jsonl", withVenue, UTF_8)
      val conf = faulty(base, directory, DeleteFaultFileSystem.GoneAlready)
      val r = j02(base, "openalex", input, Some(conf))
      assertEquals(lines(r, Outputs.Venues).size, 1)
      val output = Paths.get(java.net.URI.create(r.outputUri))
      assert(Files.exists(output.resolve(JobRunner.JobSidecar)))
      assert(!Files.exists(output.resolve(directory)))
    }
  }

  test("after a failed removal, a rerun is refused until a person clears the output, then works") {
    val base = fresh("left-rerun")
    val input = write(base, "in.jsonl", withVenue, UTF_8)
    intercept[IllegalStateException] {
      j02(
        base,
        "openalex",
        input,
        Some(faulty(base, Outputs.EnrichmentPending, DeleteFaultFileSystem.Refuse))
      )
    }
    val output = outputDirOf(base)
    val refusal = intercept[IllegalStateException](j02(base, "openalex", input))
    assert(refusal.getMessage.contains("an interrupted run"), refusal.getMessage)
    LocalHadoop.deleteTree(output)
    assertEquals(lines(j02(base, "openalex", input), Outputs.Venues).size, 1)
  }

  private val EncodedSurrogate = Array(0xed, 0xa0, 0xbd).map(_.toByte)

  test(
    "encoded surrogate bytes in a JSON line reach no record as a surrogate, through a real job"
  ) {
    val base = fresh("encoded-json")
    val input = base.resolve("in.jsonl")
    Files.write(
      input,
      """{"id":"W1","title":"A""".getBytes(UTF_8) ++ EncodedSurrogate ++
        """B","publication_year":2020}""".getBytes(UTF_8) ++ "\n".getBytes(UTF_8)
    )
    val r = j02(base, "openalex", input)
    assertEquals(works(r).size, 1)
    assert(!works(r).head.title.exists(Character.isSurrogate), works(r).head.title)
    assert(works(r).head.title.contains('�'), works(r).head.title)
  }

  test("encoded surrogate bytes in dblp XML reach no record as a surrogate, through a real job") {
    val base = fresh("encoded-xml")
    val input = base.resolve("in.xml")
    Files.write(
      input,
      """<dblp><article key="k"><title>A""".getBytes(UTF_8) ++ EncodedSurrogate ++
        """B.</title><year>2020</year></article></dblp>""".getBytes(UTF_8)
    )
    val r = j01(base, input, extra = Seq("--dblp-encoding", "UTF-8"))
    assertEquals(scholar(r, Counters.Input), 1L)
    works(r).foreach(w => assert(!w.title.exists(Character.isSurrogate), w.title))
    rejects(r).foreach(x => assert(!x.raw.exists(Character.isSurrogate), x.raw))
  }

  test("D31 a lone surrogate rejects the line, rather than silently becoming a question mark") {
    val base = fresh("lone")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"Lone \ud83d here","publication_year":2020}""" + "\n" +
        """{"id":"W2","title":"Pair 😀 kept","publication_year":2020}""" + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assertEquals(works(r).map(_.sourceWorkKey), Vector("W2"))
    assertEquals(works(r).map(_.title), Vector("Pair 😀 kept"))
    assertEquals(reason(r, "malformed-json"), 1L)
  }

  test("D29 a fallback title prefix keeps a surrogate pair whole") {
    val base = fresh("prefix")
    val titles =
      (0 until 4).map(i => s"""{"id":"W$i","title":"abcdefg𠮷 tail","publication_year":2020}""")
    val input = write(base, "in.jsonl", titles.mkString("\n") + "\n", UTF_8)
    val rs = chain(base, Map("openalex" -> Seq(input)), "--max-block-size", "2")
    val keys = lines(stage(rs, "J05c-BlockingKeyFallback"), Outputs.BlockKeys)
      .map(j => Wire.decode[BlockingKeyRecord](j).toOption.get.key.keyValue)
      .filter(_.contains("title="))
    assert(keys.nonEmpty)
    assert(keys.forall(_.endsWith("title=abcdefg𠮷")), keys.toString)
  }

  // ---- Nothing left to do ----------------------------------------------------------------------

  test("D23 when every record is rejected, the chain finishes with the rejects and a J09 record") {
    val base = fresh("all-rejected")
    val input = write(base, "in.xml", dblp("""<article key="x"><title>Wrong</titel></article>"""))
    val rs = chain(base, Map("dblp" -> Seq(input)))
    assertEquals(scholar(stage(rs, "J01-DblpExtract"), Counters.Rejected), 1L)
    val j09 = stage(rs, "J09-GraphCandidateExport")
    assertEquals(j09.provenance.inputRecordCount, 0L)
    assertEquals(j09.outputs, Nil)
    assert(j09.provenance.inputUris.exists(_.contains("J01-DblpExtract")))
    assert(
      Files.exists(Paths.get(java.net.URI.create(j09.outputUri)).resolve(JobRunner.JobSidecar))
    )
    Counters.Required.foreach(n =>
      assert(j09.provenance.counters.exists(c => c.group == Counters.Group && c.name == n), n)
    )
  }

  test("D24 an empty input finishes the chain") {
    val base = fresh("empty")
    val rs = chain(base, Map("dblp" -> Seq(write(base, "in.xml", ""))))
    assertEquals(scholar(stage(rs, "J01-DblpExtract"), Counters.Input), 0L)
    assert(rs.exists(_.stage == "J09-GraphCandidateExport"))
  }

  test("D23 one empty dataset does not stop the others from reaching J09") {
    val base = fresh("one-empty")
    val empty = write(base, "empty.xml", "")
    val line =
      """{"id":"W1","title":"T","publication_year":2020,"authorships":[{"author":{"display_name":"A B"}}]}"""
    val other = write(base, "in.jsonl", line + "\n", UTF_8)
    val rs = chain(base, Map("dblp" -> Seq(empty), "openalex" -> Seq(other)))
    assertEquals(lines(stage(rs, "J09-GraphCandidateExport"), "work").size, 1)
  }

  // ---- Winners cannot depend on the run ---------------------------------------------------------

  private lazy val tied = {
    val base = fresh("tied")
    write(
      base,
      "in.xml",
      dblp((1 to 8).flatMap { g =>
        Seq("Alpha", "Beta", "Gamma").map(v =>
          art(s"tie/$g", title = s"$v $g.", authors = Seq(s"$v Author$g"))
        )
      }*)
    )
  }

  private def winners(name: String, extra: String*): Map[String, String] =
    val r = j01(fresh(name), tied, extra = extra)
    works(r).map(w => w.sourceWorkKey -> w.title).toMap

  test("D26 the equal-mdate winner does not depend on the reducer count") {
    assertEquals(winners("r1", "--reducers", "1"), winners("r4", "--reducers", "4"))
  }

  test("D27 the equal-mdate winner does not depend on the git commit") {
    assertEquals(
      winners("ca", "--git-commit", "a" * 40),
      winners("cb", "--git-commit", "b" * 40)
    )
  }

  test("D28 the winner among differing institution names does not depend on the reducer count") {
    val body = (1 to 8).flatMap { i =>
      val ror = f"03yrm5c$i%02d"
      def authorship(name: String) =
        s"""{"author":{"display_name":"A B"},"institutions":[{"ror":"https://ror.org/$ror","display_name":"$name $i"}]}"""
      Seq(
        s"""{"id":"W${i}1","title":"T","publication_year":2020,"authorships":[${authorship(
            "Alpha"
          )}]}""",
        s"""{"id":"W${i}2","title":"T","publication_year":2020,"authorships":[${authorship(
            "Beta"
          )}]}"""
      )
    }
    val inputBase = fresh("d28")
    val input = write(inputBase, "in.jsonl", body.mkString("\n") + "\n", UTF_8)
    def names(n: Int) =
      val rs = chain(fresh(s"d28-$n"), Map("openalex" -> Seq(input)), "--reducers", n.toString)
      lines(stage(rs, "J09-GraphCandidateExport"), "institution")
        .map(j => Wire.decode[Institution](j).toOption.get)
        .map(i => i.sourceInstitutionKey -> i.name)
        .toMap
    assertEquals(names(1), names(4))
  }

  // ---- A superseded version leaves nothing behind ------------------------------------------------

  test("D34 M4 a superseded version leaves no venue, attribute, or field reject") {
    val base = fresh("superseded")
    val input = write(
      base,
      "in.xml",
      dblp(
        art(
          "d/1",
          title = "New.",
          mdate = "2021-01-01",
          tag = "inproceedings",
          extra = "<booktitle>Current Venue</booktitle>"
        ),
        art(
          "d/1",
          title = "Old.",
          mdate = "2001-01-01",
          tag = "inproceedings",
          authors = Seq("""<x orcid="bad"/>Old Author"""),
          extra =
            """<booktitle>Withdrawn Venue</booktitle><ee>https://doi.org/not-a-doi</ee><ee>https://old.example/</ee>"""
        )
      )
    )
    val r = j01(base, input)
    assertEquals(works(r).map(_.title), Vector("New."))
    assertEquals(
      lines(r, Outputs.Venues).map(j => Wire.decode[Venue](j).toOption.get.name),
      Vector("Current Venue")
    )
    assert(!lines(r, Outputs.Attributes).exists(_.contains("old.example")))
    assertEquals(rejects(r).map(_.reason), Vector("duplicate-superseded"))
    assert(
      !Files.exists(Paths.get(java.net.URI.create(s"${r.outputUri}/${Outputs.EnrichmentPending}"))),
      "working files go"
    )
    assert(
      !Files.exists(Paths.get(java.net.URI.create(s"${r.outputUri}/_consolidate"))),
      "working files go"
    )
    assert(!r.outputs.contains(Outputs.EnrichmentPending))
    assertEquals(counter(r, Counters.OutputRecords, Outputs.EnrichmentPending), 0L)
    assertEquals(counter(r, Counters.OutputRecords, Outputs.Venues), 1L)
  }

  test("M4 a surviving record's field rejects are still written") {
    val base = fresh("survivor-field")
    val r = j01(
      base,
      write(base, "in.xml", dblp(art("d/1", extra = "<ee>https://doi.org/not-a-doi</ee>")))
    )
    assertEquals(rejects(r).map(r => r.reason -> r.scope), Vector("invalid-identifier" -> "field"))
    assertEquals(scholar(r, Counters.RejectedField), 1L)
    assertEquals(counter(r, Counters.OutputRecords, Outputs.Rejected), 1L)
  }

  // ---- Oversize teams ---------------------------------------------------------------------------

  test("D35 a team over the limit is counted even when the limit is below the threshold") {
    val base = fresh("low-limit")
    val input = write(base, "in.xml", dblp(art("d/5", authors = (1 to 5).map(i => s"A$i B$i"))))
    val rs = chain(
      base,
      Map("dblp" -> Seq(input)),
      "--oversize-team-threshold",
      "10",
      "--team-expansion-limit",
      "3"
    )
    val j07 = stage(rs, "J07-PublicationTeam")
    val j08 = stage(rs, "J08-CoauthorPairExpansion")
    assertEquals(scholar(j07, Counters.OversizeAuthorTeam), 1L)
    assertEquals(scholar(j08, Counters.OversizeAuthorTeam), 1L)
    assertEquals(reason(j08, "oversize-team-not-expanded"), 1L)
    assertEquals(scholar(j08, Counters.EmittedPair), 0L)
  }

  // ---- Field rulings ----------------------------------------------------------------------------

  test("D36 a fractional year is refused rather than truncated, in OpenAlex and Crossref") {
    val a = fresh("frac-openalex")
    val alex = j02(
      a,
      "openalex",
      write(a, "in.jsonl", """{"id":"W1","title":"T","publication_year":2020.9}""" + "\n", UTF_8)
    )
    assertEquals(works(alex), Vector.empty)
    assertEquals(reason(alex, "year-out-of-range"), 1L)
    val c = fresh("frac-crossref")
    val cross = j02(
      c,
      "crossref",
      write(
        c,
        "in.jsonl",
        """{"DOI":"10.1000/a","title":["T"],"issued":{"date-parts":[[2020.9]]}}""" + "\n",
        UTF_8
      )
    )
    assertEquals(reason(cross, "year-out-of-range"), 1L)
  }

  test("D37 D38 a bad author name costs its source key, and keeps the work and the slot") {
    val base = fresh("bad-author")
    val long = "x" * 1100
    val r = j01(
      base,
      write(base, "in.xml", dblp(art("d/1", authors = Seq("A&#x85;B", long, "Fine Name"))))
    )
    assertEquals(works(r).map(_.sourceWorkKey), Vector("d/1"))
    val mentions = lines(r, Outputs.Mentions)
      .map(j => Wire.decode[AuthorMention](j).toOption.get)
      .sortBy(_.position)
    assertEquals(mentions.map(_.position), Vector(0, 1, 2))
    assertEquals(mentions.map(_.sourceAuthorKey), Vector(None, None, Some("Fine Name")))
    assertEquals(reason(r, "invalid-identifier"), 2L)
    assertEquals(rejects(r).map(_.scope).distinct, Vector("field"))
  }

  test("D37 D38 such a team still expands to n * (n - 1) / 2, through the whole chain") {
    val base = fresh("bad-author-chain")
    val input =
      write(base, "in.xml", dblp(art("d/1", authors = Seq("A&#x85;B", "x" * 1100, "Fine Name"))))
    val rs = chain(base, Map("dblp" -> Seq(input)))
    assertEquals(scholar(stage(rs, "J08-CoauthorPairExpansion"), Counters.EmittedPair), 3L)
  }

  // ---- Line cap ---------------------------------------------------------------------------------

  test("minor 7 a line over the cap is rejected whole, and the lines around it survive") {
    val base = fresh("line-cap")
    val conf = LocalHadoop.conf(base.resolve("s"), 4)
    conf.setInt(ConfKeys.MaxLineBytes, 200)
    def line(id: String, title: String) =
      s"""{"id":"$id","title":"$title","publication_year":2020}"""
    val input = write(
      base,
      "in.jsonl",
      Seq(line("W1", "T"), line("W2", "x" * 1000), line("W3", "T")).mkString("\n") + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input, Some(conf))
    assertEquals(scholar(r, Counters.Input), 3L)
    assertEquals(works(r).map(_.sourceWorkKey).toSet, Set("W1", "W3"))
    assertEquals(reason(r, "record-too-large"), 1L)
    assert(rejects(r).head.raw.length <= 200)
  }

  test("minor 7 the bounded reader keeps every line in one split, at every split point") {
    val base = fresh("line-splits")
    val text = (1 to 8)
      .map(i => s"""{"id":"W$i","title":"Title $i","publication_year":2020}""")
      .mkString("\n") + "\n"
    val input = write(base, "in.jsonl", text, UTF_8)
    val conf = new Configuration(false)
    conf.set("fs.defaultFS", "file:///")
    def read(start: Long, length: Long): Vector[(Long, String)] =
      val reader = new BoundedLineRecordReader
      reader.initialize(
        new org.apache.hadoop.mapreduce.lib.input.FileSplit(
          new org.apache.hadoop.fs.Path(LocalHadoop.uri(input)),
          start,
          length,
          Array.empty[String]
        ),
        new org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl(
          conf,
          new org.apache.hadoop.mapreduce.TaskAttemptID()
        )
      )
      try
        Iterator
          .continually(reader.nextKeyValue())
          .takeWhile(identity)
          .map(_ => reader.getCurrentKey.get -> reader.getCurrentValue.toString)
          .toVector
      finally reader.close()
    val size = text.length.toLong
    val all = read(0, size)
    assertEquals(all.map(_._2), text.linesIterator.toVector)
    (0L to size).foreach { split =>
      assertEquals(read(0, split) ++ read(split, size - split), all, s"split at $split")
    }
  }

  private val Bom = Array(0xef.toByte, 0xbb.toByte, 0xbf.toByte)

  test("P17 a UTF-8 byte order mark is not part of the first line, in a job and a gzip file") {
    def line(id: String) = s"""{"id":"$id","title":"T","publication_year":2020}"""
    val text = (line("W1") + "\n" + line("W2") + "\n").getBytes(UTF_8)
    val base = fresh("bom-line")
    val input = base.resolve("in.jsonl")
    Files.write(input, Bom ++ text)
    val r = j02(base, "openalex", input)
    assertEquals(rejects(r), Vector.empty)
    assertEquals(works(r).map(_.sourceWorkKey).toSet, Set("W1", "W2"))

    val zipped = fresh("bom-gzip")
    val gzInput = zipped.resolve("in.jsonl.gz")
    val out = new java.io.ByteArrayOutputStream()
    val gz = new java.util.zip.GZIPOutputStream(out)
    gz.write(Bom ++ text)
    gz.close()
    Files.write(gzInput, out.toByteArray)
    assertEquals(
      works(j02(zipped, "openalex", gzInput)).map(_.sourceWorkKey).toSet,
      Set("W1", "W2")
    )
  }

  private def readLines(input: Path, start: Long, length: Long, cap: Option[Int] = None) =
    val conf = new Configuration(false)
    conf.set("fs.defaultFS", "file:///")
    cap.foreach(conf.setInt(ConfKeys.MaxLineBytes, _))
    val reader = new BoundedLineRecordReader
    reader.initialize(
      new org.apache.hadoop.mapreduce.lib.input.FileSplit(
        new org.apache.hadoop.fs.Path(LocalHadoop.uri(input)),
        start,
        length,
        Array.empty[String]
      ),
      new org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl(
        conf,
        new org.apache.hadoop.mapreduce.TaskAttemptID()
      )
    )
    try
      Iterator
        .continually(reader.nextKeyValue())
        .takeWhile(identity)
        .map(_ => reader.getCurrentKey.get -> reader.getCurrentValue.toString)
        .toVector
    finally reader.close()

  test("P17 a byte order mark is skipped at every split point, and each line is read once") {
    val base = fresh("bom-splits")
    val input = base.resolve("in.jsonl")
    Files.write(input, Bom ++ "first\nsecond\nthird\n".getBytes(UTF_8))
    val size = Files.size(input)
    val all = readLines(input, 0, size)
    assertEquals(all, Vector(3L -> "first", 9L -> "second", 16L -> "third"))
    (0L to size).foreach { split =>
      assertEquals(
        readLines(input, 0, split) ++ readLines(input, split, size - split),
        all,
        s"split $split"
      )
    }
  }

  test(
    "P17 the cap counts the line and not the byte order mark, and a first line can still be cut"
  ) {
    val base = fresh("bom-cap")
    val input = base.resolve("in.jsonl")
    Files.write(input, Bom ++ "0123456789\nnext\n".getBytes(UTF_8))
    assertEquals(
      readLines(input, 0, Files.size(input), Some(10)).map(_._2),
      Vector("0123456789", "next")
    )
    assertEquals(readLines(input, 0, Files.size(input), Some(5)).map(_._2), Vector("01234", "next"))
    val plain = base.resolve("plain.jsonl")
    Files.write(plain, "0123456789\nnext\n".getBytes(UTF_8))
    assertEquals(readLines(plain, 0, Files.size(plain), Some(5)).map(_._2), Vector("01234", "next"))
    assertEquals(readLines(plain, 0, Files.size(plain), Some(5)).map(_._1), Vector(0L, 11L))
  }

  // ---- Reuse verifies a job's own files ----------------------------------------------------------

  private val Clean = Seq("--git-dirty", "false")

  private def cleanChain(name: String): (Path, Map[String, Seq[Path]], Seq[JobResult]) =
    val base = fresh(name)
    val xml = dblp(
      art("a", authors = Seq("A B", "C D")),
      """<article key="bad"><title>Wrong</titel></article>"""
    )
    val inputs = Map("dblp" -> Seq(write(base, "in.xml", xml)))
    (base, inputs, chain(base, inputs, Clean*))

  private def firstPart(r: JobResult, output: String): Path =
    val dir = Paths.get(java.net.URI.create(s"${r.outputUri}/$output"))
    val parts = Files.list(dir).iterator
    var found: Path = null
    while parts.hasNext do
      val p = parts.next()
      if p.getFileName.toString.startsWith("part-") && Files.size(p) > 0 && found == null then
        found = p
    found

  test("P28 reuse is refused when a final output's part file is gone") {
    val (base, inputs, first) = cleanChain("reuse-final")
    Files.delete(firstPart(stage(first, "J09-GraphCandidateExport"), "work"))
    val failure = intercept[IllegalStateException](chain(base, inputs, Clean*))
    assert(failure.getMessage.contains("which its sidecar does not state"), failure.getMessage)
  }

  test("P29 reuse is refused when a job's rejected file is gone") {
    val (base, inputs, first) = cleanChain("reuse-rejected")
    Files.delete(firstPart(stage(first, "J01-DblpExtract"), Outputs.RejectedDir))
    val failure = intercept[IllegalStateException](chain(base, inputs, Clean*))
    assert(failure.getMessage.contains("rejected"), failure.getMessage)
  }

  test("P28 reuse is refused when a final output's part file changed size") {
    val (base, inputs, first) = cleanChain("reuse-size")
    Files.write(
      firstPart(stage(first, "J09-GraphCandidateExport"), "work"),
      "x\n".getBytes(UTF_8),
      StandardOpenOption.APPEND
    )
    intercept[IllegalStateException](chain(base, inputs, Clean*))
  }

  test("intact output is still reused") {
    val (base, inputs, first) = cleanChain("reuse-intact")
    val again = chain(base, inputs, Clean*)
    assert(again.forall(_.reused))
    assertEquals(again.map(_.provenance), first.map(_.provenance))
  }

  test("pinned limit: P30 a same-size edit of a part file is not caught by the sidecar check") {
    val (base, inputs, first) = cleanChain("same-size")
    val part = firstPart(stage(first, "J01-DblpExtract"), Outputs.Works)
    val bytes = Files.readAllBytes(part)
    bytes(new String(bytes, ISO_8859_1).indexOf("A Title.")) = 'B'.toByte
    Files.write(part, bytes)
    assert(
      chain(base, inputs, Clean*).forall(_.reused),
      "the documented limit: file count and bytes agree"
    )
  }

  // ---- M6: branches with no test before ----------------------------------------------------------

  private def sharedDoi(base: Path): Seq[JobResult] =
    val xml =
      write(base, "in.xml", dblp(art("d/1", extra = "<ee>https://doi.org/10.5555/shared</ee>")))
    val alex = write(
      base,
      "in.jsonl",
      """{"id":"W1","doi":"https://doi.org/10.5555/shared","title":"Another Title","publication_year":2020,"authorships":[]}""" + "\n",
      UTF_8
    )
    chain(base, Map("dblp" -> Seq(xml), "openalex" -> Seq(alex)), "--max-exact-group-size", "1")

  test("M6 J04b oversize, blockable kind: an audit record, and no match") {
    val j04 = stage(sharedDoi(fresh("exact-work")), "J04b-ExactIdentifierJoin")
    assertEquals(scholar(j04, Counters.OversizeBlock), 1L)
    val blocks =
      lines(j04, Outputs.OversizeBlocks).map(j => Wire.decode[OversizeBlock](j).toOption.get)
    assertEquals(
      blocks.map(b => (b.entityKind, b.memberCount, b.maxBlockSize, b.disposition)),
      Vector((MatchEntityKind.Work, 2L, 1L, OversizeBlockDisposition.NotExpanded))
    )
    assertEquals(blocks.head.key.keyValue, "exact:doi=10.5555/shared")
    assertEquals(lines(j04, Outputs.ExactMatches), Vector.empty)
  }

  test("M6 J04b oversize, institution kind: a field-level reject, since core does not block them") {
    val base = fresh("exact-inst")
    def authorship(ror: String) =
      s"""{"author":{"display_name":"A B"},"institutions":[{"id":"https://openalex.org/I1","display_name":"Uni","ror":"https://ror.org/$ror"}]}"""
    val input = write(
      base,
      "in.jsonl",
      s"""{"id":"W1","title":"T","publication_year":2020,"authorships":[${authorship(
          "015h0qg34"
        )},${authorship("00y0xnp53")}]}""" + "\n",
      UTF_8
    )
    val rs = chain(base, Map("openalex" -> Seq(input)), "--max-exact-group-size", "1")
    val j04 = stage(rs, "J04b-ExactIdentifierJoin")
    assert(reason(j04, "oversize-exact-group") >= 1L)
    assert(scholar(j04, Counters.OversizeBlock) >= 1L)
    assertEquals(
      scholar(j04, Counters.Input),
      scholar(j04, Counters.Accepted),
      "a group refusal is not an input refusal"
    )
    assertEquals(rejects(j04).map(_.scope).distinct, Vector("field"))
  }

  private def onlyMentions(
      base: Path,
      stageName: String,
      reducer: Class[? <: org.apache.hadoop.mapreduce.Reducer[
        org.apache.hadoop.io.Text,
        org.apache.hadoop.io.Text,
        org.apache.hadoop.io.NullWritable,
        org.apache.hadoop.io.Text
      ]]
  ) =
    val first = j01(base, write(base, "in.xml", dblp(art("d/1", authors = Seq("A B", "C D")))))
    runner(base).run(
      JobSpec(
        stageName,
        "dblp",
        "dblp-snap",
        Seq(s"${first.outputUri}/${Outputs.Mentions}"),
        Nil,
        JobInputs.Text,
        classOf[WorkAndMentionsMapper],
        reducer
      )
    )

  test("M6 orphan mentions are rejected and balance the counters, in J05a and J07") {
    Seq(
      "J05a-BlockMembers" -> classOf[BlockMemberReducer],
      "J07-PublicationTeam" -> classOf[PublicationTeamReducer]
    ).foreach { (name, reducer) =>
      val r = onlyMentions(fresh(name), name, reducer)
      assertEquals(reason(r, "orphan-mention"), 2L, name)
      assertEquals(
        (scholar(r, Counters.Input), scholar(r, Counters.Accepted), scholar(r, Counters.Rejected)),
        (2L, 0L, 2L),
        name
      )
    }
  }

  test("M6 two records sharing a stable ID are counted, not paired") {
    val base = fresh("same-id-blocked")
    val xml = write(
      base,
      "in.xml",
      dblp(art("d/1", title = "Same Title.", extra = "<ee>https://doi.org/10.5555/same</ee>"))
    )
    val alex = write(
      base,
      "in.jsonl",
      """{"id":"W1","doi":"https://doi.org/10.5555/same","title":"Same Title","publication_year":2020}""" + "\n",
      UTF_8
    )
    val blocked = chain(base, Map("dblp" -> Seq(xml), "openalex" -> Seq(alex)))
    val j06a = stage(blocked, "J06a-CandidatePairs")
    assert(counter(j06a, Counters.Detail, "PAIR_WITH_SAME_RECORD_ID") >= 1L)
    assert(!lines(j06a, Outputs.KeyedPairs).exists(l => l.contains("\"entityKind\":\"work\"")))
  }

  test("M6 an oversize member with no fallback key is counted") {
    val base = fresh("no-fallback")
    def member(position: Int) =
      val ref = RecordRef(
        scholarchain.core.ids.StableIds
          .mentionId(
            scholarchain.core.ids.SourceKey.of(SourceType.Dblp, "d/1").toOption.get,
            position
          )
          .toOption
          .get
          .asRef,
        SourceType.Dblp,
        "d/1"
      )
      upickle.default.write(
        BlockMember(
          1,
          MatchEntityKind.Researcher,
          ref,
          Some("wei wang"),
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          Nil,
          Nil
        )
      )
    val file = write(base, "in/members/part-r-00000", member(0) + "\n" + member(1) + "\n", UTF_8)
    val r = runner(base, extra = Seq("--max-block-size", "1")).run(
      JobSpec(
        "J05b-BlockingKey",
        "dblp",
        "dblp-snap",
        Seq(LocalHadoop.uri(file.getParent)),
        Nil,
        JobInputs.Text,
        classOf[BlockingKeyMapper],
        classOf[BlockReducer]
      )
    )
    assertEquals(scholar(r, Counters.OversizeBlock), 1L)
    assertEquals(counter(r, Counters.Detail, "OVERSIZE_MEMBER_WITHOUT_FALLBACK_KEY"), 2L)
    assert(!r.outputs.contains(Outputs.FallbackInput))
  }

  // ---- Sidecar identity --------------------------------------------------------------------------

  private final case class Tamper(name: String, change: Path => Unit, message: String)

  private def sidecarOf(works: Path) = works.resolve(JobRunner.JobSidecar)

  /** The local file system checks a `.crc` beside each file, so a test past it removes the `.crc`. */
  private def overwrite(path: Path, bytes: Array[Byte]): Unit =
    Files.write(path, bytes)
    Files.deleteIfExists(path.resolveSibling(s".${path.getFileName}.crc"))

  private def rewrite(path: Path)(f: ujson.Value => Unit): Unit =
    val v = ujson.read(new String(Files.readAllBytes(path), UTF_8))
    f(v)
    overwrite(path, ujson.write(v).getBytes(UTF_8))

  private val tampers = Seq(
    Tamper("not JSON", p => overwrite(sidecarOf(p), "nope".getBytes(UTF_8)), "invalid sidecar"),
    Tamper(
      "fails its checksum",
      p => Files.write(sidecarOf(p), "nope".getBytes(UTF_8)),
      "invalid sidecar"
    ),
    Tamper(
      "fails its contract",
      p => rewrite(sidecarOf(p))(v => v("gitCommit") = "short"),
      "invalid sidecar"
    ),
    Tamper(
      "names another output",
      p => rewrite(sidecarOf(p))(v => v("outputUris") = ujson.Arr("file:///elsewhere")),
      "its sidecar names"
    ),
    Tamper(
      "a part file grew",
      p =>
        Files.write(
          p.resolve("part-r-00000"),
          "x\n".getBytes(UTF_8),
          StandardOpenOption.APPEND,
          StandardOpenOption.CREATE
        ),
      "which its sidecar does not state"
    ),
    Tamper(
      "a part file is gone",
      p =>
        val parts = Files.list(p).iterator
        while parts.hasNext do
          val f = parts.next()
          if f.getFileName.toString.startsWith("part-") then Files.delete(f)
      ,
      "which its sidecar does not state"
    )
  )

  tampers.foreach { t =>
    test(s"M6 minor 1 an upstream output is refused when its sidecar ${t.name}") {
      val base = fresh(s"tamper-${t.name.replace(' ', '-')}")
      val j = j01(base, write(base, "in.xml", dblp(art("d/1"))))
      t.change(Paths.get(java.net.URI.create(s"${j.outputUri}/${Outputs.Works}")))
      val failure = intercept[IllegalStateException] {
        runner(base).run(
          JobSpec(
            "J03-ExactIdentifierIndex",
            "dblp",
            "dblp-snap",
            Nil,
            Seq(JobInput(j, Outputs.Works)),
            JobInputs.Text,
            classOf[ExactIndexMapper],
            classOf[ExactIndexReducer]
          )
        )
      }
      assert(failure.getMessage.contains(t.message), failure.getMessage)
    }
  }

  test("minor 1 a sidecar of another run is refused") {
    val base = fresh("other-run")
    val a = j01(base, write(base, "a.xml", dblp(art("d/1"))))
    val b = j01(base, write(base, "b.xml", dblp(art("d/2"))))
    val aDir = Paths.get(java.net.URI.create(s"${a.outputUri}/${Outputs.Works}"))
    val bSidecar = new String(
      Files.readAllBytes(
        sidecarOf(Paths.get(java.net.URI.create(s"${b.outputUri}/${Outputs.Works}")))
      ),
      UTF_8
    )
    overwrite(sidecarOf(aDir), bSidecar.replace(b.outputUri, a.outputUri).getBytes(UTF_8))
    val failure = intercept[IllegalStateException] {
      runner(base).run(
        JobSpec(
          "J03-ExactIdentifierIndex",
          "dblp",
          "dblp-snap",
          Nil,
          Seq(JobInput(a, Outputs.Works)),
          JobInputs.Text,
          classOf[ExactIndexMapper],
          classOf[ExactIndexReducer]
        )
      )
    }
    assert(failure.getMessage.contains("is of run"), failure.getMessage)
  }

  // ---- Surfacing a task's failure ---------------------------------------------------------------

  test("a failed job says why, rather than `Hadoop says: NA`") {
    val base = fresh("failure-cause")
    val compressed = {
      val out = new java.io.ByteArrayOutputStream()
      val gz = new java.util.zip.GZIPOutputStream(out)
      gz.write(dblp((1 to 500).map(i => art(s"d/$i"))*).getBytes(ISO_8859_1))
      gz.close()
      out.toByteArray
    }
    val input = base.resolve("in.xml.gz")
    Files.write(input, compressed.take(compressed.length / 2))
    val failure = intercept[IllegalStateException](j01(base, input))
    assert(failure.getMessage.contains("EOFException"), failure.getMessage)
    assert(!failure.getMessage.contains(": NA"), failure.getMessage)
  }
