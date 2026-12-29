# VideoRec 在线演示部署包（`deploy` 分支）

这个分支只用于公开演示部署，源码和完整说明在 [`main` 分支](https://github.com/mario-ai-mrl/videorec)。

- `video-rec.jar`：由 `main` 的 `mvn -DskipTests package` 生成的可执行 jar，包含推荐前台静态页面。
- `data/`：从 MovieLens 1M 生成的紧凑 H2 数据库（56.9 MB）与 `manifest.json`，只保留推荐演示所需的表；`rec_log` 已清空。原始 CSV 不进仓库。
- `Dockerfile`：Java 21 JRE 运行时，按 512 MB 容器调低堆/线程上限；启动时禁用 CSV 重新导入，使用 `manifest.json` 的演示时钟。
- 监听端口来自 `PORT`（默认 `10000`）；健康检查：`GET /api/v1/health`。

本地验证：

```bash
docker build -t videorec-demo .
docker run --rm -p 10000:10000 videorec-demo
# 打开 http://localhost:10000/
```

线上部署到 Render 免费 Web Service（0.1 CPU / 512 MB）时，Branch 选 `deploy`，Language 选 Docker，Health Check Path 填 `/api/v1/health`。免费实例闲置 15 分钟后休眠，首次请求需要约 1 分钟唤醒；容器文件系统是临时的，重新部署或重启后演示数据恢复初始状态。

> 演示仅用于作品集展示：数据为 MovieLens 1M 的派生结果；没有鉴权与个性化隐私保护，不要提交真实用户数据。
