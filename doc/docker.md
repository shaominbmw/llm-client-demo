# 容器化部署（docker compose）—— 4.6 的延伸

## 一条命令起全套

```powershell
# 1. 准备 Java 构建产物（镜像里只放 classes + 依赖 jar）
mvn -q compile
mvn -q dependency:copy-dependencies -DoutputDirectory=deploy/docker/rag/build/lib
Copy-Item -Recurse -Force target\classes deploy\docker\rag\build\classes

# 2. 模型放好（D:\AI学习\Tools\models\...）——compose 用相对路径挂载
#    models\models\BAAI--bge-m3\snapshots\master               → embed
#    models\models\BAAI--bge-reranker-v2-m3\snapshots\master   → rerank
#    models\lm\qwen2.5-3b-instruct-q4_k_m.gguf                 → llm

# 3. 构建 + 启动
docker compose -f deploy/docker/docker-compose.yml up -d --build

# 4. 看状态
docker compose -f deploy/docker/docker-compose.yml ps
```

访问：
- `http://127.0.0.1:8080/` RAG 问答
- `http://127.0.0.1:8080/chat` 纯本地大模型聊天
- `http://127.0.0.1:8003/` llama-server

## 5 个服务

| 服务 | 镜像 | 端口 | 内存 | 说明 |
|---|---|---|---|---|
| db | pgvector/pgvector:pg16（docker.1ms.run） | 5433→5432 | 60MB | **复用旧数据卷**（465 chunks） |
| embed | 自建 python:3.11-slim | 8001 | 679MB | bge-m3 |
| rerank | 同上（同一镜像） | 8002 | 742MB | bge-reranker-v2-m3 |
| llm | 自建 debian:bookworm-slim + llama.cpp | 8003 | 2.25GB | Qwen2.5-3B Q4 |
| rag | 自建 eclipse-temurin:21-jre | 8080 | 130MB | RagServer（Java） |

**合计约 3.8GB**（比宿主机跑三个 Python/JVM 进程还省）。

## 提交前做的代码改动（地址要可配）

容器里各服务用**服务名**互连，所以写死的 `127.0.0.1` 必须能改：

| 位置 | 环境变量 | 默认值 |
|---|---|---|
| `OpenAiCompatibleEmbedder.local()` | `EMBED_BASE_URL` | `http://127.0.0.1:8001` |
| `HttpReranker.local()` | `RERANK_BASE_URL` | `http://127.0.0.1:8002` |
| `PgVectorStore.local()` | `PG_URL` / `PG_USER` / `PG_PASSWORD` | `jdbc:postgresql://127.0.0.1:5433/ragdb` / postgres |
| `llm.yaml` local.base-url | `LOCAL_LLM_BASE_URL` | `http://127.0.0.1:8003/v1` |
| `embed_server.py` / `rerank_server.py` | `--host` 新参数 | `127.0.0.1`（容器传 `0.0.0.0`） |

**`LlmConfig` 新增了 `${VAR:-默认值}` 语法**（原来只支持 `${VAR}`）。
这样宿主机开发不设环境变量也能跑，容器里设了就用容器的值。

`embed_server.py` / `rerank_server.py` 复制到 `deploy/docker/python/` 并加了 `--host` 参数。

## 验证

```
GET 8001/health → {"status":"ok","dim":1024}
GET 8002/health → {"status":"ok","model":"bge-reranker-v2-m3"}
GET 8003/health → {"status":"ok"}
GET 8080/api/health → {"status":"ok","model":"local/qwen2.5-3b","chunks":465}

POST /api/ask "EC3-C 控制柜的防护等级是多少"
  29.7s → "防护等级为 IP20"
  embed=240ms search=193ms rerank=6898ms llm=22306ms tokens=1766
  sources: P23-24 / P29-30 / P23 / P34-35 / P22-23
```

## 踩的坑

1. **pip 找不到 `torch==2.6.0+cpu`**
   阿里云的 pytorch 镜像是目录页，不是 PEP 503 索引，pip 看不到 `+cpu` 版本。
   → 改成 **wheel 直链**：
   `https://mirrors.aliyun.com/pytorch-wheels/cpu/torch-2.6.0%2Bcpu-cp311-cp311-linux_x86_64.whl`
2. **llama-server 起不来：`libssl.so.3: cannot open shared object file`**
   → llm 镜像里 `apt-get install libssl3`（加在 Dockerfile 里）
3. **旧数据在匿名卷里**（卷名是 hash `0a95fd84...`）
   → compose 用 `external: true` 加 `name:` 复用；别删这个卷，删了要重跑索引。
4. **旧的 `pgvector` 容器要先删**（占着 5433，且与 compose 的 db 抢同一个卷）
5. **端口要和宿主机一样**：8001/8002/8003/8080/5433，所以起 compose 前要先停掉宿主机的
   python 服务 / 旧 rag-server / 旧 pgvector。

## 局限

- 两个 Python 服务镜像**相同**，只是启动命令不同（省一次重复构建）
- llama.cpp 二进制（34MB）**没入库**（gitignore），换机器要重新下载：
  `llama-b13494-bin-ubuntu-x64.tar.gz` → `deploy/docker/llm/llama/`（需走代理）
- 模型也不在仓库里（D:\AI学习\Tools\models），compose 用相对路径挂载
- 没有 GPU（CPU 推理）；要加 GPU 得装 nvidia-container 并用 CUDA 版 llama.cpp
- 没有 healthcheck 的非 db 服务（rag 启动时等 db healthy）
