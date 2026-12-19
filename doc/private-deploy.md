# 4.6 私有化部署（llama.cpp + Qwen2.5-3B Q4）

## 结论

**跑通了**：llama.cpp 的 `llama-server` + Qwen2.5-3B-Instruct Q4_K_M，纯 CPU。
**不设 `DEEPSEEK_API_KEY` 也能问答**（embedding / reranker 本来就在本地）。

| | 云端 deepseek-flash | 本地 Qwen2.5-3B Q4 |
|---|---|---|
| 准确率（faithfulness） | **1.000** | 0.867 |
| 答案相关性 | 0.972 | 0.864 |
| 标记命中 | 37/40 (92.5%) | **29/40 (72.5%)** |
| 拒答正确 | 4/6 (66.7%) | 5/6 (83.3%) |
| 每题目平均耗时 | ~6 s | **28.4 s** |
| token 成本 | ~¥0.002/次 | **0**（只有电费，约 ¥0.0003–0.001） |

**质量换成本：本地差一档，但 0 token 费。适合内网/离线场景。**

## 硬件

RTX 3050 Laptop **4GB 显存** + Ryzen 7 5800H + 24GB 内存。装的 CPU 版（没用上 GPU）。

## 选型：为什么最终是 llama.cpp 而不是 Ollama / vLLM

| 方案 | 情况 |
|---|---|
| **Ollama** | Windows 安装包 1.98GB；Docker 镜像在 daocloud / 1ms / rat.dev / xuanyuan 多次失败（`unexpected EOF`、403、免费节点繁忙） |
| **vLLM** | Windows 原生不支持（要 Linux + GPU） |
| **llama.cpp** ✅ | CPU 包只有 **26MB**，模型走 ModelScope（5MB/s）→ 最快跑通 |

> Ollama 底下用的其实也是 llama.cpp，只是多了模型管理/打包。原理一样。

## 部署步骤

1. 下载 llama.cpp CPU zip（b13494，26MB）
   ```powershell
   curl -x http://127.0.0.1:7897 -L -o llama-cpu.zip \
     https://github.com/ggml-org/llama.cpp/releases/download/b13494/llama-b13494-bin-win-cpu-x64.zip
   ```
   （**必须走系统代理**，见下面踩坑）
2. 解压到 `D:\AI学习\Tools\llama.cpp`
3. 下载模型（2,007MB，ModelScope 5.2MB/s）
   ```
   https://modelscope.cn/models/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/master/qwen2.5-3b-instruct-q4_k_m.gguf
   ```
4. 启动 llama-server（4 秒就绪）
   ```
   llama-server.exe -m D:\AI学习\Tools\models\lm\qwen2.5-3b-instruct-q4_k_m.gguf ^
     --host 127.0.0.1 --port 8003 -c 4096 -t 8
   ```
   暴露 OpenAI 兼容 API：`http://127.0.0.1:8003/v1/chat/completions`
5. `src/main/resources/llm.yaml` 加一个 provider：
   ```yaml
   local:
     base-url: http://127.0.0.1:8003/v1
     model: qwen2.5-3b
     api-key: ${LOCAL_LLM_API_KEY}   # 随便填个非空值
     timeout-seconds: 300
   ```
6. 切换（**不改代码**）：`llm.yaml` 的 `default` 已改为 `local`；
   切回云端设 `LLM_DEFAULT=deepseek`（只影响当前进程，不用改文件）
7. 验证：不设 `DEEPSEEK_API_KEY`，跑 ObsDemo → 答出 "IP20"

> **当前默认已经是本地模型**：`/api/health` 返回 `model: local/qwen2.5-3b`。
> 本地 provider 的 `api-key` 写的是 `local-dummy`（占位、不是密钥，本地不校验）。

## 量化说明

- **Q4_K_M** = 4 位量化；模型 3.4B 参数、文件 2.0GB（fp16 约 6.5GB）
- llama-server 报 `n_ctx 4096`、`n_embd 2048`、`ftype Q4_K - Medium`
- 量化把显存/内存需求降到 1/3，是本地跑得动的前提

## 速度实测

- 短问题：18 completion tokens / 1.6s → **~15 tok/s**（CPU）
- 完整 RAG 一次问答：LLM **18.7s**、embed 0.4s、retrieval 0.2s、rerank 7.5s、总 26.9s
- 46 题评测平均 **28.4 s/题**（不含裁判）
- 云端对照：~6 s/题（LLM 约 1.1s）

## 准确率（4.2 评测；**裁判仍用云端 DeepSeek**）

- 检索侧指标完全不变（同一套 pgvector + bge-m3 + reranker）→ **差别全部来自生成模型**
- **judged 39**（本地有一题被判未答，云端是 40）
- 标记命中 29/40；失败集中在：型号编码、维护步骤、安全类细则

### 踩到的坑：裁判不能跟着默认 provider 换

第一版跑本地评测全 0 分、`reason` 为空——因为 `AnswerEvalDemo` 里
`LlmClient judge = service.llm();` 拿的是默认 provider 的客户端，
`LLM_DEFAULT=local` 后**裁判也变成了本地 3B 模型**。
改成 `LlmClientRegistry.from(LlmConfig.load()).resolve("deepseek")` 后正常。

## 单次成本

阿里云/DeepSeek 官方价（2026-12，美元/1M token）：

| | deepseek-flash | deepseek-v4-pro |
|---|---|---|
| 输入（缓存未命中，非高峰） | $0.15 | $0.66 |
| 输出（非高峰） | $0.60 | $1.98 |

- 我们每问约 1300–1600 输入 + ~100 输出 → **约 $0.00025–0.0003（¥0.002）**
- 高峰价格翻倍（高峰：UTC 01–04、06–10，周一至周五）
- 本地：**token 费 0**；28s × 60–100W ≈ 0.5–0.8Wh → **约 ¥0.0003–0.001**（电费）
- 每天 1000 次：云端 ≈ ¥2；本地 ≈ ¥0.3–1（不含硬件折旧/运维）

## 踩坑记录

1. **GitHub 直连/所有 gh-proxy 都 ~0MB/s** → 才发现 Windows 系统代理 **127.0.0.1:7897**，
   `curl -x` 后 0.45MB/s。**下载 GitHub 资产要走系统代理。**
2. **Docker Desktop 起不来**：WSL bootstrap 报 `0xc00000fd`，提示 "检测到 localhost 代理配置"
   → 关系统代理（ProxyEnable=0）+ `wsl --shutdown` + 杀 docker 进程 + 重启 → 12 秒起来了。
   *（修完记得把代理开回去）*
3. Ollama 镜像：`unexpected EOF` / `403` / `免费节点繁忙`，四五个源都不行。
4. llama-cpp-python 没有 cp312 Windows wheel，本机无 MSVC/cmake → 编译不了。
5. 模型文件当 `model` 名传给 llama-server 也接受；`/v1/models` 返回的是 GGUF 路径。

## 局限

- **3B Q4 质量不够生产**（faith 0.867）
- CPU 单并发、28s/题；**4GB 显存没用上**（换 Vulkan/CUDA build 可加速）
- 没做 7B/14B 对比（显存不够；CPU 更慢）
- 引擎/模型要手动起，没做服务化
- 「断网」验证 = 不设 API key 也能跑，**没有真的拔网线**

## 本地大模型聊天 Web（纯聊天，不走知识库）

**地址：http://127.0.0.1:8080/chat**（首页 header 也有入口「本地模型纯聊天 →」）

- 文件：src/main/resources/web/llm-chat.html；RagServer 新增 /chat 路由
- **浏览器直接调 http://127.0.0.1:8003/v1/chat/completions**（llama-server 开了 CORS，
  会回显 Origin 8080；已实测 OPTIONS 预检 200、SSE 	ext/event-stream）
- 功能：多轮流式对话、停止/新对话、显示 token 数和 tok/s（用最后的 timings）、
  设置（地址/系统提示/温度/最大输出/上下文上限）存 localStorage、极简 markdown
- 上下文按字符截断（默认 3500 字符，超出丢最早的对话）
- 需要同时起：RagServer（8080，只提供页面）+ llama-server（8003，真正干活的）
