# deploy/mcp-bundle —— DSH 的 MCP 接入插件

把本项目的 MCP Server 接入 DeepSeek Harness 的配置型插件。

## 安装

```powershell
# 在 DSH 里执行（或让 Agent 执行）
plugin_manager action=install_bundle target="<本目录绝对路径>"
```

装完之后会多出一个工具 `mcp__efort__search_manual`。

## 前提

三个服务必须运行，否则工具调用失败：

| 服务 | 地址 |
|---|---|
| pgvector | `localhost:5433` |
| bge-m3 | `localhost:8001` |
| bge-reranker | `localhost:8002` |

## 它是怎么启动的

插件配置里写的是：

```yaml
command: cmd
args: ['/c', 'D:\AI学习\Demo\AiTest\mcp-server.bat']
```

DSH 的 MCP 客户端会在启动时 fork 这个命令，
通过 stdin/stdout 与 Java 进程交换 JSON-RPC 消息。

`mcp-server.bat` 用 `%~dp0` 解析自身目录，所以工作目录无关。

## 如果项目路径变了

改 `cordis.patch.yml` 里的 `args`，然后重新安装。
