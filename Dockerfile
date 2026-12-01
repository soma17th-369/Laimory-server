# ===== build stage =====
# 기반 이미지는 패치 버전·digest로 고정한다 — 이동 태그(21-jdk-noble)는 빌드 캐시가 옛 이미지를 재사용해
# 보안 패치(예: 21.0.13.1, Java4Shell)가 빠질 수 있다. JDK를 올릴 때 두 stage를 함께 바꾼다.
FROM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:ebc309f37978067412a3c572b0c1ecc9f9ac265ca995013bcbda64d115295600 AS build
WORKDIR /app
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN sed -i 's/\r$//' gradlew && chmod +x gradlew
COPY src ./src
RUN ./gradlew clean bootJar --no-daemon -x test

# ===== runtime stage =====
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:5112224de7021c323cbd1ba750c49c4366525aaa91d0b24ce8fe8708f78e4600
WORKDIR /app
RUN useradd -r -u 1001 appuser
# OpenTelemetry javaagent(버전·sha256 고정, BuildKit ADD가 다운로드 시 체크섬 검증). jar만 탑재하고
# 활성화는 배포 환경 .env의 JAVA_TOOL_OPTIONS가 소유한다 — env 부재면 완전 inert(local/integration 무영향).
ADD --checksum=sha256:9d6bc2ad8dd8fb7f730984988e57b8ac0a82d81c7b3b8ae795378718733a509d --chmod=444 \
    https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.30.0/opentelemetry-javaagent.jar \
    /otel/opentelemetry-javaagent.jar
# ADD --chmod는 암묵 생성된 부모 디렉터리에도 444를 적용해 non-root가 탐색(x)할 수 없다 —
# appuser(UID 1001)가 -javaagent로 읽을 수 있게 디렉터리만 0755로 되돌린다.
RUN chmod 0755 /otel
COPY --from=build /app/build/libs/*.jar app.jar
USER appuser
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
