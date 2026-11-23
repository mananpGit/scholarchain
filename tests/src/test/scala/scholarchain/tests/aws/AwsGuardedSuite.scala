package scholarchain.tests.aws

import munit.FunSuite

/** The shared AWS gate for the `tests` project (test-engineer). Every suite in `tests/` that can
  * touch AWS (any suite under `tests/src/it/scala`, or any suite that builds an AWS SDK client or
  * a storage runtime adapter) must extend [[AwsGuardedSuite]]. `AwsGateSourceSuite` (Test scope,
  * run by `sbt check`) fails if an It suite does not.
  *
  * The gate is the environment variable `SCHOLARCHAIN_TESTS_AWS_IT`; only the exact value `1`
  * enables it. When it is not `1`, a test transform replaces every test body with a skip
  * (munit `assume`) before the body runs, so no configuration is read and no client is built,
  * whether the suite is started by `sbt It/test` from the root, `sbt tests/It/test`, or an IDE.
  * The guard applies to tests registered by the suite; it does not stop work done in a
  * constructor or `beforeAll`, so guarded suites keep all AWS work inside test bodies or lazy
  * values first touched by a test body.
  */
object AwsGate:
  val EnvVar: String = "SCHOLARCHAIN_TESTS_AWS_IT"

  /** True only when `env` holds exactly `SCHOLARCHAIN_TESTS_AWS_IT=1`. */
  def enabled(env: collection.Map[String, String]): Boolean = env.get(EnvVar).contains("1")

  def skipMessage: String = s"$EnvVar is not 1; AWS-touching tests skipped"

trait AwsGuardedSuite extends FunSuite:
  /** The environment the gate reads. Overridden only by the guard's own tests. */
  protected def awsGateEnv: collection.Map[String, String] = sys.env

  final def awsEnabled: Boolean = AwsGate.enabled(awsGateEnv)

  /** Runs before every test body: skips the test unless the gate is open. */
  private val awsGateTransform: TestTransform =
    new TestTransform(
      "aws-gate",
      t =>
        t.withBody(() =>
          assume(awsEnabled, AwsGate.skipMessage)
          t.body()
        )
    )

  override def munitTestTransforms: List[TestTransform] =
    awsGateTransform :: super.munitTestTransforms
