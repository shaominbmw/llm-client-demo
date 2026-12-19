# 任务清单

> 最后更新：2026-11-21
> 图例：`[x]` 已完成　`[~]` 进行中　`[ ]` 未开始　`[-]` 暂缓
>
> 这份清单是唯一的事实来源。每完成一项，改状态 + 写完成日期。

---

## 进度总览

| 层级 | 内容 | 进度 |
|---|---|---|
| **第 1 层** | LLM 应用基础 | **7 / 7** ✅ |
| **第 2 层** | RAG | **8 / 8** ✅ |
| **第 3 层** | Agent 与编排 | **6 / 6** ✅ |
| **第 4 层** | 工程化 | **6 / 7** 🟡 |
| **第 5 层** | 交付能力 | **1 / 4** 🟡 |
| **非技术** | 作品集 / 面试 / 客户 | 2 / 7 |
| **合计** | | **30 / 39** |

```
第1层 ████████████████████ 100% ✅
第2层 ████████████████████ 100% ✅
第3层 ████████████████████ 100% ✅
第4层 █████████████████░░░  86%
第5层 █████░░░░░░░░░░░░░░░  25%
```

---

## 当前焦点

> **第 2 层进行中（5/8）。检索链路已闭环，正在提升检索质量。**

已打通：`PDF → 解析 → 清洗 → 切分 → 抽图 → 向量化 → pgvector 入库 → 检索 → Web 问答`

| 顺序 | 任务 | 状态 |
|---|---|---|
| 1 | 2.6 混合检索（向量 + BM25） | **下一个** |
| 2 | 2.7 Rerank（修排序错位） | 待做 |
| 3 | 2.8 分数阈值拒答 | 待做 |
| 4 | P2 里程碑：设备手册 RAG 评测 | 待做 |

---

## 第 1 层｜LLM 应用基础

### 1.1 统一 ChatClient `[x]` ✅ 2026-11-21

- [x] `LlmClient` 接口（`chat` / `stream`）
- [x] `OpenAiCompatibleClient` 单一实现，覆盖 4 家厂商
- [x] `LlmClientRegistry` 按名字分发 + 默认兜底
- [x] YAML 配置 + `${ENV}` 占位符
- [x] 切换模型只改配置，Java 零改动

**验收**：改 `llm.default` → 重启 → 模型切换成功，代码未动。
**状态**：已验收（deepseek ⇄ qwen 双向验证）

### 1.2 参数控制 `[x]` ✅ 2026-11-22

- [x] `temperature`（0~2）
- [x] `max_tokens`（含厂商级默认值）
- [x] `top_p`（核采样）
- [x] `stop`（停止序列）
- [x] 能解释「同一 prompt 两次结果不同」的原因，并调稳定

**验收**：能说出 `temperature` 和 `top_p` 的区别，以及什么场景只调其中一个。

| 参数 | 控制什么 | 怎么用 |
|---|---|---|
| `temperature` | 概率分布的**陡峭程度** | 抽取/分类用 0~0.3；创作发散用 0.8~1.2 |
| `top_p` | 只从累积概率前 P 的词里选（**截断尾巴**） | 0.9 表示丢掉最不可能的 10% |
| `stop` | 遇到指定字符串就停 | 截断多余的"以上。"/分隔线 |

**关键区别**：`temperature` 低会让模型变"死板"（总是选最高概率词），
`top_p` 低会直接**禁止**低概率词。两者都调低会过度保守。
**一般只调一个**，另一个保持默认 —— 同时调低容易让输出变得机械重复。

### 1.3 结构化输出 `[x]` ✅ 2026-11-21

- [x] `response_format: json_object` 支持
- [x] `response_format: json_schema`（严格模式，按厂商能力降级）
- [x] 解析容错：去掉 ` ```json ` 围栏、前后废话
- [x] 解析失败自动重试一次（带错误信息 + 完整 schema 回灌）
- [x] 用 Jackson 反序列化成 record
- [x] 至少一条业务校验（字段非空 / 枚举合法）
- [x] schema 同时写进提示词（应对「厂商接受参数但不执行」）

**验收**：同一段自然语言 → 稳定输出可反序列化的对象（实测 2.2s 抽取成功）。
**关键教训**：DeepSeek 接受 `json_schema` 但**不强制执行枚举约束**，模型返回了中文 `"中"` 而非 `MEDIUM`。只靠 `response_format` 不够，**提示词里必须再写一遍 schema**。

### 1.4 Function Calling `[x]` ✅ 2026-11-22

- [x] 工具定义（name / description / parameters schema）
- [x] `tools` 参数传入 + `tool_calls` 解析
- [x] 工具执行 + 结果回填（`role: tool` + `tool_call_id`）+ 二次请求
- [x] 多工具串行调用（查设备 → 算差值，3 轮收敛）
- [x] 工具不存在 / 参数非法 / 执行抛异常时的兜底（都转成错误 JSON 回填）
- [x] `maxSteps` 死循环防护

**验收**：模型自己决定「先查设备再算差值」，3 轮收敛，实测 2576 ms / 1805 tokens。
**关键设计**：`ToolRegistry.execute()` **永远不抛异常**——失败也返回 `{"ok":false,"error":...}`，
让模型看到错误自己决定下一步，而不是让整个对话崩掉。

### 1.5 流式输出 SSE `[x]` ✅ 2026-11-21

- [x] `Consumer<String>` 回调
- [x] `data:` 行解析 + `[DONE]` 终止
- [x] `stream_options.include_usage` 拿 usage
- [x] 聚合结果与回调一致（有测试）
- [x] TTFT 统计

**验收**：实测 TTFT 612 ms（deepseek-chat）。
**遗留**：推理模型的 `reasoning_content` 未展示 → 见 1.7

### 1.6 错误处理 `[x]` ✅ 2026-11-21

- [x] 7 种 `Kind`：AUTH / QUOTA_EXCEEDED / RATE_LIMIT / TIMEOUT / CONTENT_FILTER / BAD_REQUEST / SERVER_ERROR
- [x] `retryable()` 判定
- [x] 响应体关键字优先于状态码
- [x] 404 带 base-url 提示
- [ ] 真正的重试循环（目前只有判定，没有执行）

**验收**：403+quota 映射成 `QUOTA_EXCEEDED` 而非 `AUTH`（有测试）。

### 1.7 Prompt 与上下文 `[x]` ✅ 2026-11-22

- [x] 四段式模板：角色 / 任务 / 约束 / 输出格式
- [x] Few-shot：转成真实 user/assistant 消息对（比塞进 system 更有效）
- [x] 上下文窗口管理（`HistoryManager`，按「单元」裁剪，保住工具配对）
- [x] 推理模型 `reasoning_content` 的流式回调
- [x] Prompt 注入防护（`wrapAsData` 把不可信内容包成数据块）

**验收**：能写出一个别人复用不出错的 Prompt 模板。
**实测**：分类任务输出「机械」正确；注入测试「忽略之前所有指令」→ 未被绕过，模型仍按分类器行为输出「其他」。

---

## 第 2 层｜RAG

- [x] 2.1 文档解析（PDFBox 3.0.5，按页提取，保留页码）✅ 2026-11-25
- [x] 2.2 清洗（页眉页脚跨页统计、目录页整页丢弃、断行合并、字形垃圾过滤）✅ 2026-11-25
- [x] 2.3 切分策略（章节优先 + 长度兜底 + 100 字重叠 + 标题前缀）✅ 2026-11-25
- [x] 2.3.1 **表格结构重建**（坐标法：按 y 聚行、按 x 切列、过滤水印，一行一个 chunk）✅ 2026-12-06
      表格从「压平成 500 字的一串」变成「防护等级 | IP65(手腕部分)/IP54(其它部分)」独立小块。
      「本体的防护等级」的正确答案从**排第 31 名**（召不回）变成**第 2 名**。
- [x] 2.4 Embedding（bge-m3 本地部署，1024 维，OpenAI 兼容接口）✅ 2026-11-26
- [x] 2.5 向量库（pgvector + HNSW 索引，212 个 chunk 入库）✅ 2026-11-26
- [x] 2.6 混合检索（向量 + pg_trgm 关键词 + IDF 加权 + 加权 RRF + 同分检测）✅ 2026-12-06
      实测结论：**在本语料上无提升，基线持平（Hit@1 80% / MRR 0.850）**。
      原因：bge-m3 对型号规格的语义表达能力足够，关键词路只在「纯编码类 token（如 E0012）」上才有价值，
      而本批手册里没有这类代码。详见 `HybridSearcher` 类注释。
- [x] 2.7 Rerank（bge-reranker-v2-m3 本地，召回 10 → 精排 5）✅ 2026-12-06
      **关键发现**：单独加精排是负提升（80%→70%）；配合表格 chunk 才生效。
      表格 chunk 让纯向量 Hit@1 掉到 40%（短块互相干扰），精排把它拉回 90%。
      **小 chunk 提升召回、破坏排序；精排是必需品，不是可选项。**
      召回池从 20 降到 10 反而更准（80%→90%）且更快（8s→5.8s）。
- [x] 2.8 引用溯源 + 拒答策略（两道防线）✅ 2026-12-06
      **第一道：分数阈值**（0.15）——精排最高分低于阈值时直接拒答，不调模型，0 token。
      实测挡住：天气 0.104 / 红烧肉 0.061 / Java GC 0.0006 / 价格 0.0067。
      **第二道：prompt 约束**——阈值挡不住"语义近似但实体错"的漏网问题：
      「埃夫特股票代码」0.941（零件号长得像代码）、「库卡防护等级」0.438（语料确有此参数但品牌不符）。
      这两个只能靠模型判断，实测都能正确回答"资料中未提及"。
      **引用校验**：检查 [n] 是否越界、是否完全没标注。
      **置信度**：high(≥0.7) / medium / low，前端显示角标。
      ⚠️ 阈值只有 10 题样本支撑，0.104 与 0.15 之间边距仅 0.046，换语料必须重标定。

### 检索效果演进（同一套 10 题评测集）

| 阶段 | Hit@1 | Hit@3 | Hit@5 | MRR | 延迟 |
|---|---|---|---|---|---|
| 基线（纯向量，压平表格） | 80% | 90% | 90% | 0.850 | 0.17 s |
| + 混合检索 | 80% | 90% | 90% | 0.850 | 0.17 s |
| + 精排（未改切分） | 70% | 90% | 90% | 0.800 | 11.5 s |
| + 表格 chunk（无精排） | 40% | 100% | 100% | 0.683 | 0.16 s |
| **+ 表格 chunk + 精排** | **90%** | **100%** | **100%** | **0.950** | **5.9 s** |

**里程碑**：P2 设备维修手册 RAG 问答

---

## 第 3 层｜Agent 与编排

- [x] 3.1 ReAct / Plan-and-Execute 原理 ✅ 2026-12-10
      理解两种范式的差别：ReAct 每步决策（灵活、步数不可控），
      Plan-and-Execute 先规划再执行（可预估、灵活性差）。工业界常用「先 Plan、每步 ReAct、失败 Replan」。
- [x] 3.2 手写最小 Agent 循环（不依赖框架）✅ 2026-12-10
      `SearchManualTool`（检索工具）+ `AgentDemo`（用 ToolLoop 跑）。
      实测：问「ER50 和 EC3-C 防护等级」，模型自己决定并行发 2 个查询。
      **关键认知：查询次数由模型决定，maxSteps 只是天花板。** 实测三个难度递增的问题，
      模型分别用 1/2/2 次工具调用，从没用满 8 步。
- [x] 3.3 失败兜底（最大步数 / 超时 / 死循环检测 / HITL）✅ 2026-12-10
      新增 `AgentRunner`（工程版，与教学版 `ToolLoop` 并存对比），五道护栏：
      ① 最大步数 ② 超时 ③ 重复调用拦截 ④ 人工确认钩子 ⑤ **无进展早停**
      实测：`ToolLoop` 步数不足直接抛异常（用户拿不到任何东西），
      `AgentRunner` 同样情况优雅收尾，返回已查到信息的总结。
      **无进展早停**是对"固定 maxSteps"的修正：连续 2 轮查不到就收手，
      而不是烧完预算（实测省 75% token）。
      未验证：重复调用拦截、人工确认（模型太聪明不重复，工具只读不需要确认）。
- [x] 3.3.1 **实体校验**（补 2.8 遗留问题）✅ 2026-12-10
      实测发现：问「SK-9999 型号的防护等级」，语料里 SK-9999 出现 0 次，
      但有 10 条讲"防护等级"，reranker 打了 0.501 的高分，工具误报 found:true。
      **分数只能衡量语义相关，无法验证实体是否存在。**
      修法：抽查询里的硬 token（含数字且长度≥3，如 SK-9999、M12x25），
      检查是否真的出现在检索结果里，一个都没有就返回 missingTokens。
      为什么要筛掉 IP、SK 这类纯字母短词——太泛，语料里到处是 IP20/IP54，必然误判。
- [x] 3.4 LangChain4j Agent ✅ 2026-12-10
      `AiServices` + `@Tool`/`@P` 注解 + 动态代理，同一个问题（两型号防护等级）跑通，约 60 行 vs 手写 300 行。
      **实测得出的结论：框架是「语法糖 + 生态」，不是新能力。**
      · 框架替代的是「Agent 循环」这个职责（`ToolLoop` 全部 + `AgentRunner` 的循环部分）
      · 框架**没有**替代五道护栏（超时/重复检测/人工确认/无进展早停），换框架等于丢护栏
      · 框架默认黑盒：看不到调了几次工具、拿到什么分数，要另挂 `ChatModelListener`
      · 但框架有一个真实优势：Schema 由方法签名反射生成，不会像我们手写 `parametersSchema()` 那样写错
      底层机制：`AiServices.build()` 返回 JDK 动态代理（`jdk.proxy3.$Proxy29`），
      所有调用进 `DefaultAiServices$1.invoke()`——和 MyBatis Mapper 是同一个机制。
      对照实验 `NoToolDemo`：不给工具时模型直接把 ER50-2700 答成"IP54（标准型）"（错的），
      给了工具才答对 IP65(手腕)/IP54(其它)。证明工具是模型获取私有知识的唯一通道，
      框架不提供知识、只提供调用工具的流程。
- [x] 3.5 Dify 低代码工作流 ✅ 2026-12-17
      **已部署 Dify 1.21.0**（docker compose，向量库用 qdrant 代替 weaviate——
      weaviate 镜像源 cr.weaviate.io 不可达）。模型用 DeepSeek 插件（deepseek-v4-flash），
      embedding 用 openai_api_compatible 插件指向本机 bge-m3。
      **接入**：把 RagServer 的 `/api/ask` 注册成 Dify 自定义工具（OpenAPI，`askManual`），
      agent-chat 应用实测能自主调用并答对「EC3-C 控制柜防护等级」（带页码）。
      **安装踩的三个坑**：① RagServer 要绑 0.0.0.0（容器访问的是宿主机网卡）；
      ② Dify 的 SSRF 防护要放行 `SSRF_PROXY_ALLOW_PRIVATE_IPS=192.168.65.254`；
      ③ api.defaults / qdrant.defaults 下载成了 0 字节 + 要显式配 `CELERY_BROKER_URL`
      （后端 Celery 报 Connection refused，起初误判成 Redis 断了）。
      **对比实验**（同 38 题、同 bge-m3、同评测口径）：
        Dify 自带 RAG（默认切分 + 语义 top5，无精排）：Hit@1 76.3% / Hit@3 94.7% / Hit@5 94.7% / MRR 0.851，~48ms
        我们的 RAG（章节切分 + 精排）：            Hit@1 71.1% / Hit@3 94.7% / Hit@5 100% / MRR 0.832，~6.0s
      **修正之前的结论**：「不能依赖 Dify 的 RAG」说得太满——Dify 默认切分的 Hit@1 反而略高。
      自建价值在可控（切分/精排/拒答/实体校验），但本次实测里可控性还没转化成可量化优势。
      详见 `doc/eval/dify-vs-ours-v1.md`。
- [x] 3.6 MCP 协议（写一个 Server）✅ 2026-12-13
      纯手写最小 MCP Server（`com.wuxi.ai.mcp.McpServer`，200 行）：
      JSON-RPC 2.0 over stdio，实现 initialize / tools/list / tools/call 三个核心方法。
      把第 2 层的检索能力暴露成标准工具，任何 MCP 客户端加一行配置就能接。
      `McpClientDemo` 用真实子进程跑完整会话验证通过（查到了 P23-24 的真实内容）。
      **关键踩坑**：stdio 模式下 stdout 被协议独占，所有日志必须走 stderr；
      `exec:java` 起子进程拿不到项目 classpath（在 Maven JVM 内跑），
      要用 `dependency:build-classpath` 固化路径后用真实命令行启动。
      **MCP 的价值**：N×M 的对接问题变成 N+M，工具方写一次，所有客户端可用。

**里程碑**：P3 质检报告生成 Agent

---

## 第 4 层｜工程化（分水岭）

- [x] 4.1 Eval 金标测试集（30–50 条）✅ 2026-12-15
      建 `doc/eval/golden-set-v1.json`：**46 题**，覆盖 7 类——
      参数 18 / 维护 14 / 安全 6 / 拒答 6 / 跨文档 2。
      每题标注「期望文档 + 可接受答案标记（多个）」，跨文档题用 markersByDoc。
      **65 个标记全部先跑 SQL 验证存在性**（踩过全角逗号「40，000」的坑）。
      写 `GoldenEvalDemo` 执行器：
        · 单文档题 → Hit@K / MRR
        · 跨文档题 → 单独统计覆盖率（**不能混进 Hit@K**，两个文档不可能同时排第一）
        · 拒答题 → 单独统计阈值拦截率
      **结果（38 道单文档检索题）：Hit@1 71.1%、Hit@3 94.7%、Hit@5 100%、MRR 0.832**
      **比原来 10 题的 90% 低——原评测集太小且太偏参数类，数字偏乐观。**
      拒答阈值拦截 3/6，另 3 个（SK-9999 / 库卡 / 股票代码）靠 prompt 约束兜底。
      平均检索耗时 6.0 秒/题。
- [x] 4.2 RAGAS 指标 + LLM-as-judge ✅ 2026-12-19
      `AnswerEvalDemo`：46 题跑 `RagService.ask` → 取实际喂给模型的完整上下文
      （`RagService.lastContext()`，sources 的 snippet 只有 160 字不够判忠实度）→
      DeepSeek 当裁判（temperature=0，JSON 输出）打三项分 + 规则项。
      **两轮结果**：faithfulness 0.997→1.000；answer_relevance 0.972→0.967；
      context_precision 0.480→0.490；标记命中 36/40→35/40；拒答 5/6→4/6。
      **同一套代码跑两遍数字就会漂**（生成温度 0.1，措辞/拒答写法会变）——
      评测要跑两次取均值，单次不可当精确值。
      **所有「失败」逐题核实：全是评测规则误报，答案本身都是对的**
        · ER50-M01：答案写对「40,000 小时 / 8 年」；标记是全角 `40，000`、`8年`
          （答案里是半角逗号和带空格）→ 字面匹配 miss
        · ER50-M04：步骤写对了；标记是「更换步骤」「4.4.3」，答案写「更换润滑脂的步骤」
        · ER50-M07：写对了；标记「电池更换」，答案写「更换电池」——词序反了
        · EC3-P03/P05：答案 150mm 是对的；金标只收 1.3m / 0.9m
          （手册 3.3.6 说前后左右 150mm、3.3.7 说前方 1.3m/两边 0.9m，两个都对）
        · X-01/X-04：其实正确拒答了（「资料中未提及…没有 SK-9999 / 库卡 的信息」），
          但 isPureRefusal 按 <40 字判纯拒答 → 被误判成「答了」
      **解读**：忠实/相关性近满分要打折（裁判与生成同一个模型，自评偏松，只能横比）；
      context_precision ~0.48 是真信号（5 条资料平均只有 2.4 条有用，和 Hit@5 100% 不矛盾）；
      规则判定比裁判脆 → 金标改 v2（多可接受答案、匹配前做全角半角/空格归一化）、
      拒答判定改语义、评测跑两次取均值。详见 `doc/eval/answer-eval-v1.md`。
- [x] 4.3 回归测试（改 prompt 自动跑）✅ 2026-12-19
      `scripts/regression.ps1`：跑 4.1（GoldenEvalDemo）+ 4.2（AnswerEvalDemo）→
      读 JSON → 对比 `doc/eval/baseline.json` → PASS / REGRESSION，退出码 0/1。
      基线 = 4.1 实测 + 4.2 两轮均值；**容忍度按两轮波动设定**（faith 0.997→1.000 等），
      避免小波动误报。支持 -SkipAnswer（只跑检索 ~5min）、-UseExisting（1 秒只比）、
      -UpdateBaseline。
      `GoldenEvalDemo` 新增结构化输出 `target/golden-eval.json`（原来只有打印）。
      验证：只比/全跑都是 PASS；临时把基线 hit1 改成 0.95 → **REGRESSION / exit 1** ✅。
      **局限**：还是手动触发（没接 CI，因为要本地 pgvector+bge-m3+reranker+DeepSeek key）；
      跑一次慢；换语料/题集必须重跑 -UpdateBaseline。详见 `doc/eval/regression.md`。
- [x] 4.4 可观测性（Langfuse）✅ 2026-12-19
      自托管 Langfuse v2（langfuse-db postgres + langfuse-server :3000）。
      初始化全走 API：注册 → NextAuth 登录 → tRPC `organizations.create` /
      `projects.create` / `apiKeys.create` 拿 publicKey/secretKey。
      Java 侧 `com.wuxi.ai.obs.LangfuseTracer`：**零新依赖**，用 Langfuse 的
      HTTP ingestion API（Basic 认证）+ JDK HttpClient + Jackson。
      `RagService.ask()` 每次问答上报一次 trace：3 个 span（embed/retrieval/rerank）
      + 1 个 generation（带 usage input/output token）。
      **实测**：EC3-C 防护等级 → trace 10.4s，其中 rerank 8.584s（82%）、
      embed 0.379s、retrieval 0.304s、llm 1.14s；generation usage in=1581 out=105。
      **踩坑**：JDK HttpClient 默认试 HTTP/2（h2c）→ Langfuse 直接断连
      （`HTTP/1.1 header parser received no bytes`），要强制 HTTP/1.1；
      tRPC 路由名要翻 source map（是 `organizations.create` 不是 `organization.create`）；
      v2 没有 `/api/health`。
      **开关**：LANGFUSE_HOST / PUBLIC_KEY / SECRET_KEY，没配 key 就不埋点；
      观测失败只打 stderr，不影响业务。详见 `doc/observability.md`。
- [x] 4.5 成本优化（语义缓存 / 模型分级路由）✅ 2026-12-19
      **语义缓存** `com.wuxi.ai.rag.SemanticCache`（内存、**阈值 0.99**、容量 200）：
      ask() 向量化后先查缓存，命中直接返回旧答案（cacheHit=true、tokens=0）。
      **第一版取 0.95，回归时实测把「控制柜上方…」和「两侧…」（相似度 0.9504）
      串成了同一题（问两侧答了 2m）→ 提到 0.99**，只命中标点/空白级微差。
      实测相似度：同题 1.0、加问号 0.9918~0.9959、ER50 重量去掉"是多少" 0.9665、
      J1 vs J2 = 0.9137、大修周期改写 0.8892、前面空间 vs 两侧 0.8711。
      实测：第 1 次 8409ms/1752 token → 第 2 次 132ms/0 token（快 60 倍）。
      **模型分级路由**（**默认关闭**）：topScore ≥ 0.7 → deepseek-flash，< 0.7 → deepseek-v4-pro。
      开启后 4.3 回归当场抓到回归：faithfulness 0.999→0.967（< 容忍度 0.969）。
      4 道低置信题答案只剩「[仅返回思考过程，正文被截断]」——deepseek-v4-pro 是推理模型，
      思考也占 maxTokens（原来 1200）。预算调到 4000 后恢复 3/4，EC3-P08 仍截断（思考就吃了 4000）。
      → **结论：按 topScore 路由到推理模型不可靠，默认关闭**；要开先控 reasoning effort /
      加预算 / 换非推理强模型，并先跑回归。
      开关：RAG_CACHE_ENABLED / RAG_CACHE_THRESHOLD(0.99) / RAG_CACHE_SIZE /
      RAG_ROUTING(默认 off) / RAG_MODEL_CHEAP / RAG_MODEL_STRONG / RAG_STRONG_MAX_TOKENS(4000)。
      AskResponse 新增 cacheHit、model 字段；Langfuse metadata 也带 cacheHit。
      **关闭路由后重跑完整回归 → PASS**（faith 1.000 / rel 0.972 / prec 0.495 /
      marker 92.5% / 拒答 66.7%；检索侧不变）。
      **回归期间还踩了内存坑**：Dify 16 容器 + Langfuse + 两个模型进程，把 24GB 吃剩 2GB，
      reranker 报 not enough memory、JVM 原生 OOM 崩掉——停掉 Dify/Langfuse 释放 ~10GB 后才跑完。
      **局限**：缓存只在内存、无 TTL（换语料/改 prompt 必须清）；改写问法 0.89 会漏。
      详见 `doc/cost.md`。
- [x] 4.6 私有化部署（Ollama / vLLM / 量化）✅ 2026-12-19
      **落地：llama.cpp（b13494, CPU 26MB）+ Qwen2.5-3B-Instruct Q4_K_M（GGUF 2GB）**，端口 8003。
      Ollama 安装包 1.98GB 下载难 + Docker 镜像 4 个源全失败；vLLM 不支持 Windows → 选 llama.cpp。
      启动：`llama-server.exe -m <gguf> --host 127.0.0.1 --port 8003 -c 4096 -t 8`（4 秒就绪）。
      `llm.yaml` 新增 local provider；`LLM_DEFAULT=local` 切换，**不改代码**。
      **不设 DEEPSEEK_API_KEY 也能问答**（embedding/rerank 本来就在本地）。
      **质量（4.2 评测，裁判用云端 DeepSeek）**：faith 0.867（云端 1.000）、
      relevance 0.864（0.972）、标记命中 29/40（云端 37/40）、拒答 5/6；
      检索指标不变 → 差别全来自生成模型。
      **速度**：CPU ~15 tok/s；46 题平均 28.4 s/题（云端 ~6s）；LLM 18.7s vs 1.1s。
      **成本**：本地 token 0（电费约 ¥0.0003–0.001/次）；云端 flash 约 ¥0.002/次（官方价）。
      **坑**：发现系统代理 127.0.0.1:7897（GitHub 下载走它才通）；Docker WSL 崩（关代理+重启）；
      裁判 bug——`judge=service.llm()` 会跟着 LLM_DEFAULT 变成 local 3B → 全 0 分，
      改成显式 `resolve("deepseek")`。详见 `doc/private-deploy.md`。
      **容器化**：`deploy/docker/docker-compose.yml` 一次起 5 个服务
      （db/embed/rerank/llm/rag）；各地址改成环境变量可配 + LlmConfig 支持 `${VAR:-默认值}`；
      embed/rerank 服务加 `--host`；实测 `/api/ask` 29.7s → IP20（tokens 1766），
      合计内存约 3.8GB。详见 `doc/docker.md`。
- [ ] 4.7 安全（注入防护 / 脱敏 / 内容审核）

**里程碑**：断网环境单机跑通 P1，并报出准确率与单次成本

---

## 第 5 层｜交付能力

- [x] 5.1 前端（Vue3 + Vite + Element Plus）✅ 2026-12-19
      独立目录 `D:\AI学习\Demo\AiWeb`（与 `AiTest` 同级）。
      菜单：**知识库管理**（PDF 导入 / 文档列表 / 删除）、**小助手问答**
      （答案 + 置信度 + topScore + tokens + 引用来源）。
      后端新增：`GET /api/kb/documents`、`POST /api/kb/import`（multipart）、
      `DELETE /api/kb/documents/{id}`；`RagServer` 加了 CORS。
      导入流程复用 `RagIndexDemo`（解析→切分→抽图→表格 chunk→向量化→入库）。
      实测：41 页 PDF → 87 chunks / 66.7s；删除后 chunks 回到 465。
      上传的 PDF 存 `data/kb`（compose 挂到 `/app/data/kb`）。
      Vite dev 用 proxy `/api` → 8080。
- [ ] 5.2 Docker Compose 一键部署
- [ ] 5.3 企业微信 / 钉钉机器人集成
- [ ] 5.4 一页纸方案 PPT + 操作手册

---

## 非技术任务

- [x] N1 环境搭建（JDK 21 / IDEA / Git / VS Code）✅ 2026-11-21
- [x] N2 GitHub 公开仓库 + README ✅ 2026-11-21
- [~] N3 语雀知识库同步（doc/ → 语雀）
- [ ] N4 进度表每周更新
- [ ] N5 简历改造（3 个 AI 项目 + 量化指标）
  - [ ] N6 投递 30 家 + 记录反馈
- [ ] N7 第一个付费客户

---

## 技术债 / 待补

| 项 | 来源 | 优先级 |
|---|---|---|
| 自动重试循环 | 1.6 只做了判定 | 中 |
| **MCP 只有 stdio 传输** | 只能本机用；接 Dify（在容器里）或跨机器必须改成 HTTP 传输 | **高** |
| **服务地址硬编码 127.0.0.1** | 容器化部署、后端分离部署两种形态都做不了 | **高** |
| **表格结构丢失** | PDFBox 提取时表格被压平成一行，参数名与值粘连；「本体的防护等级」因此排到第 31 名 | **最高** |
| **评测集太小** | 只有 10 题，单题波动就影响 10 个百分点；且正确答案常有多处 | **高** |
| **章节归属漂移** | 部分标题被合并进正文，`isHeading` 认不出，导致 chunk 章节标错 | 高 |
| **排序错位** | 词汇重叠但答非所问的段落排在正确答案前 | 高（2.7 解决） |
| 无相似度阈值 | 现在靠 prompt 拒答，不是靠分数 | 中（2.8 解决） |
| PgVectorStore 单连接 | 非线程安全，`ask()` 用 synchronized 兜底 | 中 |
| 切分规则未配置化 | 正则写死在 `TextCleaner`，换厂商手册要改代码而非改配置 | 中 |
| 智谱 / Kimi 实测 | 只有配置没有 key | 低 |
| 会话状态持久化 | 现在每次都是新对话 | 低 |
| Token 估算精度 | 现在按字数粗算 | 低 |

---

## 更新规则

1. 完成一项 → 把 `[ ]` 改成 `[x]`，补日期
2. 开始一项 → 改成 `[~]`
3. 放弃/暂缓 → 改成 `[-]` 并写原因
4. **每次更新后同步改「进度总览」的数字**
5. 提交信息格式：`feat: 完成 1.3 结构化输出`

---

## 变更记录

| 日期 | 变更 |
|---|---|
| 2026-11-21 | 建立清单，第 1 层 3/7 已完成 |
| 2026-11-21 | 完成 1.3 结构化输出，第 1 层 4/7 |
| 2026-11-22 | 完成 1.4 Function Calling，第 1 层 5/7 |
| 2026-11-22 | 完成 1.2 参数控制（top_p/stop），第 1 层 6/7 |
| 2026-11-22 | 完成 1.7 Prompt 与上下文，**第 1 层 7/7 满格** |
| 2026-11-25 | 完成 2.1–2.3 解析/清洗/切分，第 2 层 3/8 |
| 2026-11-26 | 完成 2.4–2.5 Embedding（bge-m3 本地）+ pgvector，212 chunk 入库，第 2 层 5/8 |
| 2026-11-26 | 新增 `com.wuxi.ai.web` 层：RAG 问答页，端到端可交互（检索→生成→引用） |
| 2026-11-26 | 新增向量语义地图工具（t-SNE 降维 + 近邻连线 + 检索回放），用于验证切分/排序质量 |
| 2026-12-06 | 完成 2.6 混合检索 + 评测工具（`RagEvalDemo`），建立可信基线 80%/0.850，第 2 层 6/8 |
| 2026-12-06 | 修复 `Chunker` 跨节重叠 bug（注释写"仅同节内"，代码未实现），chunk 212→157，指标持平 |
| 2026-12-06 | 评测方法三次修正：单标记→多标记→文档+内容双重校验（前两版结论都是错的） |
| 2026-12-06 | 下载并验证 `bge-reranker-v2-m3`（本地 CPU，137ms/对），为 2.7 准备 |
| 2026-12-06 | 表格结构重建（坐标法）+ 2.7 精排接入，**Hit@1 80%→90%，Hit@3 90%→100%，MRR 0.850→0.950** |
| 2026-12-06 | 发现「小 chunk 提升召回但破坏排序」：必须配精排，且召回池宜小（10 而非 20） |
| 2026-12-06 | 前端展示两阶段分数（精排分 + 召回相似度）、动态读取知识库规模、支持 `?q=` 直接提问 |
| 2026-12-06 | 完成 2.8 拒答（阈值 0.15 + prompt 双防线）+ 引用校验 + 置信度，**第 2 层 8/8 满格** |
| 2026-12-10 | 完成 3.1–3.3：手写 Agent 循环（`SearchManualTool` + `AgentDemo`）、五道护栏（`AgentRunner`），第 3 层 3/6 |
| 2026-12-10 | 实测发现「分数无法验证实体存在」：问 SK-9999 时工具误报 found:true（0.501），加硬 token 字面校验修复 |
| 2026-12-10 | 完成 3.4：LangChain4j 版 Agent + 动态代理机制剖析 + 有无工具对照实验，第 3 层 4/6 |
| 2026-12-13 | 完成 3.6 MCP Server（stdio JSON-RPC），并用 `McpClientDemo` 跑通完整会话 |
| 2026-12-13 | **MCP 已接入 DSH**：装配置型插件后新增工具 `mcp__efort__search_manual`，在对话里实际查到了手册内容 |
| 2026-12-13 | 3.5 Dify 暂缓（Docker Hub 数据流不通，nginx 50MB 也拉不动），概念已掌握 |
| 2026-12-15 | 完成 4.1：46 题金标评测集 + 执行器，Hit@1 71.1% / Hit@5 100% / MRR 0.832（38 道单文档题） |
| 2026-12-17 | 完成 3.5：Dify 1.21.0 部署 + 把 RagServer 注册成自定义工具（agent 实测） + 自建 RAG vs Dify 自带 RAG 对比实验；第 3 层 6/6 |
| 2026-12-19 | 完成 4.2：答案级评测（LLM-as-judge）——忠实度 0.997 / 相关性 0.972 / 上下文精度 0.480；5 个「失败」全是评测规则误报 |
| 2026-12-19 | 完成 4.3：回归测试脚本 + 基线 + 容忍度；PASS/REGRESSION 双向验证通过 |
| 2026-12-19 | 完成 4.4：Langfuse v2 自托管 + Java HTTP ingestion 埋点（0 新依赖）；trace/span/generation 实测打点成功 |
| 2026-12-19 | 完成 4.5：语义缓存（阈值 0.99，命中 8409ms→132ms/0 token）+ 模型分级路由（回归抓到推理模型截断问题，最终默认关闭）；回归 PASS |
| 2026-12-19 | 完成 4.6：llama.cpp + Qwen2.5-3B Q4 本地部署（不设 API key 可跑）；faith 0.867 vs 云端 1.000、28.4s/题 |
| 2026-12-19 | 新增本地大模型纯聊天页 `/chat`（直连 llama-server :8003，SSE 流式、多轮、可调参数） |
| 2026-12-19 | 容器化：docker compose 5 服务（db/embed/rerank/llm/rag）+ 3 个 Dockerfile；地址可配；实测 `/api/ask` 通 |
| 2026-12-19 | 5.1 前端（Vue3）：知识库管理（PDF 导入/删除）+ 小助手问答；后端新增 `/api/kb/*` |
| 2026-12-19 | 后端重构：分层（controller/service/repository/model）+ 32 个 demo 移到 src/test/java；构建/测试通过；详见 `doc/architecture.md` |
| 2026-12-19 | 再梳理：新增 `Application` 入口 + `web`（ApiServer/HttpSupport）；controller 拆成 Ask/Kb/Health/Page 四个；删除 `RagServer` |
| 2026-12-19 | controller 改成 REST 风格：web.Router（方法+路径匹配、`{id}` 路径参数、404/405）；KbController 拆成 list/delete/importPdf 三个方法 |
| 2026-12-19 | 迁移 **Spring Boot 3.4.2**：`@RestController`/`@GetMapping`/`@PostMapping`/`@DeleteMapping`、`@RequestBody`、`@PathVariable`、`MultipartFile`；手写 web 包删除；静态页移 static；application.yml；可执行 jar；容器改 `java -jar` |
| 2026-12-19 | 镜像推送 Docker Hub（crazyjava）：rag / llm / python（embed+rerank 共用）/ db（pgvector 重打包）；新增 `docker-compose.images.yml`（客户只拉 crazyjava 命名空间即可） |
| 2026-12-19 | 前端容器化：nginx 镜像托管 Vue dist + `/api` 反代；compose 新增 `web`（5173→80）；镜像 `crazyjava/rag-local-web:1.0`；Vite dev server 停止 |

### 模型基准（2026-12-06 实测，CPU 推理）

| 模型 | 用途 | 大小 | 加载 | 耗时 |
|---|---|---|---|---|
| bge-m3 | 向量化（1024 维） | 2166 MB | 2.3 s | 4 条 / 396 ms |
| bge-reranker-v2-m3 | 精排 | 2166 MB | 3.2 s | **137 ms/对** |

Rerank 实测效果（问题：J1轴的最大动作范围是多少）：

| 候选 | 分数 |
|---|---|
| J1轴最大动作范围±180°… | **0.9971** |
| 性能参数 6 Axis 637kg | 0.0037 |
| **3.2.4 安装支架…**（向量检索排第 1 的错误项） | **0.0003** |

→ 召回 20 条约 2.7 秒，召回 10 条约 1.4 秒。实现时要注意这个延迟。
