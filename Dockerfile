# Builds the backend into a small image that any Docker host (Render, Railway, a server) can run.
#
#   docker build -t watch-party-backend .
#   docker run -p 8080:8080 -e DB_URL=... -e DB_USERNAME=... -e DB_PASSWORD=... -e REDIS_HOST=... watch-party-backend

# ---- Stage 1: compile and package the jar ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# The dependencies first: this layer is reused until pom.xml changes, so later builds are quick
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
# Tests need PostgreSQL and Redis, which a build machine does not have: run them before pushing
RUN mvn -B -q package -DskipTests

# ---- Stage 2: only Java and the jar ----
FROM eclipse-temurin:17-jre
WORKDIR /app

# Not root; the folder for uploaded videos (app.upload.dir) belongs to this user
RUN useradd --system --no-create-home app \
    && mkdir -p /app/data/uploads \
    && chown -R app /app
USER app

COPY --from=build /build/target/*.jar app.jar

# Sized for a small instance (512 MB, a fraction of a CPU): the heap takes at most 60% of the
# container's memory, and the simple collector and compiler start quicker on little CPU.
# Override JAVA_OPTS on a bigger machine.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -XX:TieredStopAtLevel=1"

# Hosts such as Render say which port to listen on in PORT; 8080 otherwise
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dserver.port=${PORT:-8080} -jar app.jar"]
