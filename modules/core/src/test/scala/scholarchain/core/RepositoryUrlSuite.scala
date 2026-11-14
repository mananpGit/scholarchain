package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** `Normalization.repositoryUrl` and `Normalization.urlIdentifier`: repository and landing-page
  * URLs, and DOI and arXiv URLs mapped to their own identifier types.
  */
class RepositoryUrlSuite extends munit.FunSuite:

  private def repo(raw: String) = Normalization.repositoryUrl(raw)

  // URLs with a port are built from parts: the build's version-ledger lint reads a literal
  // "scheme://host:port..." as an ivy coordinate (org:name:version).
  private def http(rest: String) = "http" + "://" + rest
  private def https(rest: String) = "https" + "://" + rest

  test("repository URLs: scheme, host, www, default ports, fragment, trailing slash") {
    val expected = "https://example.org/repo/item"
    Seq(
      "https://example.org/repo/item",
      "http://example.org/repo/item",
      "HTTPS://Example.ORG/repo/item",
      "https://www.example.org/repo/item",
      "https://WWW.example.org/repo/item/",
      https("example.org:443/repo/item"),
      http("example.org:80/repo/item"),
      http("example.org:443/repo/item"),
      https("example.org:/repo/item"),
      "https://example.org/repo/item#section-2",
      "https://example.org/repo/item//",
      "  https://example.org./repo/item  "
    ).foreach(raw => assertEquals(repo(raw), Right(expected), raw))
  }

  test("repository URLs: path and query case and order are kept, other ports are kept") {
    assertEquals(repo("https://example.org/Repo/Item"), Right("https://example.org/Repo/Item"))
    assertEquals(repo("https://example.org/a?b=2&a=1"), Right("https://example.org/a?b=2&a=1"))
    assertEquals(repo(https("example.org:8080/a")), Right(https("example.org:8080/a")))
    assertEquals(repo(http("example.org:08080/a")), Right(https("example.org:8080/a")))
    assertEquals(repo("https://example.org/"), Right("https://example.org"))
    assertEquals(repo("https://example.org/a?"), Right("https://example.org/a"))
    assertNotEquals(repo("https://example.org/a"), repo("https://example.org/A"))
  }

  test("repository URLs: percent escapes are normalised (RFC 3986 6.2.2)") {
    assertEquals(
      repo("https://example.org/%7euser/a%2fb"),
      Right("https://example.org/~user/a%2Fb")
    )
    assertEquals(repo("https://example.org/a?q=%41%3d"), Right("https://example.org/a?q=A%3D"))
    assert(repo("https://example.org/a%2").isLeft)
    assert(repo("https://example.org/a%zz").isLeft)
  }

  test("repository URLs: a www label is dropped only when a dotted host remains") {
    assertEquals(repo("https://www.www.example.org/a"), Right("https://example.org/a"))
    assertEquals(repo("https://www.org/a"), Right("https://www.org/a"))
  }

  test("repository URLs from the data: DBLP ee and OpenAlex landing pages") {
    assertEquals(
      repo("http://ieeexplore.ieee.org/document/8000000/"),
      Right("https://ieeexplore.ieee.org/document/8000000")
    )
    assertEquals(
      repo("https://dl.acm.org/doi/10.1145/3292500.3330701"),
      Right("https://dl.acm.org/doi/10.1145/3292500.3330701")
    )
    assertEquals(
      repo("https://www.semanticscholar.org/paper/abc"),
      Right("https://semanticscholar.org/paper/abc")
    )
  }

  test("repository URLs are idempotent") {
    Seq(
      "HTTP" + "://WWW.Example.org:80/Repo/?x=%7e#f",
      https("example.org:8443/a/b/"),
      "https://ex-ample.co.uk/%c3%a9",
      "https://bücher.example/ä"
    ).foreach { raw =>
      val once = repo(raw).getOrElse(fail(s"$raw did not normalise"))
      assertEquals(repo(once), Right(once), raw)
    }
  }

  test("non-URLs and unsupported URLs are refused") {
    Seq(
      "",
      "   ",
      "example.org/a",
      "10.1145/3292500",
      "doi:10.1145/3292500",
      "ftp://example.org/a",
      "mailto:someone@example.org",
      "https://",
      "https://localhost/a",
      "https://user:pw@example.org/a",
      https("example.org:99999/a"),
      https("example.org:0/a"),
      https("example.org:http/a"),
      "https://exa mple.org/a",
      "https://example.org/a b",
      "https://example.org/a\u0000",
      "https://example.org/a​",
      "https://[::1]/a",
      "https://example.org/" + "a" * 2048
    ).foreach(raw => assert(repo(raw).isLeft, raw))
    assert(repo(null).isLeft)
    assert(Normalization.urlIdentifier(null).isLeft)
  }

  test("a DOI URL is a DOI identifier, never a repository URL") {
    Seq(
      "https://doi.org/10.1145/3292500.3330701",
      "http://dx.doi.org/10.1145/3292500.3330701",
      "https://www.doi.org/10.1145/3292500.3330701",
      "HTTPS://DOI.ORG/10.1145/3292500.3330701/",
      "https://doi.org/10.1145/3292500.3330701#abstract"
    ).foreach { raw =>
      assertEquals(
        Normalization.urlIdentifier(raw),
        Right(UrlIdentifier(IdentifierType.Doi, "10.1145/3292500.3330701")),
        raw
      )
      assert(repo(raw).isLeft, raw)
    }
  }

  test("a DOI URL is percent-decoded and then goes through the DOI rule") {
    assertEquals(
      Normalization.urlIdentifier("https://doi.org/10.1002/(SICI)1097%3C693::AID%3E3.0.CO;2-0"),
      Right(UrlIdentifier(IdentifierType.Doi, "10.1002/(sici)1097<693::aid>3.0.co;2-0"))
    )
    assertEquals(
      Normalization
        .urlIdentifier("https://doi.org/10.1002/(SICI)1097%3C693::AID%3E3.0.CO;2-0")
        .map(_.value),
      Normalization.doi("10.1002/(SICI)1097<693::AID>3.0.CO;2-0")
    )
  }

  test("a doi.org URL with a malformed DOI is refused, not kept as a repository URL") {
    Seq("https://doi.org/", "https://doi.org/abc", "https://doi.org/10.1/x", "https://doi.org/%ff")
      .foreach(raw => assert(Normalization.urlIdentifier(raw).isLeft, raw))
  }

  test("an arXiv abs or pdf URL is an arXiv identifier without its version") {
    Seq(
      "https://arxiv.org/abs/2101.00001",
      "http://arxiv.org/abs/2101.00001v3",
      "https://www.arxiv.org/abs/2101.00001v2/",
      "https://arxiv.org/pdf/2101.00001v2",
      "https://arxiv.org/pdf/2101.00001v2.pdf",
      "https://export.arxiv.org/abs/2101.00001",
      "https://arxiv.org/abs/2101.00001#comments"
    ).foreach { raw =>
      assertEquals(
        Normalization.urlIdentifier(raw),
        Right(UrlIdentifier(IdentifierType.Arxiv, "2101.00001")),
        raw
      )
      assert(repo(raw).isLeft, raw)
    }
    assertEquals(
      Normalization.urlIdentifier("https://arxiv.org/abs/hep-th/9901001v1"),
      Right(UrlIdentifier(IdentifierType.Arxiv, "hep-th/9901001"))
    )
    assert(Normalization.urlIdentifier("https://arxiv.org/abs/not-an-id").isLeft)
  }

  test("other arxiv.org pages are repository URLs") {
    assertEquals(
      Normalization.urlIdentifier("https://arxiv.org/list/cs.LG/recent"),
      Right(UrlIdentifier(IdentifierType.RepositoryUrl, "https://arxiv.org/list/cs.LG/recent"))
    )
  }

  test("urlIdentifier returns a repository URL for any other http(s) URL") {
    assertEquals(
      Normalization.urlIdentifier("http://www.Example.org/a/"),
      Right(UrlIdentifier(IdentifierType.RepositoryUrl, "https://example.org/a"))
    )
  }

  test("repository-url is a work identifier and rides the exact-identifier index") {
    assertEquals(IdentifierType.RepositoryUrl.entityKinds, Set(MatchEntityKind.Work))
    assertEquals(IdentifierType.fromWire("repository-url"), Right(IdentifierType.RepositoryUrl))
    val entry = ExactIdentifierEntry.create(
      MatchEntityKind.Work,
      IdentifierType.RepositoryUrl,
      "http://www.example.org/repo/1/",
      Fixtures.dblpWorkRef,
      Fixtures.candidateProvenance
    )
    assertEquals(entry.map(_.identifierValue), Right("https://example.org/repo/1"))
    assert(
      ExactIdentifierEntry
        .create(
          MatchEntityKind.Work,
          IdentifierType.RepositoryUrl,
          "https://doi.org/10.5555/x",
          Fixtures.dblpWorkRef,
          Fixtures.candidateProvenance
        )
        .isLeft
    )
  }
