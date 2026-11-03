package scholarchain.tests.hadoop

import scholarchain.core.ids.Normalization
import scholarchain.core.model.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.pipeline.{JobResult, PipelineConfig}

import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}

/** Regressions for the defects the Phase 4 adversarial pass found. Each test states the correct
  * behaviour for one input that broke the pipeline before it was fixed. D22 and D30 are unused.
  */
class HadoopDefectRegressionSuite extends AdversarialSuite:
  private def keysKept(r: JobResult): Set[String] = Out.works(r).map(_.sourceWorkKey).toSet

  private def job(name: String, xml: String): JobResult =
    val base = fresh(name)
    j01(base, write(base, "in.xml", xml))

  private def jsonl(name: String, lines: String*): java.nio.file.Path =
    write(fresh(name), "in.jsonl", lines.mkString("\n") + "\n", UTF_8)

  // ---- Scanner: what a record's content or the space between records can do --------------------

  test("D01 CDATA holding the record's close tag does not end the record") {
    val r = job(
      "d01",
      dblp(
        """<article key="d/1"><title><![CDATA[About </article> tags]]></title><year>2020</year></article>""",
        art("d/2")
      )
    )
    assertEquals(Out.rejects(r).map(_.reason), Vector.empty)
    assertEquals(
      Out.works(r).find(_.sourceWorkKey == "d/1").map(_.title),
      Some("About </article> tags")
    )
  }

  test("D02 a whole record inside CDATA is text, never a second record") {
    val r = job(
      "d02",
      dblp(
        """<article key="d/1"><title><![CDATA[</article><article key="ghost"><title>Ghost</title><year>2000</year></article>]]></title><year>2020</year></article>"""
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 1L)
    assertEquals(keysKept(r), Set("d/1"))
  }

  test("D03 CDATA text is not scanned for entity references") {
    val r = job(
      "d03",
      dblp(
        art("d/1", title = "<![CDATA[AT&T; R&D; caf&eacute;]]>")
      )
    )
    assertEquals(Out.rejects(r).map(_.reason), Vector.empty)
    assertEquals(Out.works(r).map(_.title), Vector("AT&T; R&D; caf&eacute;"))
  }

  test(
    "D04 a comment inside a record holding the close tag or an entity does not break the record"
  ) {
    val r = job(
      "d04",
      dblp(
        """<article key="d/1"><!-- old </article> markup --><title>One.</title><year>2020</year></article>""",
        """<article key="d/2"><!-- &undefined; --><title>Two.</title><year>2020</year></article>"""
      )
    )
    assertEquals(Out.rejects(r).map(_.reason), Vector.empty)
    assertEquals(keysKept(r), Set("d/1", "d/2"))
  }

  test("D05 CDATA with an apostrophe between records does not swallow the records after it") {
    val r = job(
      "d05",
      dblp(art("d/1"), "<![CDATA[ don't ]]>", art("d/2"), art("d/3"))
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L)
    assertEquals(keysKept(r), Set("d/1", "d/2", "d/3"))
  }

  test("D06 a processing instruction holding a record shape is not a record") {
    val r = job(
      "d06",
      dblp(
        art("d/1"),
        """<?note <article key="ghost"><title>Ghost</title><year>2000</year></article> ?>""",
        art("d/2")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(keysKept(r), Set("d/1", "d/2"))
  }

  test("D07 a record with no close tag does not swallow the record after it") {
    val r = job(
      "d07",
      dblp(
        """<article key="d/open"><title>Never closed.</title><year>2020</year>""",
        art("d/next"),
        art("d/last")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L, "three records were opened")
    assertEquals(keysKept(r), Set("d/next", "d/last"))
    assertEquals(Out.rejects(r).size, 1)
  }

  test("D08 an unbalanced quote in an open tag costs that record only") {
    val r = job(
      "d08",
      dblp(
        """<article key="d/bad><title>Quote.</title><year>2020</year></article>""",
        art("d/next"),
        art("d/last")
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L)
    assertEquals(keysKept(r), Set("d/next", "d/last"))
  }

  test("D09 an unknown top-level record type is rejected, not silently skipped") {
    val r = job(
      "d09",
      dblp(
        art("d/1"),
        """<software key="d/soft"><title>Tool.</title><year>2020</year></software>""",
        """<ARTICLE key="d/upper"><title>Caps.</title><year>2020</year></ARTICLE>"""
      )
    )
    assertEquals(Out.scholar(r, Counters.Input), 3L, "three top-level records")
    assertEquals(Out.reasonCount(r, "unsupported-record-type"), 2L)
  }

  // ---- Split dependence: the same bytes must give the same records at any split -----------------

  test("D10 a comment holding a record shape gives the same records at every split point") {
    val base = fresh("d10")
    val input = write(
      base,
      "in.xml",
      dblp(
        art("d/1"),
        """<!-- <article key="ghost"><title>G</title><year>2000</year></article> -->""",
        art("d/2")
      )
    )
    assertEverySplitPointKeepsRecords(input)
  }

  test("D11 CDATA holding a record shape gives the same records at every split point") {
    val base = fresh("d11")
    val input = write(
      base,
      "in.xml",
      dblp(
        """<article key="d/1"><title><![CDATA[<book key="ghost"><title>G</title><year>2000</year></book>]]></title><year>2020</year></article>""",
        art("d/2")
      )
    )
    assertEverySplitPointKeepsRecords(input)
  }

  test("D12 a nested record-type tag in a title gives the same records at every split point") {
    val base = fresh("d12")
    val input = write(
      base,
      "in.xml",
      dblp(
        """<article key="d/1"><title>The <book>Great</book> Gatsby.</title><year>2020</year></article>""",
        art("d/2")
      )
    )
    assertEverySplitPointKeepsRecords(input)
  }

  test("D13 a record with no close tag gives the same records at every split point") {
    val base = fresh("d13")
    val input = write(
      base,
      "in.xml",
      dblp("""<article key="d/open"><title>Never closed.</title>""", art("d/next"))
    )
    assertEverySplitPointKeepsRecords(input)
  }

  // ---- Entities ----------------------------------------------------------------------------------

  test("D14 an entity declared only inside a prolog comment is undefined") {
    val r = job(
      "d14",
      """<!DOCTYPE dblp [ <!-- <!ENTITY hidden "Injected"> --> ]><dblp>""" +
        """<article key="d/1"><title>&hidden;</title><year>2020</year></article></dblp>"""
    )
    assertEquals(Out.rejects(r).map(_.reason), Vector("undefined-entity"))
    assertEquals(keysKept(r), Set.empty[String])
  }

  test("D15 an entity value cannot inject an attribute that wins the duplicate choice") {
    val r = job(
      "d15",
      """<!DOCTYPE dblp [ <!ENTITY inj '" mdate="9999-12-31'> ]><dblp>""" +
        """<article mdate="2020-01-01" key="k"><title>Legit.</title><year>2020</year></article>""" +
        """<article key="k&inj;"><title>Injected.</title><year>2020</year></article></dblp>"""
    )
    assert(
      Out.works(r).exists(w => w.sourceWorkKey == "k" && w.title == "Legit."),
      Out.works(r).map(w => w.sourceWorkKey -> w.title).toString
    )
  }

  test("D16 entity expansion cannot exceed the record size limit") {
    val base = fresh("d16")
    val c = conf(base)
    c.setInt(ConfKeys.MaxRecordBytes, 4096)
    val big = "x" * (100 * 1024)
    val refs = "&big;" * 200
    val input = write(
      base,
      "in.xml",
      s"""<!DOCTYPE dblp [ <!ENTITY big "$big"> ]><dblp>""" +
        s"""<article key="d/1"><title>$refs</title><year>2020</year></article></dblp>"""
    )
    val r = j01(base, input, configuration = Some(c))
    assertEquals(Out.reasonCount(r, "record-too-large"), 1L)
    assertEquals(keysKept(r), Set.empty[String], "a 20 MB title came from a 1 KB record")
  }

  // ---- Encoding --------------------------------------------------------------------------------

  test("D17 a declared UTF-8 document under the default option is not read as Latin-1") {
    val base = fresh("d17")
    val input = write(
      base,
      "in.xml",
      """<?xml version="1.0" encoding="UTF-8"?><dblp>""" +
        art("d/1", title = "José.", authors = Seq("José Lee")) + "</dblp>",
      UTF_8
    )
    val r = j01(base, input)
    assertEquals(Out.works(r).map(_.title), Vector("José."))
  }

  test("D18 a too-large reject states the checksum of its whole raw record") {
    val base = fresh("d18")
    val c = conf(base)
    c.setInt(ConfKeys.MaxRecordBytes, 100)
    val input = write(
      base,
      "in.xml",
      dblp(art("d/big1", title = "x" * 500), art("d/big2", title = "y" * 500))
    )
    val r = j01(base, input, configuration = Some(c))
    val hashes = Out.rejects(r).map(_.rawSha256)
    assertEquals(hashes.size, 2)
    assert(!hashes.contains("sha256:" + Digests.sha256Hex("")), "the checksum of nothing")
    assertEquals(hashes.distinct.size, 2, "two different records have two checksums")
  }

  // ---- Poison records: one bad line must never stop a job -----------------------------------------

  test("D19 a NUL in an OpenCitations OCI rejects the row and does not fail the job") {
    val base = fresh("d19")
    val input = write(
      base,
      "in.jsonl",
      """{"oci":"a\u0000b","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}""" + "\n" +
        """{"oci":"ok","citing":"doi:10.1000/a","cited":"doi:10.1000/b"}""" + "\n",
      UTF_8
    )
    val r = j02(base, "opencitations", input)
    assertEquals(Out.scholar(r, Counters.Input), 2L)
    assertEquals(Out.scholar(r, Counters.Accepted), 1L)
    assertEquals(Out.scholar(r, Counters.Rejected), 1L)
  }

  test("D20 a NUL in an OpenAlex DOI does not fail the chain") {
    val base = fresh("d20")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"T","publication_year":2020,"doi":"10.1000/a\u0000b"}""" + "\n" +
        """{"id":"W2","title":"T","publication_year":2020}""" + "\n",
      UTF_8
    )
    val c = chain(base, Map("openalex" -> Seq(input)))
    assertInvariants(c.results)
    assert(Out.works(c("J02-SourceNormalize")).exists(_.sourceWorkKey == "W2"))
  }

  test("D21 a NUL in an OpenCitations DOI does not fail the chain") {
    val base = fresh("d21")
    val input = write(
      base,
      "in.jsonl",
      """{"oci":"o","citing":"doi:10.1000/a\u0000b omid:br/1","cited":"doi:10.1000/b"}""" + "\n",
      UTF_8
    )
    val c = chain(base, Map("opencitations" -> Seq(input)))
    assertInvariants(c.results)
  }

  test("D23 a dataset whose every record is rejected finishes the chain") {
    val base = fresh("d23")
    val input = write(base, "in.xml", dblp("""<article key="x"><title>Wrong</titel></article>"""))
    val c = chain(base, Map("dblp" -> Seq(input)))
    assertEquals(Out.scholar(c("J01-DblpExtract"), Counters.Rejected), 1L)
    assert(c.find("J09-GraphCandidateExport").nonEmpty)
  }

  test("D24 an empty dblp input finishes the chain") {
    val base = fresh("d24")
    val c = chain(base, Map("dblp" -> Seq(write(base, "in.xml", ""))))
    assertEquals(Out.scholar(c("J01-DblpExtract"), Counters.Input), 0L)
  }

  test("D25 an input path with a space is refused before any job starts") {
    val base = fresh("d25")
    val input = write(base, "has space.xml", dblp(art("d/1")))
    val parsed = PipelineConfig.parse(
      Seq(
        "--output-root",
        "file:///x",
        "--manifest",
        "file:///x",
        "--git-commit",
        "a" * 40,
        "--git-dirty",
        "true",
        "--input",
        s"dblp=file://$input"
      )
    )
    assert(parsed.left.exists(_.contains("space")), parsed.toString)
  }

  // ---- Determinism across parameters -------------------------------------------------------------

  /** Eight groups of three equal-mdate versions, so a chance agreement has odds of 3^-8 per pair. */
  private lazy val tiedInput =
    write(
      fresh("d26-input"),
      "in.xml",
      dblp((1 to 8).flatMap { g =>
        Seq("Alpha", "Beta", "Gamma").map(v =>
          art(s"tie/$g", title = s"$v $g.", mdate = "2020-01-01", authors = Seq(s"$v Author$g"))
        )
      }*)
    )

  test("D26 the equal-mdate winner does not depend on the reducer count") {
    def winners(n: Int) =
      val r = j01(fresh(s"d26-$n"), tiedInput, extra = Seq("--reducers", n.toString))
      Out.works(r).map(w => w.sourceWorkKey -> w.title).toMap
    assertEquals(winners(1), winners(4))
  }

  test("D27 the equal-mdate winner does not depend on the git commit") {
    def winners(commit: String) =
      val r = j01(fresh(s"d27-${commit.take(1)}"), tiedInput, extra = Seq("--git-commit", commit))
      Out.works(r).map(w => w.sourceWorkKey -> w.title).toMap
    assertEquals(winners("a" * 40), winners("b" * 40))
  }

  test("D28 the winner among differing institution names does not depend on the reducer count") {
    val lines = (1 to 8).map { i =>
      val ror = f"03yrm5c$i%02d"
      def authorship(name: String) =
        s"""{"author":{"display_name":"A B"},"institutions":[{"ror":"https://ror.org/$ror","display_name":"$name $i"}]}"""
      s"""{"id":"W${i}1","title":"T","publication_year":2020,"authorships":[${authorship(
          "Alpha"
        )}]}""" + "\n" +
        s"""{"id":"W${i}2","title":"T","publication_year":2020,"authorships":[${authorship(
            "Beta"
          )}]}"""
    }
    val input = jsonl("d28-input", lines*)
    def names(n: Int) =
      val c = chain(
        fresh(s"d28-$n"),
        Map("openalex" -> Seq(input)),
        extra = Seq("--reducers", n.toString)
      )
      Out
        .decoded[Institution](c("J09-GraphCandidateExport"), "institution")
        .map(i => i.sourceInstitutionKey -> i.name)
        .toMap
    assertEquals(names(1), names(4))
  }

  // ---- Fidelity --------------------------------------------------------------------------------

  test("D29 a fallback title prefix does not cut a surrogate pair, or corrupt the key") {
    val base = fresh("d29")
    val lines = (0 until 4).map { i =>
      s"""{"id":"W$i","title":"abcdefg𠮷 tail","publication_year":2020}"""
    }
    val input = write(base, "in.jsonl", lines.mkString("\n") + "\n", UTF_8)
    val c = chain(base, Map("openalex" -> Seq(input)), extra = Seq("--max-block-size", "2"))
    assertInvariants(c.results)
    val keys = Out
      .decoded[BlockingKeyRecord](c("J05c-BlockingKeyFallback"), Outputs.BlockKeys)
      .map(_.key.keyValue)
      .filter(_.contains("title="))
    assert(keys.nonEmpty)
    keys.foreach { k =>
      assert(!k.contains("?"), s"lone surrogate replaced: $k")
      assert(
        !k.exists(_.isSurrogate) || k.codePoints.toArray.forall(cp =>
          cp > 0xffff || !Character.isSurrogate(cp.toChar)
        ),
        k
      )
    }
  }

  test("D31 a lone surrogate in JSON text is rejected, or kept, and never silently replaced") {
    val base = fresh("d31")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"Lone \ud83d here","publication_year":2020}""" + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assert(
      Out.works(r).forall(w => !w.title.contains("?")),
      s"the title became ${Out.works(r).map(_.title)}"
    )
  }

  test("D32 a zero-width character inside a name does not split it") {
    assertEquals(Normalization.personName("An​n Lee"), Right("ann lee"))
    assertEquals(Normalization.personName("Ann‍ Lee"), Right("ann lee"))
    assertEquals(Normalization.title("Deep​ learn​ing"), Right("deep learning"))
  }

  test("D33 a zero-width joiner does not merge a name into another person's block") {
    assertEquals(
      Normalization.personName("Wei​Wang").toOption.map(_.contains(' ')),
      Some(false)
    )
  }

  test("D34 a superseded record leaves no venue behind") {
    val r = job(
      "d34",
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
          extra = "<booktitle>Withdrawn Venue</booktitle>"
        )
      )
    )
    assertEquals(Out.decoded[Venue](r, Outputs.Venues).map(_.name), Vector("Current Venue"))
  }

  test(
    "D35 a team over the expansion limit is counted even when the limit is below the threshold"
  ) {
    val base = fresh("d35")
    val input = write(
      base,
      "in.xml",
      dblp(art("d/5", authors = (1 to 5).map(i => s"A$i B$i")))
    )
    val c = chain(
      base,
      Map("dblp" -> Seq(input)),
      extra = Seq("--oversize-team-threshold", "10", "--team-expansion-limit", "3")
    )
    val j08 = c("J08-CoauthorPairExpansion")
    assertEquals(Out.reasonCount(j08, "oversize-team-not-expanded"), 1L)
    assertEquals(
      Out.scholar(j08, Counters.OversizeAuthorTeam),
      1L,
      "README: over the limit: counted"
    )
  }

  test("D36 a fractional publication year is refused rather than truncated") {
    val base = fresh("d36")
    val input = write(
      base,
      "in.jsonl",
      """{"id":"W1","title":"T","publication_year":2020.9}""" + "\n",
      UTF_8
    )
    val r = j02(base, "openalex", input)
    assertEquals(Out.works(r).flatMap(_.year), Vector.empty[Int], "2020.9 is not a year")
    assertEquals(Out.rejects(r).map(_.reason), Vector("year-out-of-range"))
  }

  /** The name loses its source key, and keeps its slot and the work. */
  private def assertNameKeepsItsSlot(r: JobResult, rawName: String): Unit =
    assertEquals(keysKept(r), Set("d/1"))
    val mentions = Out.mentions(r).sortBy(_.position)
    assertEquals(mentions.map(_.position), Vector(0, 1))
    assertEquals(mentions.map(_.rawName), Vector(rawName, "Fine Name"))
    assertEquals(mentions.map(_.sourceAuthorKey), Vector(None, Some("Fine Name")))

  test("D37 an author name with a C1 control character costs a field and not the whole work") {
    val r = job("d37", dblp(art("d/1", authors = Seq("A&#x85;B", "Fine Name"))))
    assertNameKeepsItsSlot(r, "A\u0085B")
  }

  test("D38 one author name over 1024 characters costs a field and not the whole work") {
    val r = job("d38", dblp(art("d/1", authors = Seq("x" * 1100, "Fine Name"))))
    assertNameKeepsItsSlot(r, "x" * 1100)
  }
