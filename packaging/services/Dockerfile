# ScholarChain services runtime image. Owner: build-engineer.
#
# Built only by `sbt dockerLocal` (project/Packaging.scala), which stages this file and
# the services assembly jar (app.jar) into modules/services/target/docker-local/ and
# passes the base image from project/Versions.scala (Versions.javaRuntimeImage).
# The build refuses to run unless that value is pinned as <repo>:<tag>@sha256:<digest>.
#
# The image is tagged and labelled outside this file, by `docker build --tag/--label`
# arguments computed in Packaging.dockerPlan: <image>:<version> always, <image>:<git SHA>
# only for a clean tree, and the OCI labels org.opencontainers.image.revision (<sha> or
# <sha>-dirty) and org.opencontainers.image.version. The target platform is the host's
# unless -Dscholarchain.docker.platform is given.
#
# No default base image is given on purpose, so an unpinned base can never be used.
# Contains no secrets, endpoints, or registry names. Runtime secrets come from AWS
# Secrets Manager (CLAUDE.md), and pushing/deploying belongs to infra and deploy agents.

ARG JAVA_RUNTIME_IMAGE
FROM ${JAVA_RUNTIME_IMAGE}

# Unprivileged runtime identity with a fixed numeric UID/GID, so orchestrators can
# enforce runAsNonRoot without a name lookup.
ARG APP_UID=10001
ARG APP_GID=10001
RUN groupadd --system --gid "${APP_GID}" scholarchain \
 && useradd --system --uid "${APP_UID}" --gid "${APP_GID}" \
      --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin scholarchain \
 && mkdir -p /opt/scholarchain

# The jar is owned by root and only readable by the app user, so the process cannot
# modify its own code.
COPY --chown=root:root --chmod=0444 app.jar /opt/scholarchain/app.jar

WORKDIR /opt/scholarchain
USER ${APP_UID}:${APP_GID}

# Heap sized as a percentage of the container memory limit (cgroup-aware), never a
# fixed -Xmx. ExitOnOutOfMemoryError lets the orchestrator restart a wedged JVM.
ENTRYPOINT ["java", \
  "-XX:MaxRAMPercentage=75.0", \
  "-XX:InitialRAMPercentage=50.0", \
  "-XX:+ExitOnOutOfMemoryError", \
  "-Dfile.encoding=UTF-8", \
  "-jar", "/opt/scholarchain/app.jar"]
