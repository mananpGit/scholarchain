package scholarchain.storage.loader

/** ProfileSourceMain argument parsing (pure: no file, no AWS): unknown, repeated and malformed
  * flags are refused, `--dry-run` is strict, and the default is a dry run.
  */
class ProfileSourceMainSuite extends munit.FunSuite:
  private val base = Seq(
    "--export-root",
    "/tmp/export",
    "--export-manifest",
    "/tmp/export-manifest.json",
    "--actual-export-uri",
    "s3://example-phase6-bucket/scholarchain/phase-06/stage-b/a01/round-4/export",
    "--dataset-id",
    "dblp",
    "--git-commit",
    "0123456789abcdef0123456789abcdef01234567",
    "--mode",
    "full"
  )

  test("the default is a dry run; only --dry-run false runs live") {
    assertEquals(ProfileSourceMain.parseArgs(base).map(_.dryRun), Right(true))
    assertEquals(
      ProfileSourceMain.parseArgs(base ++ Seq("--dry-run", "true")).map(_.dryRun),
      Right(true)
    )
    assertEquals(
      ProfileSourceMain.parseArgs(base ++ Seq("--dry-run", "false")).map(_.dryRun),
      Right(false)
    )
  }

  test("--dry-run accepts exactly true or false") {
    Seq("True", "FALSE", "yes", "1", "").foreach { v =>
      val r = ProfileSourceMain.parseArgs(base ++ Seq("--dry-run", v))
      assert(r.left.exists(_.contains("--dry-run must be true or false")), s"$v: $r")
    }
  }

  test("unknown flags, typos and repeated flags are refused") {
    assert(
      ProfileSourceMain
        .parseArgs(base ++ Seq("--colour", "red"))
        .left
        .exists(_.contains("unknown flag"))
    )
    assert(
      ProfileSourceMain
        .parseArgs(base ++ Seq("--dryrun", "false"))
        .left
        .exists(_.contains("--dryrun"))
    )
    assert(
      ProfileSourceMain
        .parseArgs(base ++ Seq("--top-k", "5", "--top-k", "6"))
        .left
        .exists(_.contains("repeated"))
    )
    assert(
      ProfileSourceMain
        .parseArgs(base ++ Seq("dry-run", "false"))
        .left
        .exists(_.contains("expected a --flag"))
    )
    assert(ProfileSourceMain.parseArgs(base :+ "--dry-run").isLeft)
  }

  test("a complete, valid command line parses to its values") {
    val a = ProfileSourceMain
      .parseArgs(
        base.updated(base.indexOf("full"), "subset") ++
          Seq(
            "--subset-dir",
            "/tmp/prep",
            "--top-k",
            "5",
            "--windows",
            "2016-2020",
            "--dry-run",
            "false"
          )
      )
      .toOption
      .get
    assertEquals(a.mode, "subset")
    assertEquals(a.topK, 5)
    assertEquals(a.windows.map(w => (w.startYear, w.endYear)), Seq((2016, 2020)))
    assert(!a.dryRun)
    assert(ProfileSourceMain.parseArgs(base.updated(base.indexOf("full"), "subset")).isLeft)
  }
