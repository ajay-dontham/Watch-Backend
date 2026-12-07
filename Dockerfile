# Builds the backend into a small image that any Docker host (Render, Railway, a server) can run.
#
#   docker build -t watch-party-backend .
#   docker run -p 8080:8080 -e DB_URL=... -e DB_USERNAME=... -e DB_PASSWORD=... -e REDIS_HOST=... watch-party-backend

# ---- Stage 1: compile, package, unpack ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# The dependencies first: this layer is reused until pom.xml changes, so later builds are quick
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
# Tests need PostgreSQL and Redis, which a build machine does not have: run them before pushing.
# Then unpacked (app.jar plus lib/), so classes are read from plain files instead of a jar in a jar
RUN mvn -B -q package -DskipTests \
    && java -Djarmode=tools -jar target/*.jar extract --destination /build/app --application-filename app.jar

# ---- Stage 2: Java, the unpacked application, and a record of the classes it loads ----
FROM eclipse-temurin:17-jre

# Not root. Everything below is created as this user, so no file has to change owner later
# (which would store a second copy of every file in the image)
RUN useradd --system --no-create-home app && mkdir /app && chown app /app
WORKDIR /app
USER app

# Sized for a small instance (512 MB, a fraction of a CPU): the heap takes at most 60% of the
# container's memory, and the simple collector and compiler start quicker on little CPU.
# Override JAVA_OPTS on a bigger machine.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=60 -XX:+UseSerialGC -XX:TieredStopAtLevel=1"

COPY --from=build --chown=app /build/app /app

# A training run: the application starts once, up to the point where it would accept requests,
# without connecting to a database or Redis, and Java writes the classes it loaded to app.jsa
# (class data sharing). Every later start maps that file instead of loading and checking those
# classes again. Measured with 0.1 CPU and 512 MB: the health check answers after about 80-90 s
# instead of about 150 s.
RUN java $JAVA_OPTS -XX:ArchiveClassesAtExit=app.jsa -Dspring.context.exit=onRefresh \
        -Dspring.jpa.hibernate.ddl-auto=none \
        -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
        -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
        -Dapp.startup.forget-connections=false \
        -Dapp.upload.dir=/tmp/training-uploads \
        -jar app.jar \
    && rm -rf /tmp/training-uploads \
    && mkdir -p /app/data/uploads

# Hosts such as Render say which port to listen on in PORT; 8080 otherwise
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -XX:SharedArchiveFile=app.jsa -Dserver.port=${PORT:-8080} -jar app.jar"]
