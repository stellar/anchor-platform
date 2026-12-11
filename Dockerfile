# Build anchor-platform-runner.jar
ARG BASE_IMAGE=gradle:8.2.1-jdk17

FROM ${BASE_IMAGE} AS build
WORKDIR /code
COPY --chown=gradle:gradle . .

RUN gradle --no-daemon clean bootJar -Pkotlin.compiler.execution.strategy=in-process  --stacktrace -x test

# Build final image
FROM ubuntu:24.04
# The only place the JDK version is written. Keep it on the latest GA Temurin 17 release
# (CVE-2026-114938 affects earlier builds).
ARG TEMURIN_RELEASE=jdk-17.0.21.1+2
ARG TARGETARCH=amd64
# Lowest libbrotli1 the image may ship (CVE-2026-111497, "Node2Shell", fixed in USN-8956-1).
# curl pulls libbrotli1 in through libcurl4t64.
ARG LIBBROTLI1_MIN_VERSION=1.1.0-2ubuntu0.1

RUN bash -c 'echo "Building for arch: $TARGETARCH"'

# Install curl and ca-certificates, and apply the Ubuntu security updates published at build time
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y && apt-get install -y --no-install-recommends \
    curl ca-certificates tar unzip \
 && rm -rf /var/lib/apt/lists/*

# Refuse to build an image that ships a vulnerable libbrotli1
RUN installed="$(dpkg-query -W -f='${db:Status-Abbrev}${Version}' libbrotli1 2>/dev/null | sed -n 's/^ii *//p')"; \
    if [ -z "$installed" ]; then \
      echo "libbrotli1 is absent, CVE-2026-111497 check skipped"; \
    elif dpkg --compare-versions "$installed" ge "$LIBBROTLI1_MIN_VERSION"; then \
      echo "libbrotli1 $installed >= $LIBBROTLI1_MIN_VERSION (CVE-2026-111497 fixed)"; \
    else \
      echo "libbrotli1 $installed is older than $LIBBROTLI1_MIN_VERSION, which fixes CVE-2026-111497" >&2; \
      exit 1; \
    fi

# ---- Install Temurin JDK 17 (version set by TEMURIN_RELEASE above) ----
RUN JDK_VER="$(echo "${TEMURIN_RELEASE#jdk-}" | tr '+' '_')" && \
    case "$TARGETARCH" in \
      amd64|x86_64) DOWNLOAD_URL="https://github.com/adoptium/temurin17-binaries/releases/download/${TEMURIN_RELEASE}/OpenJDK17U-jdk_x64_linux_hotspot_${JDK_VER}.tar.gz" ;; \
      arm64|aarch64) DOWNLOAD_URL="https://github.com/adoptium/temurin17-binaries/releases/download/${TEMURIN_RELEASE}/OpenJDK17U-jdk_aarch64_linux_hotspot_${JDK_VER}.tar.gz" ;; \
      *) echo "Unsupported arch: '$arch'"; exit 1 ;; \
    esac && \
    echo "JDK DOWNLOAD_URL: $DOWNLOAD_URL" && \
    curl -fsSL -H "User-Agent: curl" -o /tmp/openjdk17.tar.gz "$DOWNLOAD_URL" && \
    mkdir -p /usr/lib/jvm && \
    tar -xzf /tmp/openjdk17.tar.gz -C /usr/lib/jvm && \
    ln -s /usr/lib/jvm/${TEMURIN_RELEASE} /usr/lib/jvm/temurin-17 && \
    ln -s /usr/lib/jvm/temurin-17/bin/java /usr/bin/java

# Make Java available via JAVA_HOME and PATH
ENV JAVA_HOME=/usr/lib/jvm/temurin-17
ENV PATH="${JAVA_HOME}/bin:${PATH}"

# Without a UTF-8 locale the JVM decodes environment values as US-ASCII and replaces every
# non-ASCII byte of a secret with U+FFFD.
ENV LANG=C.UTF-8

# Sanity check
RUN java --version

COPY --from=build /code/service-runner/build/libs/anchor-platform-runner*.jar /app/anchor-platform-runner.jar
COPY --from=build /code/scripts/docker-start.sh /app/start.sh

ENTRYPOINT ["/bin/bash", "/app/start.sh"]
