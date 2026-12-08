FROM gradle:jdk21 AS builder
WORKDIR /home/gradle/project
COPY --chown=gradle:gradle . .
RUN sh ./gradlew :bootJar -x test --no-daemon

FROM eclipse-temurin:21-jdk
WORKDIR /app
ENV EASYBPM_EXTENSIONS_DIRECTORY=/extensions
RUN mkdir -p /extensions
COPY --from=builder /home/gradle/project/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/app.jar"]
