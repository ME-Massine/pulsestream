FROM eclipse-temurin:25-jdk AS builder

ADD --checksum=sha256:7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df \
    https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.2/apache-maven-3.10.2-bin.zip /tmp/apache-maven.zip
RUN mkdir -p /opt/maven \
    && cd /opt/maven \
    && jar -xf /tmp/apache-maven.zip \
    && chmod +x apache-maven-3.10.2/bin/mvn \
    && rm /tmp/apache-maven.zip
ENV MAVEN_HOME=/opt/maven/apache-maven-3.10.2
ENV PATH="${MAVEN_HOME}/bin:${PATH}"

WORKDIR /app

COPY pom.xml .
RUN mvn -B -q -e -DskipTests dependency:go-offline

COPY src ./src
RUN mvn clean package -DskipTests

RUN java -Djarmode=tools -jar target/*.jar extract --layers --launcher --destination extracted

FROM eclipse-temurin:25-jre-jammy

WORKDIR /app

RUN groupadd -r spring && useradd -r -g spring spring

COPY --from=builder /app/extracted/dependencies/ ./
COPY --from=builder /app/extracted/snapshot-dependencies/ ./
COPY --from=builder /app/extracted/spring-boot-loader/ ./
COPY --from=builder /app/extracted/application/ ./

RUN chown -R spring:spring /app

USER spring:spring

EXPOSE 8082

ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
