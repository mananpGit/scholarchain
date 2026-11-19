package scholarchain.storage.aws

import scala.util.Try

/** Early, clear failure when the SDK default credential chain will need the `sts` module and it is
  * not on the class path.
  *
  * The SDK loads STS by reflection only when a credential source assumes a role. In SDK 2.57.8,
  * `ProfileCredentialsUtils.STS_PROFILE_CREDENTIALS_PROVIDER_FACTORY` (a `role_arn` profile, with
  * `source_profile` or `credential_source`) and
  * `WebIdentityCredentialsUtils.STS_WEB_IDENTITY_CREDENTIALS_PROVIDER_FACTORY` (web identity) name
  * the two classes below (read by reflection in `CredentialModulesSuite`). Without them the first
  * request fails deep inside the SDK ("To use assumed roles in the '<profile>' profile, the 'sts'
  * service module must be on the class path").
  *
  * STS is a runtime-only dependency of storage (the build keeps it off the compile class path), so
  * this checks for it by class name and never references an STS type.
  *
  * The decision reads only the presence of `AWS_PROFILE`, `AWS_WEB_IDENTITY_TOKEN_FILE` and
  * `AWS_ROLE_ARN`. It never reads the AWS config or credentials files, so a set `AWS_PROFILE` is
  * treated as possibly assuming a role: the guard may ask for STS for an SSO or static-key profile
  * that would not use it, which costs one jar and never a wrong answer.
  *
  * Known false negative: a `role_arn` in the `[default]` profile with `AWS_PROFILE` unset is not
  * caught early, because the guard does not read the config file. The SDK then fails on the first
  * request with its own "the 'sts' service module must be on the class path" error. The load still
  * fails (it never skips or proceeds without credentials); only the message comes later.
  */
object CredentialModules:
  val StsArtifact: String = "software.amazon.awssdk:sts"

  val StsProfileFactory: String =
    "software.amazon.awssdk.services.sts.internal.StsProfileCredentialsProviderFactory"

  val StsWebIdentityFactory: String =
    "software.amazon.awssdk.services.sts.internal.StsWebIdentityCredentialsProviderFactory"

  /** Why the default chain may assume a role in this environment, or `None`. */
  def stsNeededBecause(env: Map[String, String]): Option[String] =
    def set(k: String) = env.get(k).exists(_.trim.nonEmpty)
    if set("AWS_WEB_IDENTITY_TOKEN_FILE") || set("AWS_ROLE_ARN") then
      Some("web identity is configured (AWS_WEB_IDENTITY_TOKEN_FILE or AWS_ROLE_ARN is set)")
    else
      env
        .get("AWS_PROFILE")
        .map(_.trim)
        .filter(_.nonEmpty)
        .map(p =>
          s"AWS_PROFILE=$p is set, and a profile with role_arn (source_profile or credential_source) assumes its role through STS"
        )

  /** `Left` with an actionable message when STS may be needed and a factory class is missing. */
  def checkSts(env: Map[String, String], classPresent: String => Boolean): Either[String, Unit] =
    stsNeededBecause(env) match
      case None => Right(())
      case Some(why) =>
        val missing = Seq(StsProfileFactory, StsWebIdentityFactory).filterNot(classPresent)
        if missing.isEmpty then Right(())
        else
          Left(
            s"The AWS SDK '$StsArtifact' module is not on the class path, but $why. " +
              s"Missing: ${missing.mkString(", ")}. Add $StsArtifact (same version as the other " +
              "AWS SDK modules) to this class path (build-engineer owns build.sbt), or use a " +
              "credential source that does not assume a role."
          )

  /** Whether a class can be loaded, without initialising it. */
  def classPresent(name: String): Boolean =
    Try(Class.forName(name, false, getClass.getClassLoader)).isSuccess
