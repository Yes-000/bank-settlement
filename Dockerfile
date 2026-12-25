# Render 무료 웹 서비스(512MB RAM) 배포용 멀티스테이지 빌드.
# 테스트 전용 프로젝트이며 실제 은행 거래와 연결되지 않는다.

# ---- 빌드 스테이지: Maven 포함 이미지라 wrapper jar 다운로드가 필요 없다 ----
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build

# 의존성 레이어를 먼저 캐시해 소스 변경 시 재다운로드를 줄인다
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q package -DskipTests

# ---- 실행 스테이지: JRE만 ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# 비루트 사용자
RUN addgroup -S app && adduser -S app -G app
USER app

COPY --from=build /build/target/bank-settlement-*.jar app.jar

# 512MB 환경 메모리 제한: 힙 256MB + 메타스페이스 상한.
# 포트 바인딩은 application.yml의 server.port=${PORT:8080}가 담당한다.
ENV JAVA_TOOL_OPTIONS="-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC"
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "app.jar"]
