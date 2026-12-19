# 本地 LLM 推理服务：llama.cpp + Qwen2.5-3B Q4（GGUF 挂在 /models）
# 基础镜像用 bookworm-slim（glibc 2.36，二进制要求 >=2.34）
FROM docker.m.daocloud.io/library/debian:bookworm-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends libgomp1 libstdc++6 libssl3 \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY llama/llama-b13494/ /app/
RUN chmod +x /app/llama-server

ENV LD_LIBRARY_PATH=/app
EXPOSE 8003

# 模型由 compose 挂载到 /models/
CMD ["/app/llama-server", "-m", "/models/qwen2.5-3b-instruct-q4_k_m.gguf", \
     "--host", "0.0.0.0", "--port", "8003", "-c", "4096", "-t", "8"]
