# Runtime-образ бэкенда AI-Repo Inspector.
# Ожидается, что исполняемый jar уже собран локально:
#   cd backend && ./gradlew :modules:web:bootJar
FROM eclipse-temurin:24-jre

ARG DOCKER_CLI_VERSION=27.3.1
ARG TARGETARCH

WORKDIR /app

# git — для клонирования репозиториев (ingestion), docker CLI — для analyzer-tests.
RUN apt-get update \
    && apt-get install -y --no-install-recommends git ca-certificates curl tar \
    && case "${TARGETARCH:-amd64}" in \
         arm64) DOCKER_ARCH="aarch64" ;; \
         *)     DOCKER_ARCH="x86_64" ;; \
       esac \
    && curl -fsSL "https://download.docker.com/linux/static/stable/${DOCKER_ARCH}/docker-${DOCKER_CLI_VERSION}.tgz" \
        -o /tmp/docker.tgz \
    && tar -xzf /tmp/docker.tgz --strip-components=1 -C /usr/local/bin docker/docker \
    && rm -f /tmp/docker.tgz \
    && apt-get purge -y curl \
    && apt-get autoremove -y \
    && rm -rf /var/lib/apt/lists/*

COPY backend/modules/web/build/libs/app.jar app.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
