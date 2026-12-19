# Java 应用（Spring Boot 可执行 jar）
#
# 构建前：
#   mvn -q -DskipTests package
#   复制 target/app.jar → deploy/docker/rag/build/app.jar
FROM docker.m.daocloud.io/library/eclipse-temurin:21-jre

WORKDIR /app

COPY build/app.jar /app/app.jar

# 容器里用服务名互连；本机开发不设时走代码里的 127.0.0.1 默认值
ENV EMBED_BASE_URL=http://embed:8001 \
    RERANK_BASE_URL=http://rerank:8002 \
    PG_URL=jdbc:postgresql://db:5432/ragdb \
    PG_USER=postgres \
    PG_PASSWORD=postgres \
    LOCAL_LLM_BASE_URL=http://llm:8003/v1 \
    LLM_DEFAULT=local

EXPOSE 8080
CMD ["java", "-jar", "/app/app.jar"]
