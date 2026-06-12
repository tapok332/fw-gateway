FROM eclipse-temurin:25-jdk-alpine AS builder

WORKDIR /workspace
COPY . /workspace/

RUN chmod +x ./gradlew && ./gradlew build -x test --no-daemon

FROM eclipse-temurin:25-jre-alpine AS runtime

WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=builder --chown=app:app /workspace/build/libs/*.jar app.jar
USER app

ENTRYPOINT ["java", "-jar", "app.jar"]
