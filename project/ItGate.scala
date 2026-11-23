/** Build-level gates for the opt-in integration (It) configurations. Owner: build-engineer.
  *
  * Each gated project's It suites run only when its environment variable is exactly "1".
  * Otherwise sbt adds a `Tests.Filter` that rejects every suite name, so `sbt It/test` from
  * the root, or `sbt <project>/It/test`, discovers nothing to run and contacts no external
  * service. In-suite guards (munit `assume`) stay in place as a second layer.
  *
  * Forwarded system properties: a property named in a forwarding list is passed to the
  * forked It JVM as `-D<name>=<value>` only when it is set on the sbt JVM (for example
  * `sbt -Dscholarchain.it.vectorIndex=<name> storage/It/test`). Unset properties are not
  * passed. Values are copied verbatim; they carry configuration, never credentials.
  *
  * `selfTest` (sbt checkItGateSelfTest, part of `sbt check`) pins the predicate and the
  * forwarding with in-memory maps.
  */
object ItGate {

  /** Gate for storage/It (bounded AWS integration suite, storage-engineer). */
  val storageEnvVar: String = "SCHOLARCHAIN_STORAGE_IT"

  /** Gate for tests/It (cross-module AWS suites, test-engineer). */
  val testsEnvVar: String = "SCHOLARCHAIN_TESTS_AWS_IT"

  /** System properties read by storage It suites, forwarded only when set. */
  val storageForwardedProperties: Seq[String] =
    Seq("scholarchain.it.vectorIndex", "scholarchain.it.allowLiveIndexWrites")

  /** True only when `env` maps `envVar` to exactly "1". */
  def enabled(env: collection.Map[String, String], envVar: String): Boolean =
    env.get(envVar).contains("1")

  /** `-D<name>=<value>` for each name in `names` that is defined in `props`, in `names` order. */
  def forwardedProperties(
      props: collection.Map[String, String],
      names: Seq[String]
  ): Seq[String] =
    names.flatMap(n => props.get(n).map(v => s"-D$n=$v"))

  def selfTest(): Seq[String] = {
    val failures = Seq.newBuilder[String]
    def expect(label: String, actual: Any, wanted: Any): Unit =
      if (actual != wanted) failures += s"$label: expected $wanted, got $actual"

    Seq(storageEnvVar, testsEnvVar).foreach { v =>
      expect(s"$v absent", enabled(Map.empty, v), false)
      expect(s"$v=1", enabled(Map(v -> "1"), v), true)
      Seq("", "0", "true", "TRUE", "yes", " 1", "1 ", "01", "11").foreach { bad =>
        expect(s"$v='$bad'", enabled(Map(v -> bad), v), false)
      }
    }
    expect(
      "storage gate not opened by tests variable",
      enabled(Map(testsEnvVar -> "1"), storageEnvVar),
      false
    )
    expect(
      "tests gate not opened by storage variable",
      enabled(Map(storageEnvVar -> "1"), testsEnvVar),
      false
    )

    val names = storageForwardedProperties
    expect("no properties set", forwardedProperties(Map.empty, names), Seq.empty)
    expect(
      "unrelated property not forwarded",
      forwardedProperties(Map("scholarchain.it.other" -> "x"), names),
      Seq.empty
    )
    expect(
      "only set properties forwarded",
      forwardedProperties(Map("scholarchain.it.allowLiveIndexWrites" -> "true"), names),
      Seq("-Dscholarchain.it.allowLiveIndexWrites=true")
    )
    expect(
      "both forwarded in list order",
      forwardedProperties(
        Map(
          "scholarchain.it.allowLiveIndexWrites" -> "false",
          "scholarchain.it.vectorIndex" -> "idx-a"
        ),
        names
      ),
      Seq("-Dscholarchain.it.vectorIndex=idx-a", "-Dscholarchain.it.allowLiveIndexWrites=false")
    )
    failures.result()
  }
}
