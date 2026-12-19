# 后端分层结构（Spring Boot）

> Spring Boot 3.4.2 + Java 21。controller 用注解写，功能与之前手写 HttpServer 完全一致。

## 包结构

```
com.wuxi.ai
├── Application.java              @SpringBootApplication 启动类
│
├── controller/                   控制器层（注解路由）
│   ├── AskController.java         @PostMapping("/api/ask")
│   ├── KbController.java          @GetMapping/@DeleteMapping/@PostMapping("/api/kb/**")
│   ├── HealthController.java      @GetMapping("/api/health")
│   ├── PageController.java        @Controller：GET /chat → static/llm-chat.html
│   └── GlobalExceptionHandler.java  @RestControllerAdvice：IllegalArgumentException → 400
│
├── config/
│   └── WebConfig.java             CORS（/api/** 允许跨域）
│
├── service/                      业务层（@Service，构造器注入）
│   ├── RagService.java
│   └── KbService.java
│
├── repository/                   数据访问层
│   └── PgVectorStore.java
│
├── model/                        数据模型（record）
│   ├── AskRequest.java            POST /api/ask 的请求体
│   ├── AskResponse.java
│   ├── Source.java
│   ├── Chunk.java
│   ├── Page.java
│   └── SourceDocument.java
│
├── rag/  llm/  obs/  mcp/        基础设施 / 集成
```

## 接口（看 controller 就够）

| 方法 | 路径 | 注解 | 方法 |
|---|---|---|---|
| POST | `/api/ask` | `@PostMapping` + `@RequestBody` | `AskController.ask` |
| GET | `/api/health` | `@GetMapping` | `HealthController.health` |
| GET | `/api/kb/documents` | `@GetMapping` | `KbController.list` |
| DELETE | `/api/kb/documents/{id}` | `@DeleteMapping` + `@PathVariable` | `KbController.delete` |
| POST | `/api/kb/import` | `@PostMapping` + `@RequestParam("file") MultipartFile` | `KbController.importPdf` |
| GET | `/chat` | `@GetMapping`（PageController） | 返回 `static/llm-chat.html` |

静态页面：
- `src/main/resources/static/index.html` → Spring Boot 自动作为 `/` 欢迎页
- `src/main/resources/static/llm-chat.html` → `/chat` 由 `PageController` 返回

## 配置（`src/main/resources/application.yml`）

```yaml
server:
  port: 8080
spring:
  servlet:
    multipart:
      max-file-size: 100MB      # 手册 PDF 有几 MB，默认 1MB 不够
      max-request-size: 100MB
```

其它环境变量照旧：`EMBED_BASE_URL` / `RERANK_BASE_URL` / `PG_URL` / `PG_USER` /
`PG_PASSWORD` / `LOCAL_LLM_BASE_URL` / `LLM_DEFAULT`。

## 启动方式

```bash
# 开发
mvn spring-boot:run

# 打包
mvn -q -DskipTests package     # → target/app.jar（可执行，内嵌 Tomcat）
java -jar target/app.jar
```

- `pom.xml`：`spring-boot-starter-parent 3.4.2`、`spring-boot-starter-web`、`spring-boot-maven-plugin`
- Docker：`deploy/docker/rag/Dockerfile` 改成 `java -jar /app/app.jar`

## Demo / 评估代码（仍在 src/test/java）

```bash
mvn -q test-compile exec:java \
  -Dexec.mainClass=com.wuxi.ai.rag.GoldenEvalDemo \
  -Dexec.classpathScope=test
```

## 变更记录

| 之前 | 现在 |
|---|---|
| `web.ApiServer` + `web.Router` + `HttpServer` | Spring Boot（内嵌 Tomcat）+ `@RestController` 注解 |
| `web.Multipart` 手写解析 | `MultipartFile` |
| 手写 CORS / OPTIONS | `WebMvcConfigurer.addCorsMappings` |
| `mvn exec:java` 启动 | `mvn spring-boot:run` / `java -jar app.jar` |
