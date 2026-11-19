package scholarchain.storage.aws

/** The STS class-path guard: its decision and message (pure), and that the class names it checks
  * are the ones this SDK version loads by reflection.
  */
class CredentialModulesSuite extends munit.FunSuite:
  import CredentialModules.*

  private val none: String => Boolean = _ => false
  private val all: String => Boolean = _ => true

  test("no profile and no web identity: STS is not required, whatever the class path") {
    assertEquals(checkSts(Map.empty, none), Right(()))
    assertEquals(checkSts(Map("AWS_PROFILE" -> "  "), none), Right(()))
    assertEquals(checkSts(Map("AWS_REGION" -> "us-east-2"), none), Right(()))
  }

  test("AWS_PROFILE set and STS missing: an actionable message naming the artifact and profile") {
    val m = checkSts(Map("AWS_PROFILE" -> "scholarchain-it"), none).swap.getOrElse("")
    assert(m.contains("software.amazon.awssdk:sts"), m)
    assert(m.contains("AWS_PROFILE=scholarchain-it"), m)
    assert(m.contains("role_arn"), m)
    assert(m.contains(StsProfileFactory), m)
  }

  test("web identity set and STS missing: refused; its value is never printed") {
    val m = checkSts(Map("AWS_ROLE_ARN" -> "arn:aws:iam::000000000000:role/x"), none).swap
      .getOrElse("")
    assert(m.contains("web identity"), m)
    assert(!m.contains("arn:aws:iam"), m)
    assert(checkSts(Map("AWS_WEB_IDENTITY_TOKEN_FILE" -> "/t"), none).isLeft)
  }

  test("STS present: accepted; one factory missing is still refused") {
    assertEquals(checkSts(Map("AWS_PROFILE" -> "p"), all), Right(()))
    val half = checkSts(Map("AWS_PROFILE" -> "p"), _ == StsProfileFactory)
    assert(half.left.exists(_.contains(StsWebIdentityFactory)), half.toString)
  }

  test("classPresent: loads by name without initialising; false for an absent class") {
    assert(classPresent("software.amazon.awssdk.services.s3vectors.S3VectorsClient"))
    assert(!classPresent("software.amazon.awssdk.services.sts.internal.NoSuchFactory"))
  }

  test("both STS factories are on the storage Test class path (awsSts % Runtime reaches Test)") {
    // Fails if build.sbt stops adding `Dependencies.awsSts % Runtime` to storage: no other
    // storage dependency brings STS, and Test extends Runtime.
    assert(classPresent(StsProfileFactory), StsProfileFactory)
    assert(classPresent(StsWebIdentityFactory), StsWebIdentityFactory)
  }

  test("the checked class names are the ones SDK 2.57.8 loads by reflection") {
    def constant(owner: String, field: String): String =
      val f = Class.forName(owner).getDeclaredField(field)
      f.setAccessible(true)
      f.get(null).asInstanceOf[String]
    assertEquals(
      constant(
        "software.amazon.awssdk.auth.credentials.internal.ProfileCredentialsUtils",
        "STS_PROFILE_CREDENTIALS_PROVIDER_FACTORY"
      ),
      StsProfileFactory
    )
    assertEquals(
      constant(
        "software.amazon.awssdk.auth.credentials.internal.WebIdentityCredentialsUtils",
        "STS_WEB_IDENTITY_CREDENTIALS_PROVIDER_FACTORY"
      ),
      StsWebIdentityFactory
    )
  }
