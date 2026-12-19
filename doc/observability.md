# 4.4 可观测性（Langfuse）

## 做了什么

| 部分 | 内容 |
|---|---|
| 自托管 Langfuse v2 | `langfuse-db`（postgres）+ `langfuse-server`（:3000） |
| 初始化 | 注册用户 → 建组织/项目/API key（全走 API，见下） |
| Java 埋点 | `com.wuxi.ai.obs.LangfuseTracer`，零新增依赖 |
| 接入点 | `RagService.ask()` 每次问答后上报一次 trace |
| 验证 | `ObsDemo` 跑一次 → Langfuse 里能看到 trace + 4 个 observation + token 用量 |

**为什么要做**：4.1/4.2 是"跑一批题看指标"，回答的是**「平均水平怎么样」**。
可观测性回答的是**「这一次为什么慢/为什么答错」**——线上排查靠它。

## 部署

```powershell
# 数据库
docker network create langfuse-net
docker run -d --name langfuse-db --network langfuse-net \
  -e POSTGRES_PASSWORD=postgres -e POSTGRES_USER=postgres -e POSTGRES_DB=langfuse \
  postgres:15-alpine

# Langfuse
docker run -d --name langfuse-server --network langfuse-net -p 3000:3000 \
  -e DATABASE_URL=postgresql://postgres:postgres@langfuse-db:5432/langfuse \
  -e NEXTAUTH_SECRET=<随机> -e SALT=<随机> -e ENCRYPTION_KEY=<64位hex> \
  -e NEXTAUTH_URL=http://localhost:3000 -e TELEMETRY_ENABLED=false \
  langfuse/langfuse:2
```

**注意**：数据存在容器内的 postgres 里——要持久化得给 `-v` 加卷。

## 初始化（没人告诉你这个流程，踩了半天）

1. 注册：`POST /api/auth/signup` `{"name","email","password"}`
2. 登录：NextAuth credentials 流程（先 `GET /api/auth/csrf` 拿 csrfToken，
   再 `POST /api/auth/callback/credentials`，拿 `next-auth.session-token` cookie）
3. 建组织：`POST /api/trpc/organizations.create` `{"json":{"name":"efort-rag"}}`
4. 建项目：`POST /api/trpc/projects.create` `{"json":{"name":"efort-rag","orgId":"..."}}`
5. 建 key：`POST /api/trpc/apiKeys.create` `{"json":{"projectId":"...","note":"..."}}`
   → 返回 `publicKey` / `secretKey`（只显示一次）

**路由名要从 Langfuse 的 source map 里翻**——`appRouter` 里挂的是 `organizations` / `projects` / `apiKeys`，
所以路径是 `organizations.create` 而不是 `organization.create`。

## 上报结构

```
trace  rag.ask                    ← 一次问答
  ├─ span        embed            embedMs
  ├─ span        retrieval         searchMs
  ├─ span        rerank            rerankMs
  └─ generation  llm.answer        llmMs + usage(input/output/total tokens)
metadata: topScore / confidence / refused / answered / reranked / tokens / warning / sources
```

**用 HTTP ingestion API**（`POST /api/public/ingestion`，Basic 认证 = publicKey:secretKey）。
Langfuse 没有官方 Java SDK，但 ingestion 是纯 HTTP——JDK 的 `HttpClient` + 已有 Jackson 就够了。

## 实测（一次真实问答）

```
问题: EC3-C 控制柜的防护等级是多少
trace 时延 10.4s
  embed     0.379s
  retrieval 0.304s
  rerank    8.584s   ← 82% 耗时在这
  llm       1.140s   usage in=1581 out=105
```

**一眼看出瓶颈在精排（CPU 推理）——这就是可观测性的价值。**

## 踩的坑

| 坑 | 原因 | 修法 |
|---|---|---|
| `HTTP/1.1 header parser received no bytes` | JDK HttpClient 默认尝试 HTTP/2（h2c 升级），Next.js 不认，直接断连 | `HttpClient.Version.HTTP_1_1` |
| 找不到组织/项目创建接口 | 文档里没有 tRPC 路由名 | 翻 `.js.map` 里的 `appRouter` 定义 |
| `/api/health` 404 | v2 没有这个路由 | 首页 200 即可 |
| 镜像拉取慢 | Docker Hub 不稳 | 走 `docker.m.daocloud.io` |

## 开关

环境变量（**不写死在代码里**）：

```
LANGFUSE_HOST          默认 http://localhost:3000
LANGFUSE_PUBLIC_KEY    pk-lf-...
LANGFUSE_SECRET_KEY    sk-lf-...
```

**没配 key → `fromEnv()` 返回 null → 完全不埋点**，其他机器不受影响。
观测失败只打印 stderr，**绝不影响业务返回**。

## 局限

- 只在 `RagService.ask()` 埋了点；MCP 工具、评测链路还没接
- **同步上报**（会多几毫秒），高并发时应改异步/批量
- 自托管的是 **v2**（旧版）；v3 需要 clickhouse + redis + minio，更重
- 没配模型价格，所以**成本视图是空的**（token 有，钱要另配）

## 下一步

- 把 MCP 工具（`SearchManualTool`）也接进 trace
- 配价格 → 成本看板
- 慢查询/错误告警
