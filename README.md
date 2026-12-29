# VideoRec

**VideoRec v0.1** 是一个从零实现、单机可运行的短视频推荐系统 MVP。它把一条完整推荐链路真正跑起来：MovieLens 1M 离线准备 → H2 持久化 → 4 路召回 → 并行调用与超时 → 配额融合 → 规则排序 → 过滤/打散 → 热门兜底 → 行为上报与请求日志 → 可复现基准。

> 当前状态：**可运行、可测试、可复现的 v0.1 MVP（后端 API + 原生静态推荐前台；无真实视频流）**。本文所有“实测”均来自本机真实运行；未实现的能力在[实现 vs 计划](#实现-vs-计划未实现项)中单列，不冒充已实现。

> **在线演示（2026-12-29 上线）**：<https://mario-videorec.onrender.com/>。部署在 Render 免费实例（0.1 CPU / 512 MB RAM；闲置约 15 分钟后休眠，下次访问需约 50 秒唤醒）；部署包在 `deploy` 分支。演示库为 MovieLens 1M 生成的 56.9 MB 紧凑 H2 快照（`rec_log` 已清空），容器重启后数据恢复初始状态。免费 CPU 上 `tag` / `new` 召回偶尔超过 80 ms 会按设计超时降级，未超时时 4 路正常。

- 版本：`0.1.0`
- 技术栈：Java 17 language level（实际构建用 JDK 21.0.10）、Spring Boot 3.3.5、Maven 3.9.9、H2 2.2.224（MySQL 兼容模式）、JUnit 5 + MockMvc；前台为原生 HTML/CSS/JS（零构建、零第三方运行时依赖）
- 默认端口：`8080`
- 详细实测与局限：[docs/RESULTS.md](docs/RESULTS.md)
- 学习指南（中文注释版源码导读）：[docs/LEARNING.md](docs/LEARNING.md)

---

## 实测结果摘要

| 验证 | 命令 | 真实结果 |
| --- | --- | --- |
| 自动化测试 | `mvn test` | **52/52 通过**（31 单元 + 21 MockMvc 集成；0 failed / 0 error / 0 skipped） |
| 前台联调 | Headless Edge（CDP，1440 桌面 + 390 移动） | **按 ID 状态恢复 57/57 + 旧功能回归 57/57**；所有 `/api` 请求均返回 2xx，行为 2/3/4/5/6 均 accepted，0 未捕获异常 / 0 控制台错误 |
| 目标压测 · 第 1 轮 | `benchmark.py --rate 1000 --concurrency 64 --duration 30 --warmup 8`（seed 20261223） | **999.9 QPS**，P99 **12.65 ms**，错误率 0%，30,000 请求 |
| 目标压测 · 第 2 轮 | 同上（seed 20261224） | **1000.0 QPS**，P99 **6.40 ms**，错误率 0%，30,000 请求 |
| 闭环容量补测 | `benchmark.py --rate 0 --concurrency 32 --duration 20 --warmup 5` | **2603.2 QPS**，P99 51.03 ms，错误率 0%，52,093 请求 |
| 200 用户在线回放 | `eval_replay.py --users 200 --seed 42` | 0 错误 / 0 兜底；主召回占比 hot 41.9%、itemcf 26.3%、tag 26.3%、new 5.5%；平均每用户 7.75 个类目 |

- 目标（1000 QPS、P99 < 150 ms）在这台开发机上两轮固定速率压测均达到；这是 **localhost、单实例、仅 `GET /api/v1/recommend` 的短时实测**，不是生产容量承诺。同机还有其他进程，机器并非独占；P99.9 / max 与原始 JSON 见 [docs/RESULTS.md](docs/RESULTS.md)。
- 两轮之间的差别（P99 12.65 ms vs 6.40 ms，max 479.92 ms vs 45.72 ms）说明本机实测存在抖动；不构成 SLA。

---

## 架构

```text
              离线（一次性）                         运行时（每次请求）
 ┌─────────────────────────────────┐   ┌──────────────────────────────────────────────┐
 │ MovieLens 1M (只读，不提交)       │   │ GET /api/v1/recommend                        │
 │   ↓ scripts/prepare_data.py      │   │   RecommendController → RecommendService     │
 │ .local/*.csv + manifest.json     │   │     ├─ 参数校验 / 读取历史 & 近 7 天已看 (H2)  │
 └──────────────┬──────────────────┘   │     ├─ RecallOrchestrator                    │
                │ DataBootstrap       │     │    hot 30% │ itemcf 40% │ tag 20% │ new 10%│
                ▼                     │     │    CompletableFuture 并行 · 单路 20ms 超时   │
   H2（file，MySQL 模式） + InMemoryStore│     │    总预算 120ms · 有界线程池 32 线程/队列 2000│
   （启动时导入 1,000,209 条行为）        │     ├─ QuotaFuser（配额 60/80/40/20）去重取最高│
                                        │     ├─ RankingService（v1 规则打分）          │
 POST /api/v1/action/report             │     ├─ RerankService（已看过滤/去重/限流/打散）│
   ActionService → user_action (H2)     │     ├─ FallbackService（热门 Top200 兜底）     │
   （下一次推荐实时读到上报）             │     └─ rec_log 落 H2 → 响应（含 trace/requestId）│
                                        └──────────────────────────────────────────────┘
```

- **进程内只读视图**：`InMemoryStore` 在启动时加载视频元数据、ItemCF 相似度、热门榜；只读并发安全。H2 负责持久化：种子数据（用户/视频/行为/相似度/热门）和运行时数据（上报、请求日志）。
- **4 路召回全部真实实现**，结果经 `QuotaFuser` 合并去重；每路返回来源、分数、可解释 `reason`。
- **本地运行无 Redis / 无 MySQL 服务 / 无 Docker 依赖**：用 H2 file + 进程内缓存替代，详见“实现 vs 计划”；Docker 部署包单独放在 `deploy` 分支。

---

## Quick start（无 Docker）

前置：JDK 17+（实测 21.0.10）、Maven 3.9+、Python 3.9+（仅数据准备 / 基准用；准备脚本需要 `numpy` 和 `scipy`）。以下命令在 `videorec/` 目录执行。

### 1. 生成演示数据（一次性）

```bash
python -m pip install numpy scipy        # 如已安装可跳过
python scripts/prepare_data.py --reference-time 2026-12-23T12:00:00Z
```

- 默认从 `<workspace>/.tmp-dataset/ml-1m/` 读取，输出到 `videorec/.local/`（**已 gitignore**，原始 MovieLens 数据也不会被复制进仓库）。可用 `--ml-dir`、`--out-dir` 指定其他位置。
- 固定 `--reference-time` 后输出是确定性的（同一输入/seed/reference-time 字节级一致；manifest 内记录每个文件的 SHA-256）。本仓库文档与基准使用的 `referenceTime` 是 `2026-12-23T12:00:00Z`（epoch `1798027200`）。不传时默认取当前 UTC（截到整点），热榜/新内容/已看窗口会随“现在”变化。
- 数据准备不需要启动服务；需要 JDK 的只有应用和测试。`mvn test` **不依赖** MovieLens 或 `.local/`（使用下面第 2 步的 fixture）。

### 2. 运行测试（不依赖原始数据集）

```bash
mvn test
```

预期：`Tests run: 52, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`（本机约 8 秒）。集成测试使用 `src/test/resources/fixture/`（30 条视频 / 7 个用户 / 40 条行为 / 110 条相似关系的独立夹具，内存 H2，固定时钟 `2027-01-15T08:00:00Z`），不读取 `.local/`。

### 3. 打包并启动

```bash
mvn -DskipTests package
java -jar target/videorec-0.1.0.jar --videorec.data-dir=.local
```

启动日志会打印导入进度；本机首次导入 `1,000,209` 条行为的启动耗时约为 **13.3 秒**（用户 80 ms、视频 44 ms、行为 13.3 s、相似度 316 ms），完成后端口 `8080` 就绪。等健康检查返回 `UP` 后再压测/调用。H2 文件在 `.local/db/videorec.mv.db`，重复启动会复用已有表（不会重复导入；要干净重建可删除 `.local/db/`）。

启动后浏览器打开 **<http://127.0.0.1:8080/>** 即可看到推荐前台。静态页面已经打进 jar，不需要 Node 构建，也不需要另外启动前端服务。

#### 在 IDEA 里启动前台

项目自带共享运行配置 `.run/VideoRec Frontend.run.xml`（显示名为 **VideoRec 前台**）。在 IDEA 右上角的运行配置下拉框中选中它并点击 Run 即可：它会构建并启动同一个 Spring Boot 应用，等 `8080` 端口就绪后自动用默认浏览器打开 `http://localhost:8080/`。

前台没有单独的 npm 命令或前端进程，页面由 Spring Boot 直接托管；原有的 `VideoRecApplication` 配置也能打开前台，只是不会自动拉起浏览器。同一个 `8080` 端口同时只能运行一个实例，重新启动前先停掉正在运行的配置。

### 4. 冒烟请求（另开一个终端）

```bash
curl "http://127.0.0.1:8080/api/v1/health"
curl "http://127.0.0.1:8080/api/v1/recommend?userId=1&count=20&scene=home&device=web"
curl -X POST "http://127.0.0.1:8080/api/v1/action/report" \
  -H "Content-Type: application/json" \
  -d '{"userId":1,"videoId":2762,"actionType":5,"rating":5,"requestId":"<上一步响应里的 requestId>"}'
curl "http://127.0.0.1:8080/api/v1/rec/logs?userId=1&limit=5"
curl -I "http://127.0.0.1:8080/covers/2762.svg"
```

> Windows PowerShell 下 `curl` 可能是 `Invoke-WebRequest` 的别名，请用 `curl.exe` 或 `Invoke-RestMethod`；`-d` 的 JSON 单引号在 PowerShell 中不适用。若用 `mvn spring-boot:run`，可执行 `mvn spring-boot:run -Dspring-boot.run.arguments="--videorec.data-dir=.local"`。

---

## 公网部署（Docker，`deploy` 分支）

`main` 只保留源码与文档。`deploy` 分支额外包含 `Dockerfile`、由本分支源码构建的 `deploy/video-rec.jar`，以及从 MovieLens 1M 生成的 56.9 MB 紧凑 H2 演示库（`deploy/data`，`rec_log` 已清空；原始 CSV 不进仓库）。镜像按 512 MB 容器限制堆与 Tomcat 线程，启动时禁用 CSV 重新导入并读取 manifest 中的演示时钟。

```bash
git switch deploy
docker build -t videorec-demo .
docker run --rm -p 10000:10000 videorec-demo
# 打开 http://localhost:10000/
```

在 Render 上创建 Web Service 时选 Public Git Repository → `https://github.com/mario-ai-mrl/videorec`，Branch 选 `deploy`，Language 选 Docker，Region 选 Singapore，Health Check Path 填 `/api/v1/health`，Compute 选 Free（$0/月，0.1 CPU / 512 MB）。免费实例闲置 15 分钟后休眠，首次访问需约一分钟唤醒；容器文件系统是临时的，重启后演示数据恢复初始状态。

**线上实例（2026-12-29）**：服务名 `mario-videorec`，Service ID `srv-dcpq32fb9u1s738c3i1g`，区域 Singapore，Compute Free，`https://mario-videorec.onrender.com/`。Render 在创建免费服务时会弹出 Add Card（$1 临时授权，不是扣费）；添加支付方式后首次部署成功（构建 1m33s，应用启动 51.5s）。

免费 0.1 vCPU 实例额外设置了 `VIDEOREC_RECALL_CHANNEL_TIMEOUT_MS=80` 与 `VIDEOREC_RECALL_OVERALL_TIMEOUT_MS=250`，只用于让部署演示更常返回完整 4 路（本地基准仍为 20/120 ms）。4 路在预热后通常全部返回 `ok`；偶发超时会按原设计减少对应配额，`channelTrace` 会标明 `ok` / `timeout`，必要时使用热门兜底。

线上验收：`GET /` 200（`VideoRec · 私人放映单`）；`GET /api/v1/health` 为 `UP`（3,883 影片 / 6,040 用户 / 1,000,213 条行为 / 演示时钟 `2026-12-23T12:00:00Z`）；`GET /api/v1/recommend?userId=1&scene=home&device=web&count=20` 返回 20 条，预热后 4 路 `channelTrace` 均为 `ok`；Headless Edge 打开公网首页无 console error、无失败请求。

---

## 前台页面

打开 `http://127.0.0.1:8080/`，默认以观众 `1` 进入「私人放映单」，也可以直接打开 `/?userId=2` 或在右上角输入观众 ID 切换。页面由 Spring Boot 直接托管 `src/main/resources/static/`，已包含在可执行 jar 中。

- **推荐片单**：选片 Hero + 20 张推荐卡片。Hero 先展示首选影片；右侧「这次推荐怎么来的」读取真实响应中的 4 路 `channelTrace`（配额、候选、入选、耗时）以及 `requestId`、`costMs`、兜底状态和回退原因；页脚读取 `/api/v1/health` 展示片库量。
- **找片**：支持按片名/类目/作者搜索、类目 chip、按推荐顺序/综合分/片长排序、清除筛选；没有匹配项时给出空状态。
- **详情与模拟播放**：点片名打开详情弹窗；「播放预览」只打开一个**模拟播放器**——按时长推进进度条并支持暂停/继续/关闭清理，不请求视频流，没有真实画面和声音。
- **反馈闭环**：打开详情、播放预览、喜欢、收藏、看完会分别上报 `actionType` `2/3/5/6/4`，并带上当前推荐的 `requestId`；同类按钮会在 Hero、片单卡片和详情弹窗间同步状态。点击「重新推荐」会为同一观众发起新请求；已交互的影片按后端规则在下一轮避开。
- **状态持久化与我的记录**：页面启动或切换观众后调用 `GET /api/v1/action/state?userId=...`，按 `videoId` 把服务端已有的喜欢/收藏/看完状态恢复到 Hero、片单卡片和详情弹窗；刷新页面、关闭重开或切回同一观众仍保持，切换不同观众互不影响。右上角「我的记录」弹出该观众的服务端记录（按最近行为倒序、带喜欢/收藏/看完徽标与统计），记录可直接打开详情或进入模拟播放；加载、空状态、失败重试与手机单列滚动均已适配。
- **适配与无障碍**：桌面 4 列 → 平板 2 列 → 手机 1 列；390 px 宽度无横向滚动。语义化结构、可见焦点、带名称的控件、`prefers-reduced-motion` 都已处理。
- **零前端依赖**：`index.html` + `styles.css` + `app.js` + `favicon.svg`，无 npm 包、无 CDN、无第三方字体；封面全部来自后端已有的 `/covers/{videoId}.svg`（封面上的文字/配色由后端生成）。

---

## API

所有接口以 `/api/v1` 为前缀（封面除外）。`application.yml` 设置了 `spring.jackson.default-property-inclusion: non_null`：**值为 `null` 的字段在 JSON 中省略**（如成功时没有 `fallbackReason`，通道正常时没有 `error`），客户端按“字段不存在 == null”处理。错误响应统一为 `{"code": "...", "message": "..."}`。

### `GET /api/v1/recommend`

| 参数 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `userId` | 是 | — | long；必须为正整数 |
| `scene` | 否 | `home` | `home` / `related` / `search` / `push` |
| `device` | 否 | `web` | `web` / `ios` / `android` |
| `count` | 否 | `20` | 期望条数，`1..50`；超过上限或小于 1 → 400 `INVALID_COUNT` |

返回 `requestId`、`userId`、`scene`、`device`、`requestedCount`、`count`、`fallback`、`fallbackReason?`、`costMs`、`items[]`、`channelTrace[]`。以下是一次**真实**响应（`userId=1&count=2`，2026-12-23 本机完整数据，未改数值）：

```json
{
  "requestId": "req_my00xqoh_1u3cl",
  "userId": 1,
  "scene": "home",
  "device": "web",
  "requestedCount": 2,
  "count": 2,
  "fallback": false,
  "costMs": 4.47,
  "items": [
    {
      "position": 1,
      "videoId": 2762,
      "title": "Sixth Sense, The (1999)",
      "coverUrl": "/covers/2762.svg",
      "duration": 148,
      "score": 0.85,
      "recallChannel": "hot",
      "recallChannels": ["hot"],
      "reason": "近7天全站热门 · 第1名",
      "categoryId": 4,
      "categoryName": "惊悚",
      "authorId": 28,
      "authorName": "创作者028"
    },
    {
      "position": 2,
      "videoId": 3578,
      "title": "Gladiator (2000)",
      "coverUrl": "/covers/3578.svg",
      "duration": 422,
      "score": 0.7178,
      "recallChannel": "hot",
      "recallChannels": ["hot", "itemcf"],
      "reason": "近7天全站热门 · 第3名",
      "categoryId": 3,
      "categoryName": "动作",
      "authorId": 19,
      "authorName": "创作者019"
    }
  ],
  "channelTrace": [
    { "channel": "hot", "quota": 60, "candidates": 190, "selected": 60, "elapsedMs": 0.08, "timedOut": false, "status": "ok" },
    { "channel": "itemcf", "quota": 80, "candidates": 200, "selected": 80, "elapsedMs": 0.17, "timedOut": false, "status": "ok" },
    { "channel": "tag", "quota": 40, "candidates": 200, "selected": 40, "elapsedMs": 0.76, "timedOut": false, "status": "ok" },
    { "channel": "new", "quota": 20, "candidates": 200, "selected": 20, "elapsedMs": 0.15, "timedOut": false, "status": "ok" }
  ]
}
```

字段说明：

- `items[].position`：最终顺序（1 起）；`score`：v1 打分（保留 4 位小数）；`recallChannel`：主召回来源；`recallChannels`：所有召回到它的通道（去重后）；`reason`：对应主来源的可解释文案。
- `channelTrace[]`：每路的 `quota`（本请求配额）、`candidates`（召回原始条数）、`selected`（纳入融合的条数）、`elapsedMs`、`timedOut`、`status`（`ok` / `timeout` / `error` / `rejected` / `skipped`）、`error?`。用于解释“为什么是这个结果/哪一路超时了”。
- `fallback=true` 时 `fallbackReason` 取值见[兜底](#兜底)；`items[]` 的 `recallChannel(s)` 为 `fallback_hot`。`costMs` 是服务端从进入推荐到组装完响应的耗时（不含网络/序列化）。
- 返回的 `count` 可能小于 `requestedCount`（例如可推荐的目录不足，或 fallback 时可用视频不足）。正常情况下小于 50 的合法 `count` 均返回请求条数。
- 同一用户的请求不保证幂等（每次都会生成新的 `requestId` 并写一条 `rec_log`）；相同状态下的推荐结果由规则确定性决定（排序 tie-break 到 videoId）。

### `POST /api/v1/action/report`

上报一条用户行为，**同步写入 H2 的 `user_action`** 后返回。写入后，同一用户的**下一次** `/recommend` 会立刻读到这条行为（历史与近 7 天已看集合实时 SQL 查询）；运行中的离线 ItemCF/热门榜/新内容池不会因上报重算（见“实现 vs 计划”）。

请求体（`Content-Type: application/json`）：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `userId` | 是 | 必须已存在（否则 404 `USER_NOT_FOUND`） |
| `videoId` | 是 | 必须已存在（否则 404 `VIDEO_NOT_FOUND`） |
| `actionType` | 是 | `1` expose、`2` click、`3` play、`4` finish、`5` like、`6` favorite、`7` share |
| `rating` | 否 | `1..5`；不传为 null |
| `playDurationSec` | 否 | `>= 0`，默认 0 |
| `scene` | 否 | 默认 `home`；取值同上 |
| `device` | 否 | 默认 `web`；取值同上 |
| `requestId` | 否 | 归因的请求 ID，最长 64 字符；会写入 `user_action.request_id` |

响应（真实字段）：

```json
{"actionId": 41, "accepted": true, "userId": 7, "videoId": 4, "actionType": 5, "requestId": "req_my00m4lq_9uiso", "createTime": 1800000000}
```

（上面是测试夹具时钟下的真实示例；`createTime` 使用应用的演示时钟：默认冻结在 `manifest.referenceTime`，不是系统时间。）校验失败返回 400，用户/视频不存在返回 404，均不写库。**没有做幂等/去重**：同一 `requestId` 可以被多次上报，每次都会新增一行 `user_action`（`origin='report'`）。允许上报不存在的 `requestId`（记 NULL/原值，不做外键校验）。

### `GET /api/v1/action/state`

按观众 ID 读取持久的正反馈状态：只包含 `4 finish（看完）`、`5 like（喜欢）`、`6 favorite（收藏）`，不含点击/播放/曝光流水。`userId` 必填；缺少或类型不对返回 400（`BAD_REQUEST`），`<= 0` 返回 400 `INVALID_USER_ID`，用户不存在返回 404 `USER_NOT_FOUND`。POST 写入后立即可读取。

返回该用户所有有正反馈的视频，每个视频一条（不是每条行为一条）：`actionTypes` 是升序去重后的类型；`count` 是视频数；`items` 按 `lastActionTime` 倒序、再按 `videoId` 升序；`lastActionTime` 使用演示时钟。记录不限于近 7 天，因此即使视频已被推荐链路的“近 7 天已看”规则过滤掉，也仍会返回，供「我的记录」展示。

真实返回（2026-12-27 本机预览回归后 `userId=1` 的节选；此前用户 1 的种子状态为 45 条，回归新增一条看完后为 46 条）：

```json
{
  "userId": 1,
  "count": 46,
  "items": [
    {
      "videoId": 2762,
      "title": "Sixth Sense, The (1999)",
      "coverUrl": "/covers/2762.svg",
      "duration": 148,
      "categoryName": "惊悚",
      "authorName": "创作者028",
      "actionTypes": [4, 5],
      "lastActionTime": 1798027200
    }
  ]
}
```

### `GET /api/v1/rec/logs`

参数：`userId`（可选，过滤某用户）、`limit`（默认 20）。返回最近的推荐请求日志，按时间倒序：`{"count": n, "logs": [...]}`；每条 `log`：`requestId`, `userId`, `scene`, `device`, `itemCount`, `fallback`, `fallbackReason?`, `costMs`, `createTime`。成功返回的推荐请求（含 fallback 响应）各写一条 `rec_log`；参数校验失败（400）不写 `rec_log`。

### `GET /api/v1/health`

真实返回（完整数据）：

```json
{"status":"UP","service":"videorec","version":"0.1.0","clockEpochSeconds":1798027200,"clockIso":"2026-12-23T12:00:00Z","videos":3883,"users":6040,"actions":1000209,"hotVideos":200,"similarityRows":80106,"storage":"h2-file"}
```

`storage` 在默认 file 配置下为 `h2-file`，测试用内存库时为 `h2-mem`。`clockEpochSeconds` 是演示时钟（默认取 manifest 的 `referenceTime`，可用 `--videorec.clock.fixed-instant=...` 覆盖；无 manifest 时用系统 UTC）。

### `GET /covers/{videoId}.svg`

返回站内生成的 SVG 占位封面（按 id 决定渐变/文字，不依赖外部图片或盗链）；`coverUrl` 即指向它。

### 错误码

| HTTP | `code` 示例 | 触发 |
| --- | --- | --- |
| 400 | `INVALID_USER_ID`、`INVALID_VIDEO_ID`、`INVALID_ACTION_TYPE`、`INVALID_RATING`、`INVALID_PLAY_DURATION`、`INVALID_SCENE`、`INVALID_DEVICE`、`INVALID_REQUEST_ID`、`INVALID_COUNT` | 字段不合法 |
| 400 | `BAD_REQUEST` | 缺少必填 query 参数 / 参数类型不对 / 请求体缺失或非法 JSON / Content-Type 不支持 |
| 404 | `USER_NOT_FOUND`、`VIDEO_NOT_FOUND`、`NOT_FOUND` | 上报引用的实体不存在；路径不存在 |
| 405 | `METHOD_NOT_ALLOWED` | 方法不支持 |
| 500 | `INTERNAL_ERROR` | 未预期异常（推荐链路内部异常会被捕获并走 `internal_error` 兜底，不返回 500） |

---

## 推荐链路 v1

### 1. 召回（4 路，全部真实实现）

正反馈（用户兴趣/历史种子）= `actionType >= 4`（种子数据里 rating ≥ 4 映射为 finish/like）。行为权重：`1 expose 0.1`、`2 click 0.5`、`3 play 1.0`、`4 finish 2.0`、`5 like 3.0`、`6 favorite 4.0`、`7 share 3.0`。

| 通道 | 默认配额 | 候选来源与打分（实现） |
| --- | --- | --- |
| `hot` | 30% → 60 | 离线 7 天加权热榜 Top 200（`hot_videos.csv`）；`score = hotScore / maxHot ∈ (0,1]`；`reason` 含名次（如 `近7天全站热门 · 第1名`） |
| `itemcf` | 40% → 80 | 取用户最新 ≤ 20 条正反馈做种子，`seedWeight = actionWeight × 0.85^rank`；用离线 ItemCF 相似度（cosine，top-40 邻居）累加 `seedWeight × similarity`；排除种子自身、只保留可推荐视频；按最高分归一化；`reason` 为“相似内容”类 |
| `tag` | 20% → 40 | 取最近 ≤ 100 条正反馈按 `actionWeight × 0.97^rank` 加权累计标签偏好，取 Top 5 标签；视频得分 = 其标签（类目作为首标签）的偏好和，归一化 |
| `new` | 10% → 20 | 最近 14 天发布的可用视频；`score = 0.42 × 新鲜度(线性, 1 - age/window) + 0.18 × (playCount / maxPlayCount)`；上限约 0.6，保证能进入 10% 配额但很少挤掉强通道；`reason` 为“新鲜上架”类 |

- 配额由权重按最大余数法分配到 `pool-size=200`：默认 30/40/20/10 → `[60, 80, 40, 20]`。每路最多返回 `pool-size` 条候选。
- 通道实现为 `RecallChannel` 接口，`RecallOrchestrator` 统一收集；单个通道的查询/计算都在受限线程池内执行，`InMemoryStore` 只读，可并发。
- **向量召回未实现**，标为 planned（见下）。ItemCF 的相似度不是硬编码：由 `prepare_data.py` 从 MovieLens 正反馈离线算出（见[数据](#数据)章节；80,106 对）。

### 2. 并行与超时

- 4 路召回**一次性全部提交**到有界线程池（`executor-threads=32`，队列 `2000`，线程为 daemon）；随后按 `hot,itemcf,tag,new` 的顺序消费 `CompletableFuture`。
- 单路超时 `channel-timeout-ms=20`：某一路在截止时间未完成 → 记 `status=timeout`、`timedOut=true`，不阻塞其他路；该路的结果不参与融合。
- 整体截止 `overall-timeout-ms=120`：从提交时刻起算；若到期时仍有未消费完的通道 → 取消剩余 future、`RecallOrchestrator` 标记整体超时 → `RecommendService` 直接走兜底并设 `fallbackReason=overall_timeout`。
- 线程池拒绝（队列满）→ 该路 `status=rejected`，其余通道照常；若所有通道都失败/拒绝且无候选 → 兜底 `recall_error`。
- 单路慢/异常不会拖垮整条链路；`channelTrace` 会如实记录 `elapsedMs`、`status` 与 `error`。测试用可注入的故障通道覆盖了：单路慢（只丢该路）、整体超时、某路抛异常、全部失败。

### 3. 配额融合（`QuotaFuser`）

- 按配额顺序（hot → itemcf → tag → new）取各路前 N 条（N=quota；通道候选不足则少取）。
- 跨通道**去重**：同一个 videoId 只保留一条，`score` 取各来源最大值；主来源/`reason` 取“最高分那次”，同分时保留先生成/更靠前通道的来源；`channels` 记录**全部**命中来源（响应里的 `recallChannels`）。
- 不做剩余配额二次分配：某路候选不足时，融合池会小一些，但排序/重排仍可工作。

### 4. v1 规则排序（`RankingService`）

```text
finalScore = 0.60 × recallScore            # 融合后的召回分 [0,1]，多路取最高
           + 0.25 × hotNorm                # hotScore / maxHot；不在热榜为 0
           + 0.15 × freshness              # 0.5 ^ (max(0, now - publishTime) / (30天×86400))
```

- 过滤未知/下架（`status != 1`）或黑名单（`blacklisted = 1`）的视频（离线数据：79 下架、30 黑名单）。
- 排序：`finalScore` desc → `recallScore` desc → `hotNorm` desc → `videoId` asc（完全确定的 tie-break）。
- 权重、半衰期均可配置（见配置表）；`now` 用演示时钟，保证回放可复现。
- 这是**手工规则的 v1 排序，不是学习得到的 CTR 模型**；没有离线训练的排序模型。

### 5. 过滤 / 去重 / 打散（`RerankService`，按顺序）

1. **已看过滤**：该用户最近 7 天内 actionType ∈ {3,4,5,6,7} 的视频不出现（阈值可配）。
2. **标题归一化去重**：`trim → lowercase → 合并连续空白`后再去重，保留排序更靠前的一条。
3. **限流**：同作者最多 2 条、同类目最多 4 条（`max-per-author` / `max-per-category`）。
4. **窗口打散**：在剩余候选中看前 `diversity-window=3` 个“限额内可选”的，选与上一条最不同的：不同类目 + 不同作者得分 2，只差一项得 1，否则取第一个（并列保留分数顺序）；如果窗口内全被限额挡住，就向后找第一个还能取的。`maxConsecutiveSameCategory` 在 200 用户回放里实测为 4（同类目上限 4 条的自然结果）。
5. 输出最多 `count` 条前缀；截断后 `position` 重新从 1 编号。

默认参数下两个上限同时生效；测试覆盖了单独触发作者上限、单独触发类目上限、窗口打散改变顺序、以及“窗口内全被限额挡住时继续向后取”的边界。

### 6. 兜底（`FallbackService`）

以下情况返回 `fallback=true` 的**热门 Top200 兜底**：

| `fallbackReason` | 触发条件 |
| --- | --- |
| `missing_user` | `userId` 在用户表不存在 |
| `no_history` | 用户存在但没有正反馈（只有曝光/点击等）或没有任何行为 |
| `overall_timeout` | 召回整体 120 ms 截止到期 |
| `recall_error` | 所有通道都 error / rejected，且无候选 |
| `filtered_empty` | 召回/排序有候选，但重排后为空（例如全部被过滤/限额/去重掉） |
| `internal_error` | 推荐链路内部未预期异常（捕获后兜底，响应仍 200） |

兜底步骤（4 轮，按此顺序补到 `count`）：

1. 7 天热门榜（Top 200）中**未看过**的可用视频，`score = hotScore / maxHot`，`reason = 热门兜底 · 第N名`；
2. 其余（不在热榜的）可用视频按 `playCount` 降序，`score = 0.5 × playCount / maxPlayCount`，`reason = 热门兜底 · 高播放补位`；
3. 如果还没凑够且用户有已看记录：热榜中允许已看，`reason = 热门兜底 · 已看放宽 · 第N名`；
4. 最后用其余视频补位，`reason = 热门兜底 · 已看放宽 · 高播放补位`。

兜底也做可用性/标题去重，且**不承诺避开已看**（第 3/4 轮会带“已看放宽”标识）。因此“全部看完了”的用户仍能拿到内容；若整个目录可用视频不够，`count` 会小于请求值。夹具集成测试验证了 `filtered_empty`（30 条全看完）→ 兜底 20 条且含有“已看放宽”、`no_history`（只有点击）、`missing_user`、`overall_timeout` 等路径。

### 7. 日志与可解释性

- 每个成功响应写一条 `rec_log`：`request_id`（主键，`req_` 前缀）、`user_id`、`scene`、`device`、`items`（JSON）、`fallback`、`fallback_reason`、`cost_ms`、`channel_trace`（JSON）、`create_time`；`rec_log` 与 `user_action` 都在 H2 中。
- `user_action.request_id` 支持把上报行为归因到展示请求（调用方把 `/recommend` 的 `requestId` 回传即可；本 MVP 不做自动归因统计页面）。
- 响应里的 `channelTrace` 让每次结果可解释：每路配额/候选数/耗时/是否超时/错误。

---

## 数据

### 来源与许可

- 使用 **MovieLens 1M**（GroupLens Research，https://grouplens.org/datasets/movielens/1m/ ）。原始文件位于 `../.tmp-dataset/ml-1m/{users,movies,ratings}.dat`，**只读、不复制、不提交进仓库**。
- MovieLens 1M 自带 Usage License：仅可用于研究目的、不得声称 University of Minnesota/GroupLens 背书、再分发需另行许可、未经许可不得用于商业或收入用途。完整条款见你本地 `ml-1m/README`（官方 https://files.grouplens.org/datasets/movielens/ml-1m-README.txt ）；使用本仓库数据准备脚本即表示你同意该许可与引用要求（F. Maxwell Harper and Joseph A. Konstan. 2015. The MovieLens Datasets: History and Context. ACM TIST）。
- **代码**采用 MIT License（见 `LICENSE`）。MovieLens 数据不在 MIT 覆盖范围内：`main` 不分发数据文件，`deploy` 分支只附带在线演示用的派生快照，仍受原 Usage License 约束。
- 说明：电影标题/类型、用户、评分事实来自 MovieLens；**时间线、视频元数据（作者、时长、发布时间、播放/点赞数、标签文案）是脚本确定性合成的**，不是真实业务数据。

### `scripts/prepare_data.py` 做什么

1. 读取 MovieLens 1M（latin-1）；按第一类型映射 18 个中文类目并生成标签（所有类型 + 一个“氛围”标签）。
2. 用 `sha256(seed, key)` 的确定性流合成：作者（每类目 7 个作者）、时长（45–584s）、发布时间（10% 在最近 14 天，其余 14–730 天前）、`offlineRate=0.02`、`blacklistRate=0.01`、`playCount = (positiveRatings + 0.35*ratingCount) × (15..200) + 50`、`likeCount`。
3. **合成回放时间线**：原评分顺序保留，每个用户的行为间隔 12 小时重排，最新一条落在 `referenceTime` 前 0–24h；这样 7 天窗口、7 天热榜、14 天新内容在 2000 年的 MovieLens 上仍然有意义（时间戳是合成的）。
4. rating→action：`5→like(5)`、`4→finish(4)`、`3→play(3)`、`2→click(2)`、`1→expose(1)`。
5. ItemCF：二值正反馈（rating ≥ 4）上的 item-item cosine；每用户最多 80 条正向历史，top-40 邻居，共现 ≥ 5，相似度 ≥ 0.05。
6. 7 天加权热榜：窗口内 action 权重和，取 Top 200。
7. 输出 6 个 CSV + `manifest.json`（参数、计数、每文件 SHA-256、各列定义）。

**生成的 `.local/` 数据（2026-12-23T12:00:00Z 参考时间，seed 42；真实 manifest 计数）**：

| 项 | 数值 |
| --- | --- |
| 用户 / 视频 / 行为 / 评分 | 6,040 / 3,883 / 1,000,209 / 1,000,209 |
| 类目 / 下架 / 黑名单 | 18 / 79 / 30 |
| 正反馈（rating ≥ 4） | 575,281 |
| ItemCF 相似对 | 80,106（2,532 个视频有邻居，平均 20.63） |
| 7 天热榜 | 200 |
| 14 天内可用新视频 | 393 |
| 7 天窗口内行为 / 正反馈 | 81,639 / 48,215；平均每用户近期已看 11.28 条 |

- 已实测确定性：用相同参数重跑到临时目录，`manifest.json` 完全相等，6 个 CSV 的 SHA-256 全部一致。
- 文件：`users.csv`、`videos.csv`、`user_actions.csv`、`item_similarity.csv`、`hot_videos.csv`、`categories.csv` + `manifest.json`；全部在 `.local/`（`--out-dir` 可改），已被 `.gitignore`。
- `prepare_data.py --help` 可看 `--ml-dir`、`--out-dir`、`--seed`、`--reference-time`、`--recent-window-days`、`--new-window-days`、`--hot-limit`、`--itemcf-*`、`--action-spacing-hours` 等参数。
- 准备脚本本机全量运行约 3–4 秒（numpy/scipy 可用时）。

### 测试夹具（可提交）

`src/test/resources/fixture/` 由 `scripts/make_test_fixture.py` 生成：30 条视频、7 个用户、40 条行为、110 条相似关系、30 条热榜，参考时间 `2027-01-15T08:00:00Z`（epoch 1800000000）。`mvn test` 完全不依赖 `.local/`、MovieLens 或网络。夹具用户覆盖：有完整历史/已看、无历史、仅点击（无正反馈）、全看完（触发 `filtered_empty`）、只有旧正反馈、窗口边界、以及“上报一条正反馈后立即个性化”等场景。

### H2 表（MySQL 兼容模式）

`meta`、`category`、`app_user`、`video`、`user_action`、`rec_log`、`item_similarity`、`hot_video`（DDL 见 `src/main/resources/db/schema.sql`）。`DataBootstrap` 启动时通过 H2 `CSVREAD` 导入 `.local/*.csv`（若 manifest 不存在则记录 WARN 并保持空目录，不崩溃）；`app_user` 等按 `origin='seed'` 写入行为，运行时上报追加 `origin='report'`。所有时间戳为 epoch 秒。

---

## 配置

所有部署相关参数都在 `src/main/resources/application.yml` 的 `videorec.*` 下，并可由命令行覆盖（`--videorec.xxx=...`）。启动时 `VideoRecProperties` 会校验（例如配额 key 必须恰好是 `hot,itemcf,tag,new` 且顺序固定，权重 > 0，权重和 > 0）。

| 配置 | 默认 | 说明 |
| --- | --- | --- |
| `videorec.data-dir` | `.local` | 数据与 H2 文件目录（相对 `videorec/` 工作目录） |
| `videorec.default-count` / `max-count` | 20 / 50 | 默认返回数 / 上限 |
| `videorec.allowed-scenes` | home,related,search,push | 合法 scene |
| `videorec.allowed-devices` | web,ios,android | 合法 device |
| `videorec.clock.fixed-instant` | 空 | 空 → 用 manifest.referenceTime；可设 ISO-8601 固定时钟 |
| `videorec.recall.channel-timeout-ms` | 20 | 单路超时 |
| `videorec.recall.overall-timeout-ms` | 120 | 整体召回截止 |
| `videorec.recall.pool-size` | 200 | 每路最多候选 & 配额分配的基数 |
| `videorec.recall.quota` | hot .30 / itemcf .40 / tag .20 / new .10 | 配额权重（顺序固定） |
| `videorec.recall.executor-threads` / `executor-queue-capacity` | 32 / 2000 | 召回调用的有界线程池 |
| `videorec.ranking.recall-weight` / `hot-weight` / `freshness-weight` | 0.60 / 0.25 / 0.15 | v1 排序权重 |
| `videorec.ranking.freshness-half-life-days` | 30 | 新鲜度半衰期 |
| `videorec.rerank.watched-window-days` | 7 | 已看回看窗口 |
| `videorec.rerank.watched-action-types` | 3,4,5,6,7 | 计入“已看”的行为类型 |
| `videorec.rerank.max-per-author` / `max-per-category` | 2 / 4 | 同作者 / 同类目上限 |
| `videorec.rerank.diversity-window` | 3 | 打散窗口 |
| `videorec.itemcf.seed-limit` / `seed-decay` | 20 / 0.85 | ItemCF 种子数与衰减 |
| `videorec.tag.history-limit` / `history-decay` / `top-tags` | 100 / 0.97 / 5 | 标签画像参数 |
| `videorec.new-content.window-days` | 14 | 新内容窗口 |
| `videorec.new-content.freshness-weight` / `popularity-weight` | 0.42 / 0.18 | 新内容打分 |
| `videorec.bootstrap.enabled` | true | 启动导入开关 |
| `spring.datasource.url` | `jdbc:h2:file:./${videorec.data-dir}/db/videorec;MODE=MySQL;...` | H2 file，MySQL 模式；如 `data-dir` 为绝对路径需同步改 URL 为绝对路径（见 yml 注释） |
| `server.tomcat.threads.max` / `min-spare` | 200 / 20 | Tomcat 工作线程 |
| `spring.datasource.hikari.maximum-pool-size` | 24 | H2 连接池 |

> H2 URL 必须是相对 `./` 或绝对路径；若 `--videorec.data-dir` 指到绝对路径，请同时覆盖 `--spring.datasource.url=jdbc:h2:file:<abs>/db/videorec;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE`（README 的快速开始使用默认相对路径，无需额外配置）。

---

## 测试

```bash
mvn test
```

本机真实结果（2026-12-27，增补按 ID 状态接口后）：`mvn -q test` 退出码 0；`target/surefire-reports/TEST-*.xml` 汇总 **52 tests / 0 failures / 0 errors / 0 skipped**（7 个测试类耗时合计 6.521 s），其中 `RecommendApiIntegrationTest` 由 14 条增至 15 条。2026-12-23 的基线为 51 tests / 7.772 s，本次新增了 `GET /api/v1/action/state` 的契约、错误与上报后即时读取用例。

| 测试类 | 数量 | 覆盖重点 |
| --- | --- | --- |
| `QuotaFuserTest` | 9 | 最大余数配额、权重顺序、配额上限、跨路去重取最高、同分来源保留、来源记录、空通道/边界 |
| `RecallOrchestratorTest` | 6 | 4 路并行与顺序、单路超时不拖累其他、整体超时取消、异常/拒绝降级、trace 状态、耗时风险 |
| `RankingServiceTest` | 5 | 打分公式、新鲜度衰减与未来时间钳制、下架/黑名单过滤、tie-break、空输入 |
| `RerankServiceTest` | 8 | 已看过滤、标题归一化去重、作者上限、类目上限、窗口打散改变顺序、限额窗口穿透、少候选、count 截断 |
| `TitlesTest` | 3 | 标题规范化边界（大小写/空白/空串） |
| `RecommendApiIntegrationTest` | 15 | MockMvc + 夹具：默认/home 全 4 路、count 上限与边界、未知用户/无历史兜底、上报后下一次推荐立即生效、rec_log 归因、上报校验/404、health、封面、错误体、按 ID 读取喜欢/收藏/看完状态（4/5/6、排序计数、参数/404、上报后即时可见） |
| `TimeoutFallbackIntegrationTest` | 6 | 可注入故障通道：单路慢/整体超时/单路异常/全部失败/过滤为空兜底/已看放宽 |

- 测试用 `SpringBootTest` + `MockMvc`，H2 内存库（`jdbc:h2:mem:...;MODE=MySQL;DB_CLOSE_DELAY=-1`），`videorec.data-dir=src/test/resources/fixture`，测试内用独立 bean/配置注入慢通道或异常通道，不依赖时间或网络。
- 测试断言里包含真实语义：成功响应没有 `fallbackReason`（`non_null` 省略）；`fallback=true` 的 `recallChannel` 为 `fallback_hot`；`userId=1` 的已看为 `{1,2,5}`（夹具），`user4` 全看完触发 `filtered_empty` 且出现“已看放宽”；`user7` 上报 like 后下一次推荐变成非兜底并出现 itemcf 候选等。
- `mvn test` 在干净环境（只源码 + fixture；没有 `.local`、没有 MovieLens）通过；对源码/夹具的修改后可重复运行。
- 前台使用临时 Headless Edge（CDP）脚本做真实页面联调（脚本不随仓库提交，2026-12-27）：按 ID 状态持久化专项 **57/57** 通过（种子 45 条状态回填、页面 62 个按钮同步、喜欢/收藏后刷新仍在、记录弹窗/记录详情、跨观众隔离、390 移动无溢出；31 个 API 请求 2xx，行为 2/5/6 accepted，0 未捕获异常 / 0 控制台错误）；旧功能回归 **57/57** 通过（推荐、筛选、排序、详情、模拟播放、看完、重新推荐、切观众、错误提示与无障碍检查；15 个 API 请求 2xx，行为 2/3/4/5 accepted，0 未捕获异常 / 0 控制台错误）。专项脚本重启服务后首次填入基础数据，旧功能回归则在另一次全新启动上运行，两者互不污染。

---

## 基准与质量快照

脚本（仅 Python 标准库；驱动真实 HTTP Spring Boot 进程，Tomcat、召回/排序/重排与同步 H2 `rec_log` 写入都在测量路径内）：

```bash
# 目标：1000 QPS、P99 < 150ms，30 秒，64 并发（先 8 秒 warmup）
python scripts/benchmark.py --base-url http://127.0.0.1:8080 --rate 1000 \
  --concurrency 64 --duration 30 --warmup 8 --users 6040 --seed 20261223 \
  --target-qps 1000 --target-p99-ms 150 --output docs/benchmarks/recommend-1000qps-run1.json

# 闭环容量补测：32 并发下尽快发
python scripts/benchmark.py --base-url http://127.0.0.1:8080 --rate 0 \
  --concurrency 32 --duration 20 --warmup 5 --users 6040 --seed 20261223 \
  --output docs/benchmarks/recommend-closed-loop-c32.json

# 200 用户在线回放（渠道占比 / 类目与作者多样性 / 命中已有正反馈）
python scripts/eval_replay.py --users 200 --seed 42 --data-dir .local --output docs/replay-200.json
```

- `--rate > 0`：**开放环固定速率**。每个 worker 按绝对时间槽 `sleep` 到点再发，跟不上时不会自动降速（测得的 achieved QPS 会低于目标）；延迟从实际发出请求到收到完整响应计时。`--rate 0`：闭环，尽量压到最大。
- 环境、完整分位数、错误率、局限和原始结果解读见 **[docs/RESULTS.md](docs/RESULTS.md)**；原始 JSON 在 `docs/benchmarks/`；回放结果在 `docs/replay-200.json`。
- 200 用户回放是**行为合理性快照**，不是离线排序评估/CTR 指标：按 `random.Random(42)` 均匀抽 200 个用户、逐个请求 `count=20`（共 4,000 条）；统计主召回来源占比（hot 41.9%、itemcf 26.3%、tag 26.3%、new 5.5%，低占比的 `new` 是 10% 配额预期的结果）、平均去重后类目数 7.75、作者数 18.32、平均命中用户已有正反馈（rating≥4）4.36 条（177/200 用户至少命中 1 条）、0 兜底、0 错误。历史已看视频不在返回中（未直接统计到已看交集，但由过滤规则与测试保证）。**没有 held-out 点击/满意度数据，不声称 CTR 提升。**

---

## 目录结构

```text
videorec/
├── pom.xml                         Spring Boot 3.3.5 / Java 17 / H2 / JUnit5
├── README.md  LICENSE  .gitignore
├── docs/
│   ├── RESULTS.md                  压测环境/命令/结果/局限（真实数字）
│   ├── replay-200.json             200 用户回放原始结果
│   └── benchmarks/                 3 份 benchmark 原始 JSON
├── scripts/
│   ├── prepare_data.py             MovieLens 1M → .local CSV + manifest（确定性）
│   ├── make_test_fixture.py        生成可提交测试夹具
│   ├── benchmark.py                开放环固定速率 / 闭环基准（stdlib）
│   └── eval_replay.py              200 用户在线回放快照
├── src/main/java/com/videorec/
│   ├── config/      ClockConfig, VideoRecProperties
│   ├── data/        DataBootstrap, InMemoryStore, CatalogWarmer, BootstrapState
│   ├── domain/      Video, ActionType
│   ├── dto/         RecommendResponse, ActionReportRequest/Response, ...
│   ├── recall/      RecallChannel, HotRecallChannel, ItemCfRecallChannel,
│   │                TagRecallChannel, NewContentRecallChannel, RecallOrchestrator,
│   │                QuotaFuser, RecallRequest
│   ├── ranking/     RankingService, RerankService
│   ├── repo/        UserHistoryRepository, ActionRepository, ActionStateRepository, RecLogRepository
│   ├── service/     RecommendService, FallbackService, ActionService, RecLogService
│   ├── support/     ApiExceptionHandler, BadRequestException, NotFoundException, Titles
│   └── web/         RecommendController, ActionController, RecLogController,
│                    HealthController, CoverController
├── src/main/resources/
│   ├── application.yml
│   ├── db/schema.sql
│   └── static/                     推荐前台：index.html、styles.css、app.js、favicon.svg
├── src/test/java/com/videorec/     7 个测试类 + HttpJson 辅助（52 tests）
├── src/test/resources/fixture/     30 视频 / 7 用户 / 40 行为 的独立夹具
└── .local/                         运行期数据（gitignore；prepare_data.py 生成）
```

---

## 实现 vs 计划（未实现项）

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 4 路真实召回（hot / itemcf / tag / new） | ✅ 已实现 | 离线脚本产出的真实相似度/热榜；非硬编码 |
| `CompletableFuture` 并行 + 单路超时 + 整体截止 | ✅ 已实现 | 20ms / 120ms，可配；`channelTrace` 可观测；单测覆盖 |
| 配额融合（30/40/20/10）+ 去重取最高 + 来源记录 | ✅ 已实现 | `QuotaFuser` |
| v1 规则排序 + 近 7 天已看过滤 + 下架/黑名单 + 标题去重 + 作者/类目限额 + 窗口打散 | ✅ 已实现 | 权重/窗口/上限可配；单测 + 集成测试 |
| 空/新用户、无历史、超时、异常、过滤为空时 Top200 热门兜底 | ✅ 已实现 | `fallback` + `fallbackReason` + 已看放宽；6 类原因 |
| H2 持久化（8 张表）+ 启动导入 + 行为上报 + rec_log | ✅ 已实现 | H2 file（MySQL 模式）；上报同步写库；每请求一条日志 |
| 前台推荐页面 | ✅ 已实现（静态演示） | 原生 HTML/CSS/JS 单页；推荐、搜索筛选排序、详情、模拟播放、行为上报、按观众 ID 恢复状态与「我的记录」；无真实视频流 |
| JUnit + MockMvc 测试 / 可复现基准 / 200 用户回放 | ✅ 已实现 | 52 测试；3 次压测；见 RESULTS |
| Redis / 分布式缓存 | ❌ 未实现（planned） | 用进程内只读 `InMemoryStore` 替代；仅支持单实例，不能多副本共享 |
| MySQL | ❌ 未实现（planned） | 无 MySQL 服务/驱动；仅 H2 MySQL 兼容模式，SQL 未在 MySQL 上验证 |
| 向量召回 / embedding 检索 | ❌ 未实现（planned） | 4 路召回不含向量；不宣称已做 |
| 学习排序模型（CTR/深度模型/特征工程） | ❌ 未实现（planned） | v1 是手工权重线性打分；未训练模型、无模型服务 |
| 在线特征/模型更新、实时 ItemCF/热榜/新内容重算 | ❌ 未实现（planned） | ItemCF/热榜/新内容池离线一次性生成；上报只改变用户历史/已看（下一次推荐实时读取） |
| 消息队列 / 异步上报 / 幂等 | ❌ 未实现（planned） | 上报同步写 H2、无去重；同一 requestId 可多次上报 |
| A/B 实验、在线指标、转化归因报表 | ❌ 未实现（planned） | 只有 requestId 归因字段与原始日志；无分析/实验平台 |
| 鉴权 / 限流 / 多租户 / 审计 | ❌ 未实现（planned） | MVP 为本地无鉴权 API |
| Docker 部署包（`deploy` 分支） | ✅ 已上线 | 预构建 jar + 紧凑 H2 演示库；`Dockerfile` 按 512 MB 容器调优；Render 免费实例（0.1 CPU / 512 MB），`https://mario-videorec.onrender.com/` |
| K8s、多实例部署 | ❌ 未实现（planned） | 仅单实例；内存状态与 H2 file 不支持多副本 |
| 内存占用 / 长时间稳定性 / 混合读写 / 远程压测 | ⚠️ 未验证 | 未测；压测仅 localhost 单机、仅 `/recommend`、30s/20s；见局限 |

---

## 已知局限与风险

- **压测范围**：仅本机 `127.0.0.1`、单应用进程、仅 `GET /api/v1/recommend`（含同步 H2 rec_log 写入）、30 秒（闭环 20 秒）；未包含上报写入、冷启动、内存/CPU 曲线、长时间稳定性、多实例或跨机网络。机器非独占（同机还有别的进程，压测时可用内存约 0.6 GB）；两轮 P99 12.65/6.40 ms、P99.9 89.97/26.89 ms、max 479.92/45.72 ms 的差异说明存在抖动。**不构成生产 SLA**。
- **数据是合成的**：MovieLens 1M 的评分时间被重排成合成回放时间线，作者/时长/发布时间/播放数等元数据是确定性合成；不是真实业务数据，无法代表线上分布。
- **权重是手工设定的**：0.60/0.25/0.15 与 0.42/0.18 等来自设计推导与 200 用户回放 sanity check（渠道占比、多样性）；没有经过离线评估或在线 A/B；不是学习得到的参数。
- **200 用户回放**只能说明链路行为合理（渠道占比、类目/作者多样性、历史已看覆盖），不能说明排序质量/收益。
- **启动导入**：启动需导入 100 万行为（本机约 13.3 秒）；无增量更新/热加载。`rec_log` 无保留策略，持续写入会让 H2 文件增长，长时间运行可能变慢（本次 30 秒基准内未观察到）。
- **单实例 / 单写者**：H2 file 被一个进程持有；不支持多实例。`InMemoryStore` 启动后不再刷新 ItemCF/热榜等（上报仅实时影响用户历史与已看）。
- **兜底语义**：`fallback=true` 是“结果来自兜底”而不是错误；无历史用户会走兜底；兜底率 0.1%/0.023% 来自随机抽到无正反馈用户，设计内行为。
- **`non_null` 省略**：成功响应不含 `fallbackReason` / `error`；客户端需按缺失处理。`count` 可能小于 `requestedCount`（目录不足/兜底可用不足）。
- **已看过滤**仅看 7 天窗口内 `actionType 3..7`；更早看过的可能再次出现（这是窗口设定，不是 bug）。兜底的第 3/4 轮会放宽已看并明确在 `reason` 标注。
- **配置**：`videorec.data-dir` 用绝对路径时必须同步覆盖 `spring.datasource.url`（见 yml 注释）；默认相对路径 `./.local` 无需。
- **无鉴权/无限流**：任何能访问 8080 的客户端都可写行为/读日志；仅适合本地 demo。
- **前台是演示型静态页**：没有登录/注册，观众仅通过 ID 切换；播放器只模拟进度而不是真实视频播放；推荐、健康检查与行为上报调用后端，搜索、筛选、排序等交互在浏览器本地完成。
- **并发与一致性**：行为上报是同步单条 INSERT；`rec_log` 以 requestId 主键写入；同一毫秒的排序/读取未做可串行化事务保证，但读模型（用户历史）是每次请求 SQL 实时查询。
- **未测试**：`mvn` 在无网络环境的冷缓存、其他 JVM/OS、极端用户输入（超长字符串等除校验外的攻击面）未系统测试；没有 Java 侧 code coverage 报告。

---

## License

- 代码：MIT，见 [`LICENSE`](LICENSE)。
- 数据：MovieLens 1M 由 GroupLens Research 提供，遵循其独立的 Usage License（见“来源与许可”）；`main` **不包含**原始/衍生的 MovieLens 数据文件，`.local/` 输出被 `.gitignore` 忽略，测试夹具是自造的小数据。`deploy` 分支为在线演示附带由 MovieLens 1M 生成的派生 H2 快照，仅用于该演示，不在 MIT 覆盖范围内。
- 本项目与 University of Minnesota / GroupLens 无关联，也未获得其背书。
