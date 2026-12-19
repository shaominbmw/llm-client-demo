# 前端 nginx 镜像（Vue 构建产物 + /api 反代到 rag 容器）
#
# 构建前：
#   在 AiWeb 目录：pnpm build   → dist/
#   复制 dist → deploy/docker/web/dist
FROM docker.m.daocloud.io/library/nginx:alpine

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY dist/ /usr/share/nginx/html/

EXPOSE 80
