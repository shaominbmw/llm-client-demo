# Java 应用（RagServer）
# 构建前先在仓库根目录跑：
#   mvn -q compile
#   mvn -q dependency:copy-dependencies -DoutputDirectory=target/lib
FROM docker.m.daocloud.io/library/eclipse-temurin:21-jre

WORKDIR /app

# 构建前在仓库根目录跑（产物在 deploy/docker/rag/build/，已 gitignore）：
#   mvn -q compile
#   mvn -q dependency:copy-dependencies -DoutputDirectory=deploy/docker/rag/build/lib
#   复制 target/classes → deploy/docker/rag/build/classes
COPY build/classes /app/classes
COPY build/lib /app/lib

# 容器里用服务名互连；本机开发这些变量不设，走代码里的 127.0.0.1 默认值
ENV EMBED_BASE_URL=http://embed:8001 \
    RERANK_BASE_URL=http://rerank:8002 \
    PG_URL=jdbc:postgresql://db:5432/ragdb \
    PG_USER=postgres \
    PG_PASSWORD=postgres \
    LOCAL_LLM_BASE_URL=http://llm:8003/v1 \
    LLM_DEFAULT=local

EXPOSE 8080
CMD ["java", "-cp", "/app/classes:/app/lib/*", "com.wuxi.ai.web.RagServer"]
