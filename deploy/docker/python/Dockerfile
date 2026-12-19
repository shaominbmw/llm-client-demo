# embedding / rerank 服务（sentence-transformers，CPU）
# torch 用 CPU 版：PyPI 默认的 torch 带 CUDA，镜像会大好几倍
FROM docker.m.daocloud.io/library/python:3.11-slim

WORKDIR /app

RUN pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple \
        "https://mirrors.aliyun.com/pytorch-wheels/cpu/torch-2.6.0%2Bcpu-cp311-cp311-linux_x86_64.whl" \
 && pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple \
        sentence-transformers

COPY embed_server.py rerank_server.py /app/

# 模型由 compose 挂载到 /models/
EXPOSE 8001 8002
