package scholarchain.storage.dockertest

import org.testcontainers.DockerClientFactory

/** The two guards every DynamoDB Local suite applies before touching Docker:
  *   1. a Docker daemon is reachable (a stopped daemon is a skip, not a failure);
  *   2. the DynamoDB Local image is pinned and passed by the build as the system property
  *      `scholarchain.storage.dynamodbLocalImage` (no image string is hardcoded here).
  */
trait DynamoDbLocalGuards:
  self: munit.FunSuite =>

  val ImageProperty = "scholarchain.storage.dynamodbLocalImage"

  /** Skips the calling test unless both guards hold; returns the image reference. */
  def assumeDynamoDbLocal(): String =
    assume(DockerClientFactory.instance().isDockerAvailable(), "no Docker daemon")
    val image = sys.props.get(ImageProperty).map(_.trim).filter(_.nonEmpty)
    assume(
      image.isDefined,
      s"$ImageProperty is not set: the DynamoDB Local image is not pinned yet (dependency-updater / build-engineer)"
    )
    image.get
