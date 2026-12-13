@echo off
REM ============================================================
REM  Efort Manual MCP Server - launcher
REM
REM  An MCP client (Claude Desktop / Cursor / Cline) starts this
REM  script and talks JSON-RPC over stdio.
REM
REM  Prerequisites (must be running on this machine):
REM    pgvector     Docker, localhost:5433
REM    bge-m3       localhost:8001
REM    bge-reranker localhost:8002
REM
REM  NOTE: stdout is reserved for protocol messages.
REM        All diagnostics go to stderr.
REM ============================================================

setlocal
set "ROOT=%~dp0"
set "JAVA=D:\MySoftWare\jdk-21\bin\java.exe"

if not exist "%JAVA%" (
    echo [mcp] java not found: %JAVA% 1>&2
    exit /b 1
)

if not exist "%ROOT%target\classes\com\wuxi\ai\mcp\McpServer.class" (
    echo [mcp] classes not found. run: mvn compile 1>&2
    exit /b 1
)

if not exist "%ROOT%target\libs" (
    echo [mcp] libs not found. run: mvn dependency:copy-dependencies -DoutputDirectory=target/libs 1>&2
    exit /b 1
)

"%JAVA%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "%ROOT%target\classes;%ROOT%target\libs\*" com.wuxi.ai.mcp.McpServer

endlocal
