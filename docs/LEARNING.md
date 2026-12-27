# VideoRec 源码学习指南（中文注释版）

> 面向想**通过读代码学推荐系统**的读者。这里的每一条说明都对应仓库里的真实文件；中文注释只解释“为什么这样设计、这里容易错在哪”，不改变任何行为。运行方式、API、实测数字仍以 [README](../README.md) 与 [docs/RESULTS.md](RESULTS.md) 为准。

本次中文注释覆盖：

- **41 个主 Java 文件全部覆盖**（`src/main/java/com/videorec/**`）：在每个类/方法的英文 Javadoc 后追加 `<p><b>中文学习说明：</b>…</p>`，在关键代码行前加 `// 中文：…` 行内注释；
- **7 个测试类 + `HttpJson` 辅助类**：类级中文导读，说明每个测试类在钉什么行为、边界值为什么这样造；
- **4 个脚本**：`scripts/prepare_data.py`、`scripts/benchmark.py`、`scripts/eval_replay.py`、`scripts/make_test_fixture.py` 的模块级中文说明与关键步骤注释；
- 逻辑、配置默认值、测试断言、`docs/RESULTS.md` 数字均未改动。

读注释时建议配合原英文 Javadoc 和实现一起看：**中文段落给“学习视角”，英文 Javadoc 给契约，代码是最终事实**。

---

## 目录

1. [先把系统跑起来](#1-先把系统跑起来)
2. [一次推荐请求的 9 站旅程](#2-一次推荐请求的-9-站旅程)
3. [五条阅读路线](#3-五条阅读路线)
4. [逐文件导览](#4-逐文件导览)
5. [值得反复琢磨的 10 个设计点](#5-值得反复琢磨的-10-个设计点)
6. [常见疑问与易错点](#6-常见疑问与易错点)
7. [动手练习](#7-动手练习)
8. [术语表](#8-术语表)
9. [命令速查](#9-命令速查)

---

## 1. 先把系统跑起来

在 `videorec/` 下：

```bash
# 1) 只跑测试：不需要数据、不需要网络（用提交在仓库里的 30 视频夹具）
mvn test

# 2) 如果还没生成真实数据（需要 .tmp-dataset/ml-1m 与 numpy/scipy）
python scripts/prepare_data.py --reference-time 2026-12-23T12:00:00Z

# 3) 启动（约 13 秒导入 100 万条行为）
mvn -DskipTests package
java -jar target/videorec-0.1.0.jar --videorec.data-dir=.local

# 4) 另开终端感受接口
curl "http://127.0.0.1:8080/api/v1/health"
curl "http://127.0.0.1:8080/api/v1/recommend?userId=1&count=5"
curl -X POST "http://127.0.0.1:8080/api/v1/action/report" \
  -H "Content-Type: application/json" \
  -d '{"userId":7,"videoId":4,"actionType":5,"rating":5,"requestId":"<上一步返回的 requestId>"}'
curl "http://127.0.0.1:8080/api/v1/rec/logs?userId=1&limit=3"
```

> 重点：`mvn test` 用**提交的夹具**（30 视频 / 7 用户 / 40 行为 / 固定时钟 `2027-01-15T08:00:00Z`），不读 `.local`，也不访问网络。真实数据只在手动演示/压测时由 `prepare_data.py` 生成到 gitignored 的 `.local/`。

`mvn test` 真实结果 **52/52 通过**（31 单元 + 21 集成，0 failed / 0 error / 0 skipped；2026-12-27 增补按 ID 状态接口后）。测试就是可执行的规格：想确认某条规则，先找对应测试。

---

## 2. 一次推荐请求的 9 站旅程

以 `GET /api/v1/recommend?userId=1&count=5` 为例，数据怎么流：

```
① RecommendController              校验/接收 query 参数（Spring 做类型转换）
        │
② RecommendService.recommend      参数语义校验 → requestId → 起始计时
        │
③ UserHistoryRepository            实时查 H2：用户是否存在、近 7 天已看、最近正反馈
        │   （未知用户 / 没有 rating>=4 的历史 → 提前兜底，不跑召回）
        │
④ RecallOrchestrator.recall       4 路提交到有界线程池，按配额顺序收集
        │   ┌─ HotRecallChannel       近 7 天热门榜 top200 归一化
        │   ├─ ItemCfRecallChannel   最近正反馈 → item_similarity 邻居（衰减加权）
        │   ├─ TagRecallChannel      历史加权标签偏好 → 匹配视频标签
        │   └─ NewContentRecallChannel 近 14 天新内容（新鲜度 + 播放量）
        │
⑤ QuotaFuser.fuse                 每路截到配额（60/80/40/20），跨路去重，取最高分
        │
⑥ RankingService.rank             final = 0.60*recall + 0.25*hotNorm + 0.15*freshness
        │
⑦ RerankService.rerank            去已看 → 标题去重 → 同作者≤2/同类目≤4 → 3 窗口打散
        │
⑧ FallbackService（仅当需要）      missing_user / no_history / overall_timeout /
        │                           recall_error / filtered_empty / internal_error
        │                           → 热门兜底（必要时“已看放宽”并标注）
        │
⑨ RecLogRepository + 响应         写 rec_log（失败只记日志）；返回 items + channelTrace + costMs
```

**关键源码**：[`RecommendController`](../src/main/java/com/videorec/web/RecommendController.java) → [`RecommendService`](../src/main/java/com/videorec/service/RecommendService.java) → [`RecallOrchestrator`](../src/main/java/com/videorec/recall/RecallOrchestrator.java) → [`QuotaFuser`](../src/main/java/com/videorec/recall/QuotaFuser.java) → [`RankingService`](../src/main/java/com/videorec/ranking/RankingService.java) → [`RerankService`](../src/main/java/com/videorec/ranking/RerankService.java) → [`FallbackService`](../src/main/java/com/videorec/service/FallbackService.java)。

---

## 3. 五条阅读路线

### 路线 A：45 分钟建立全局观（推荐第一次读）

1. [README](../README.md) 的“架构 / API / 实测结果摘要”三节（10 分钟）。
2. [RESULTS.md](RESULTS.md) 的“结论速览”与“基准方法”（5 分钟）——先知道数字怎么来的、哪些不能信。
3. [`RecommendService`](../src/main/java/com/videorec/service/RecommendService.java)：只读类注释 + `recommend()` 方法（15 分钟）。拿纸画出 6 种 `fallbackReason` 的分支。
4. [`QuotaFuser`](../src/main/java/com/videorec/recall/QuotaFuser.java)：先读 `allocate()`，再读 `fuse()`（10 分钟）。
5. 跑一次 `mvn test`，打开 `target/surefire-reports` 看测试名字（5 分钟）。

读完应能回答：**为什么有 4 路召回？配额怎么分？什么时候会走兜底？`channelTrace` 与 `fallbackReason` 是什么关系？**

### 路线 B：跟着一次请求读（核心链路，约 2 小时）

按第 2 节编号顺序，每站读“入口方法 + 中文注释 + 对应测试”：

| 站 | 读什么 | 读完问自己 |
| --- | --- | --- |
| ① | `RecommendController` | 哪些参数由 Spring 转类型？校验失败由谁兜？ |
| ② | `RecommendService.recommend` 前半段 | 为什么 `fallbackReason` 是 6 种而不是 1 种？ |
| ③ | `UserHistoryRepository` | 为什么用户历史每次查库而不是缓存？ |
| ④ | `RecallOrchestrator` + 4 个 channel | 20ms / 120ms 两层超时如何合成？慢一路会拖垮全部吗？ |
| ⑤ | `QuotaFuser` | “配额”与“去重”的先后？`selected` 为什么是融合后才回填？ |
| ⑥ | `RankingService` | 三部分各自范围是什么？同分怎么排？ |
| ⑦ | `RerankService` | 为什么窗口打散不会让高分视频被无限推后？ |
| ⑧ | `FallbackService` | 为什么兜底要分四趟？`已看放宽` 什么时候发生？ |
| ⑨ | `RecLogRepository` / `RecLogService` | 为什么写日志失败不能把推荐变成 500？ |

配套测试（建议边读边点开）：[`RecallOrchestratorTest`](../src/test/java/com/videorec/recall/RecallOrchestratorTest.java)、[`QuotaFuserTest`](../src/test/java/com/videorec/recall/QuotaFuserTest.java)、[`RerankServiceTest`](../src/test/java/com/videorec/ranking/RerankServiceTest.java)、[`RecommendApiIntegrationTest`](../src/test/java/com/videorec/api/RecommendApiIntegrationTest.java)。

### 路线 C：数据从哪来（离线 → 在线）

1. [`scripts/prepare_data.py`](../scripts/prepare_data.py)：读模块中文说明 + `build_itemcf()` + `main()` 的 actions/hot 两段。理解“合成时间线”和“为什么用 sha256 而不是 random”。
2. [`scripts/make_test_fixture.py`](../scripts/make_test_fixture.py)：看测试夹具是怎么手工设计边界的（读完就知道每条测试为什么用那个 user/video id）。
3. [`DataBootstrap`](../src/main/java/com/videorec/data/DataBootstrap.java)：启动时怎样用 H2 `CSVREAD` 灌 100 万行 CSV；`manifest.json` 如何防“半套数据”。
4. [`InMemoryStore`](../src/main/java/com/videorec/data/InMemoryStore.java)：哪些数据被缓存进内存？怎么无锁/一次发布？为什么用户历史不在这里？
5. [`schema.sql`](../src/main/resources/db/schema.sql) 与 `application.yml` 的 `videorec.*`：表、索引、全部可调参数。

### 路线 D：测试与基准（学“怎么证明它真的行”）

1. [`RecommendApiIntegrationTest`](../src/test/java/com/videorec/api/RecommendApiIntegrationTest.java)：真实 HTTP → 全链路 → H2 的端到端断言（含精确 id 顺序、上报后生效、日志/封面/404）。
2. [`TimeoutFallbackIntegrationTest`](../src/test/java/com/videorec/api/TimeoutFallbackIntegrationTest.java)：只 mock 编排器，注入超时/异常/部分降级，验证所有失败路径。
3. 4 个纯单元测试：`RankingServiceTest` / `RerankServiceTest` / `QuotaFuserTest` / `RecallOrchestratorTest`。
4. [`scripts/benchmark.py`](../scripts/benchmark.py)：**开放环固定速率** vs 闭环、延迟区间、错误分类、nearest-rank 分位、0.99 容差。
5. [`scripts/eval_replay.py`](../scripts/eval_replay.py) 与 [RESULTS.md](RESULTS.md) 的“未测量/未验证”一节：哪些数字能说、哪些不能说。

### 路线 E：只看“为什么”（时间少时）

直接读这些类的中文段落：`RecommendService`、`RecallOrchestrator`、`QuotaFuser`、`FallbackService`、`RerankService`、`DataBootstrap`、`benchmark.py`，再看第 5 节的 10 个设计点。

---

## 4. 逐文件导览

> 所有路径相对 `src/main/java/com/videorec/`（除非另注）。每个文件都已加中文注释；下表只给“先看哪、学什么”。

### 4.1 配置与启动

| 文件 | 一句话 | 学习点 |
| --- | --- | --- |
| `VideoRecApplication.java` | Spring Boot 启动入口 | 应用从哪里开始；为何配置通过 `@ConfigurationProperties` 绑定 |
| `config/ClockConfig.java` | 提供 `Clock` bean | 优先级：`videorec.clock.fixed-instant` → `manifest.referenceTime` → 系统 UTC；**为什么演示/测试要固定时钟** |
| `config/VideoRecProperties.java` | 全部可调参数的强类型绑定 + `@PostConstruct validate()` | 为什么“配置错在启动时失败”比运行时静默降级好；`CHANNEL_ORDER` 与 quota 的强约束（加第 5 路召回要动这里） |
| `resources/application.yml` | 默认配置 | 配额 0.30/0.40/0.20/0.10 → 200 候选 → 60/80/40/20；20ms/120ms；0.60/0.25/0.15；窗口/上限/半衰期等 |
| `resources/db/schema.sql` | H2（MySQL 模式）建表 | `user_action` 索引、`rec_log` 主键、`meta`；为什么 `MODE=MySQL` 与 `DATABASE_TO_LOWER=TRUE` 要一起用 |

### 4.2 数据层（`data/`）

| 文件 | 学什么 |
| --- | --- |
| `DataBootstrap.java` | `ApplicationRunner` 启动装载；`CSVREAD` 的列名/H2 方言坑；`manifest.json` + `meta` 的幂等与“reference 时间不一致就拒绝启动”；失败时清种子表重装（注意会清掉在线上报行） |
| `BootstrapState.java` | 用 latch 让“Spring 已开端口但数据还没导完”的早到请求等待；失败如何传播给等待者 |
| `CatalogWarmer.java` | 启动时主动触发 `InMemoryStore.ensureLoaded()`，避免首个推荐请求承担加载成本 |
| `InMemoryStore.java` | 只读快照：视频、相似邻居、热榜、最大热度/播放；`volatile` 字段 + `synchronized` 双检 + “先全建好再一次性发布”；为什么这里不缓存用户历史 |

### 4.3 领域与 DTO（`domain/`、`dto/`）

| 文件 | 学什么 |
| --- | --- |
| `domain/ActionType.java` | 动作码 1..7、权重、哪些算“正反馈/已看”；与 Python `ACTION_WEIGHTS` **手工同步**的风险 |
| `domain/Video.java` | record；`available()` = 上架且未拉黑；tags 是 list |
| `dto/RecommendResponse.java` | 响应结构：`requestId`、`items`、`channelTrace`、`fallbackReason`、`costMs`…；`requestedCount` vs `count`（实际可能更少） |
| `dto/ActionReportRequest.java` | 上报请求字段与 Jackson 反序列化；空字段的默认值在哪里补 |
| `dto/ActionReportResponse.java`、`HealthResponse.java`、`RecLogSummary.java`、`RecLogListResponse.java` | 其余接口的返回结构；**Jackson `default-property-inclusion: non_null`**（null 字段不回传，见第 6 节） |

### 4.4 召回（`recall/`）——项目最核心的一层

| 文件 | 学什么 |
| --- | --- |
| `RecallChannel.java` | 通道接口：`name()` + `recall(RecallRequest)`；新通道只需实现它并成为 Spring bean |
| `RecallRequest.java` | 传给每个通道的输入：`userId`、`nowEpochSec`、`positives`（最近正反馈） |
| `HotRecallChannel.java` | 热门召回：只查内存热榜（top200），分数按 maxHot 归一；作为“全站流行”基线 |
| `ItemCfRecallChannel.java` | 协同过滤：最近种子按 `seedDecay^rank` 衰减；查 `item_similarity` 邻居累加；归一化；本通道内已跳过种子、未知或不可用视频，后续排序层还会再过滤 |
| `TagRecallChannel.java` | 内容画像：最近 `historyLimit=100` 条历史、`historyDecay=0.97^rank` 加权，取 top5 标签；按视频 tags 匹配求和 |
| `NewContentRecallChannel.java` | 新内容：`publishTime` 在 14 天窗口内；分数 = 0.42*新鲜度 + 0.18*播放占比（上限约 0.6，所以通常排不到最前——这是一个刻意调过的结果） |
| `QuotaFuser.java` | `allocate()` 最大余数法（保证整除、余数给靠前通道）；`fuse()` 按分排序、每路限配额、跨路去重取最高、`selectedByChannel` 在去重前计数、`channels` 记所有来源 |
| `RecallOrchestrator.java` | **并发课代表**：一次性提交四路 → 按配额顺序 `future.get`；`waitUntil = min(提交+20ms, 整体 120ms)`；超时/取消/异常/拒绝各自如何落入 trace；`overallTimedOut` 时返回空 fused；所有 future 结束后的 trace 补齐 |

### 4.5 排序与重排（`ranking/`）

| 文件 | 学什么 |
| --- | --- |
| `RankingService.java` | 打分公式 `0.60*recall + 0.25*hotNorm + 0.15*0.5^(ageDays/30)`；hotNorm 只对热榜单生效；过滤未知/下架/黑名单；排序 keys 的完整顺序（final → recall → hotNorm → id） |
| `RerankService.java` | 规则有严格先后：已看 → 标题归一化去重 → 作者/类目上限 → 窗口（3）内优先“类目+作者都不同” → 窗口都被限额挡住时向后找第一个可行项；窗口内并列按原分序；输出是前缀 |

### 4.6 服务（`service/`）

| 文件 | 学什么 |
| --- | --- |
| `RecommendService.java` | **总调度**：6 种 `fallbackReason`、提前短路、异常兜底、统一收口；`costMs` 不含 `rec_log` 写入；日志写失败吞掉但打 ERROR |
| `FallbackService.java` | 4 趟兜底：未看热门 → 未看高播放 → 已看放宽（热门）→ 高播放补位；`已看放宽` 的 reason 标注；分数与排序；永不返回不可用/重复 |
| `ActionService.java` | 上报写路径：存在性/范围校验、缺省 scene/device、`origin='report'`、`requestId` trim/长度；**每次都插入、没有幂等去重**；只写库不刷内存 |
| `RecLogService.java` | 查询 `rec_log`：limit/`userId` 边界、排序、返回摘要（不含 channelTrace 大字段） |

### 4.7 仓储（`repo/`）

| 文件 | 学什么 |
| --- | --- |
| `UserHistoryRepository.java` | 3 条关键 SQL：`userExists`、`watchedSince`（actionType in 3..7 AND time≥cutoff）、`recentPositive`（rating≥4，按时间倒序取 N）——**“实时”语义就在这里** |
| `ActionRepository.java` | `INSERT user_action` + 自增主键回填（`GeneratedKeyHolder`）；`origin` 默认 `report` |
| `RecLogRepository.java` | 写 `rec_log`（含 JSON 文本 channel_trace）；按用户/limit 查，排序稳定 |

### 4.8 HTTP 与支撑（`web/`、`support/`）

| 文件 | 学什么 |
| --- | --- |
| `web/RecommendController.java` | `@RequestParam` 默认值/必填；为什么 controller 尽量薄 |
| `web/ActionController.java` | `@RequestBody` 触发 Jackson 校验的错误路径 |
| `web/RecLogController.java` | 查询参数校验 |
| `web/HealthController.java` | 健康检查其实会 `ensureLoaded()`；`storage` = `h2-mem` / `h2-file` 由 datasource URL 推得（`@Value` 注入） |
| `web/CoverController.java` | 用视频 id 确定性生成 SVG 封面（不落盘），未知文件 404；学习如何限制可服务资源 |
| `support/ApiExceptionHandler.java` | 统一错误体 `{code,message}`；`BadRequestException`/`NotFoundException`/缺参/类型错/坏 JSON/415/404/405/500 的映射 |
| `support/BadRequestException.java`、`NotFoundException.java` | 业务异常承载 `code`（稳定错误码） |
| `support/Titles.java` | 标题归一化（trim/lower/合并空白），用于“同片异名”去重；最小学会“纯函数好测试” |

### 4.9 测试（`src/test/java/com/videorec/`）

| 类 | 数量 | 钉住什么 |
| --- | --- | --- |
| `api/RecommendApiIntegrationTest` | 15 | 真实 HTTP 全链路：健康检查/时钟、四路召回、cap、边界已看、全部看过 → 放宽兜底、无历史/未知用户、参数错误、上报校验且不落库、上报后下一轮变化 + rec_log、按 ID 读取喜欢/收藏/看完状态（带 4/5/6 汇总与错误处理）、日志分页/过滤、封面、404/405 |
| `api/TimeoutFallbackIntegrationTest` | 6 | mock 编排器注入 `overall_timeout` / `recall_error` / `internal_error` / 部分降级 / `filtered_empty` / 提前短路 |
| `ranking/RankingServiceTest` | 5 | 公式与权重、过滤、同分 tie-break、未来发布时间钳制、空输入 |
| `ranking/RerankServiceTest` | 8 | 已看、标题、作者/类目上限、窗口打散、窗口阻挡跳跃、截断、空输入 |
| `recall/QuotaFuserTest` | 9 | 配额精确值/余数/非法输入、去重与主来源、同分 videoId 序、零配额、无候选 |
| `recall/RecallOrchestratorTest` | 6 | 并行、慢/异常隔离、全异常、整体超时、过期 deadline、融合计数 |
| `support/TitlesTest` | 3 | null、空白/大小写、中文标题空格 |
| `api/HttpJson` | 辅助 | 不引额外依赖的 JDK HttpClient JSON helper；记录每次真实 HTTP 响应 |

> 读测试的顺序：先 `RecommendApiIntegrationTest`（系统能做什么），再 `TimeoutFallbackIntegrationTest`（坏了会怎样），最后纯单元测试（每个零件）。

### 4.10 脚本（`scripts/`）

| 文件 | 学什么 |
| --- | --- |
| `prepare_data.py` | 离线数据工程全貌：MovieLens 解析 → 合成元数据 → 时间线重放 → ItemCF → 热门榜 → CSV + manifest；确定性（sha256）、`CsvFile` 换行、numpy/scipy 共现、边界/过滤参数；**时间模型与跨语言常量同步** |
| `make_test_fixture.py` | 测试夹具的人工设计：每个用户/视频对应的边界（all-watched、7 天边界、同标题、下架、黑名单、同作者超限） |
| `benchmark.py` | 压测方法论：固定速率开放环（槽位/落后放弃/achieved_qps）、闭环、延迟计时位置、错误/fallback 区分、nearest-rank、SLO 0.99 容差、warmup、preflight、`--strict` |
| `eval_replay.py` | 行为快照：抽样用户串行请求、主召回渠道占比、平均去重类目/作者、正反馈重叠、相邻同类目 run；为什么它**不是**离线质量评估 |

---

## 5. 值得反复琢磨的 10 个设计点

### 5.1 四路召回是“互补假设”，不是四个模型投票

- `hot`：全站流行（无个性化；给所有人兜底 + 覆盖新用户）；
- `itemcf`：相似影片（协同信号）；
- `tag`：内容偏好（历史正反馈加权标签）；
- `new`：新上架（探索/冷启动候选）。

它们回答不同问题；配额保证每路都有发言权（否则强者通吃）。注意融合是“**按路限条数 + 跨路去重取最高分**”，不是一个全局加权和：这样一路的高分不会压没其他路的候选。**代价**：某一路召回质量差时仍占配额；需要阅读 `QuotaFuser` 时想清楚“配额是保证多样性还是拖后腿”。

### 5.2 为什么 `RecallOrchestrator` 的等待是“并行 + 顺序收”

所有任务在**第一阶段**提交到线程池；**第二阶段**按配额顺序 `future.get`，但每个 future 的截止时间是 `提交时刻 + channelTimeout`（20ms），同时受整体 deadline（120ms）限制。于是：

- 第 1 路等了 20ms 超时后，第 2 路可能早已完成，几乎不用再等；
- 总时间 ~ 最慢通道 + 收尾，不是 4×20ms；
- 若等到整体 120ms，则 `overallTimedOut=true` → 空候选 → 上层 `overall_timeout` 兜底（不返回“半份结果”）。

容易写错的地方：**先判断 `now >= waitUntil && !future.isDone()` 再 `get`**；`future.get(0, ...)` 的行为；取消后要写 trace；被中断时恢复 `Thread.interrupt`。这些注释都在源码里。

### 5.3 `QuotaFuser.fuse` 的分层与“主来源”

- `allocate`：最大余数法，`200 × 30% = 60`、`40% = 80` 等；保证份额精确可配（整数权重可用）。
- `fuse`：每路内部按分数降序（同分 videoId 升序）截到配额 → 跨路合并去重。同一视频被多路召回时保留最高分、最高分来源成为 `primaryChannel`/`reason`；`channels` 保留所有命中来源；`selectedByChannel` 在去重前按“被选中上限”计数（这就是为什么 `QuotaFuserTest` 里 hot 与 itemcf 各计 2，尽管去重后只有 5 条）。
- 为什么 `Trace.selected` 在 `fuse` 之后才回填？trace 是“最终发生了什么”的可观测快照。

### 5.4 打分为什么长这样

`final = 0.60 × recallScore + 0.25 × hotNorm + 0.15 × freshness`

- `recallScore`：融合候选的最高分，已经在 [0,1]；
- `hotNorm`：`hotScore / maxHot`，不在热榜 = 0（让“全站都爱看”参与所有来源的最终排序）；
- `freshness`：`0.5^(ageDays/30)`，越新越高；未来发布时间钳制到 1（测试覆盖）。
- 权重是**手工设计**，不是训练学到；`docs/RESULTS.md` 明确写了没有 CTR/离线指标支撑。学“可解释的基线排序”。

### 5.5 重排为什么是“受限贪心”而不是一次性排序

规则有先后：已看过滤 → 归一化标题去重 → 作者/类目计数 → 每个位置在**前 3 个剩余候选**里选“与上一个类目不同且作者不同（2 分）> 只差一项（1 分）> 第一个”。这样：
- 既能在局部改善多样性（不把同作者/同类目堆在一起），又不会为了多样性把高分候选无限推后；
- 若窗口内三个都被限额挡住，就向后找第一个可选项（`blockedWindowSkipsAheadToTheNextEligibleCandidate`）；
- 所有并列按“原分数顺序”，所以输出完全确定（测试断言精确 id 顺序）。

### 5.6 兜底为什么要分四趟 + “已看放宽”

`FallbackService`：① 热榜里未看过的 → ② 不够就用其余未看过视频按播放量 → ③ 还不够且用户有已看记录，就从热榜**放宽已看**（reason 写“已看放宽”）→ ④ 再按播放量补位。这样：
- 默认永远不给用户看最近 7 天看过的东西（正常候选空时也一样）；
- 但“全看完”的用户不会得到不满 20 条的空列表；放宽会把“已看放宽”显式标在 reason 里，前端/日志可识别（`userWhoWatchedEverythingGetsRelaxedHotFallback` 验证）。
- 未知用户/无正反馈 → 走未看热门（因为他们没有已看集合）。

### 5.7 什么放内存、什么实时查库（一致性取舍）

- `InMemoryStore` 只在启动（或首次访问）装载一次：视频目录、相似边、热榜——数据准备后不变，放内存避免每次查库/JSON 拼接。
- **用户历史/已看/正反馈每次请求实时 SQL**：上报后下一次推荐立刻生效（`reportPersistsAndChangesNextRecommendationAndLogs` 验证）；代价是每次多次 H2 查询。
- 行为上报只写 `user_action`，不刷新内存、不更新预计算（如 ItemCF/热榜）——它们是离线快照；`docs/RESULTS.md` 没声称在线学习。
- 想升级：需要缓存一致性、TTL、失效策略（计划中，未实现）。

### 5.8 `DataBootstrap` 与 manifest：宁可启动失败也不混时间轴

`prepare_data.py` 生成 6 个 CSV + `manifest.json`（计数、sha256、seed、`referenceEpochSeconds`、时间模型/合成规则）。启动时：
- 空白库：`CSVREAD` 导入 + 写 `meta`；
- 已有数据且 reference 时间/行数一致：跳过（幂等）；
- reference 时间不同：**拒绝启动**（防止新旧两套时间轴混在一个库）；
- 没 manifest：warn 后以空目录继续（为了开发时先起服务）；`/health` 的 `videos=0`。
- H2 `CSVREAD` 的坑：列名会被读成大写（所以用 `CAST("COL" AS ...)` 且加双引号）、路径反斜杠要转 `/`、单引号转义。

### 5.9 测试为什么能精确断言 id 顺序

固定夹具（30 视频 / 7 用户 / 40 行为 / 固定时钟 1800000000）+ 全确定性链路（无随机、无系统时间、无并发不确定：排序/tie-break 全有次键）。`RecommendApiIntegrationTest` 里的 `user1DefaultRecommendationUsesAllChannelsAndCaps` 断言了精确的 20 个 id 顺序——一旦改权重/规则/夹具，这个测试会先红，逼你显式更新期望。

反向：`TimeoutFallbackIntegrationTest` 只 mock `RecallOrchestrator`，让超时/异常注入 100% 可控，同时保留真实 HTTP/H2/兜底；这比用 `Thread.sleep` 赌时序稳。

### 5.10 压测口径里的诚实设计（读 `benchmark.py`）

- **固定速率（开放环）**：槽位按绝对时刻排，落后不补；`achieved_qps = 实际发出请求数 / 实际耗时`；服务端慢 → 槽位被放弃 → achieved 掉下来。这才是“目标 1000 QPS 是否达到”的正确口径。
- **闭环**（`--rate 0`）是“32 并发能跑多快”，制造排队，P99 不可对照 150ms SLO；报告里单列。
- 延迟 `t0` 在 `conn.request` 前、`t1` 在整包 `read` 后；用 keep-alive，不含握手；`costMs`（服务端）是另一个口径，不混用。
- **fallback 是成功但单独统计**；错误包括非 200/非法 JSON/空 items/传输异常；`error_breakdown`。
- P99 用 nearest-rank；SLO 的 QPS 判定留 1% 容差（第 1 轮 999.9 按口径达标，但报告也明说是舍入）。
- 两轮差异（P99 12.65 vs 6.40；max 479.92 vs 45.72）如实保留，并明确未做 GC 日志/隔离，不能下“稳定尾部”结论。

---

## 6. 常见疑问与易错点

1. **为什么响应里没有 `fallbackReason` 字段而不是 `null`？**
   `spring.jackson.default-property-inclusion: non_null`。测试里用 `hasNonNull("fallbackReason")` 断言“没有兜底”；`channelTrace[i].error` 同理。不要把它当“字段丢了”。
2. **`requestedCount` 和 `count` 为什么不同？**
   `requestedCount` 是请求要多少（默认 20，最大 50），`count = items.size()` 是实际给了多少；候选不足或都被过滤时 `count < requestedCount`（正常兜底会给满 20）。
3. **`fallback=true` 时 `channelTrace` 一定为空吗？**
   不一定。只有 `missing_user` / `no_history`（召回前短路）与 `internal_error`（编排器抛异常）通常为空；`overall_timeout` / `recall_error` / `filtered_empty` 会保留真实 trace（`overall_timeout` 是超时 trace）。
4. **“已看”和“正反馈”的关系？**
   已看 = 近 7 天 actionType ∈ {3,4,5,6,7}（播放/完播/点赞/收藏/分享）；正反馈 = `rating >= 4`（种子/历史用）。点过（2）或曝光（1）既不是已看也不是正反馈；10 天前的播放不再是已看，但仍可能出现在历史（按时间倒序取最近 N）。`user5` / `user6` 就是边界例子。
5. **上报的 actionType 1..7 合法范围？**
   都合法（曝光/点击/播放/完播/点赞/收藏/分享）；只有 rating≥4 的历史算正反馈，只有 3..7 在 7 天内算已看。上报缺少 rating 也可以；但 rating 若给就必须 1..5。
6. **上报是否需要 requestId？重复 POST 会怎样？**
   `requestId` 可选（用于归因，长度/空白会规范化）；**没有幂等去重**——每次上报都插入一行 `user_action`（`origin='report'`），所以重复提交 = 重复行为。计划中：幂等键/去重（未实现）。
7. **为什么改权重后不重启也能生效？**
   配置是启动时绑定的（不是热更新）。`application.yml` 改动需要重启；`--videorec.*` 命令行参数/环境变量同理。没有 Nacos/动态配置。
8. **`data-dir` 用绝对路径为什么起不来？**
   默认 `spring.datasource.url` 是 `jdbc:h2:file:./${videorec.data-dir}/db/videorec...`；`--videorec.data-dir` 改成绝对路径时，还要覆盖 `--spring.datasource.url=jdbc:h2:file:<abs>/db/videorec;MODE=MySQL;...`（README 配置表有说明）。
9. **H2 的 MySQL 模式就是 MySQL 吗？**
   不是。只是语法/标识符行为兼容；没有 MySQL 服务、没有连接池到外部库、没有分布式事务。`MODE=MySQL` 是 H2 的兼容开关。
10. **`costMs` 为什么有时 0.0x / 和压测的 latency 差很多？**
    `costMs` 是服务端内部从参数校验后开始到生成响应前（不含 `rec_log` 写入、序列化、网络）；客户端延迟包含这些 + 回环。不同口径，不要直接对比。
11. **200 用户回放的 4.36/20 是“准确率”吗？**
   不是。没有留出测试集/点击标签/人工评估；旧正反馈本来就不排除；只说明结果常与用户历史兴趣重合。不要引用为 CTR/收益。
12. **改了 `ACTION_WEIGHTS` 为什么还要改 Java？**
    `prepare_data.py` 的热门/标签/ItemCF 权重与 `domain/ActionType.java` 的 `weight()` 是两处手写常量（注释里标注了“手工同步”）；只有离线热门榜与在线种子打分用的是它们，改一处另一处不会自动变。
13. **`--reference-time` 变了要做什么？**
   它是数据的一部分（`manifest.referenceEpochSeconds`）：重新生成 `.local` 数据并清旧 H2 库（或换 `data-dir`），否则启动会因 reference 不一致拒绝；`docs/RESULTS.md` 数字对应 `2026-12-23T12:00:00Z`。
14. **注释里说的“已看放宽”在哪？**
   `FallbackService` 的第 3/4 趟；仅当未看可用项还不够 `count`。`user4` 看完所有可推视频 → fallback `filtered_empty` → 拿到带“已看放宽” reason 的热门 20 条。

---

## 7. 动手练习

> 做完每个练习都 `mvn test`；若改到期望值，请**改测试而不是删断言**，并想清楚为什么新行为更对。

### 练习 1：改配额，观察各通道话语权（10 分钟）

把 `application.yml` 的 `videorec.recall.quota` 改成 `hot 0.10 / itemcf 0.30 / tag 0.40 / new 0.20`，重启后跑：

```bash
python scripts/eval_replay.py --users 200 --seed 42 --data-dir .local --output .local/replay-quota.json
```

对比 `channelShare` 与平均类目数。**问题**：哪一路占比变化最大？为什么增加 tag 配额不一定让 tag 的主来源占比等比例上升？（提示：看 `QuotaFuser.fuse` 的排序与候选分。）记得改回原值再提交。

### 练习 2：加第 5 路召回（进阶，1–2 小时）

1. 写一个 `@Component` 实现 `RecallChannel`：`name()` 返回 `"recent_like"`，`recall()` 返回例如“被高播放且近 30 天上架的”候选（分数归一 [0,1]）；
2. 在 `VideoRecProperties.CHANNEL_ORDER` 加入名字，并在 `application.yml` 的 `videorec.recall.quota` 增加权重（`validate()` 要求 keys 与 `CHANNEL_ORDER` 完全一致）；默认 `Recall.quota` 构造器也补上；
3. 跑测试：`RecallOrchestratorTest`、`QuotaFuserTest` 里手工构造的 4 路 quota 可能仍能过（它们是独立构造的），但 `VideoRecProperties.validate()` 会要求一致；为它写一个 `RecallOrchestratorTest` 或集成测试；
4. 思考：`Trace`、`FusedCandidate.primaryChannel`、`selectedByChannel` 是否需要改？为什么 `RecallOrchestrator` 无需知道具体通道名？

### 练习 3：让新内容更容易进前列（20 分钟）

`NewContentRecallChannel` 分数 = `0.42*新鲜度 + 0.18*播放占比`（上限 0.6）。为什么它常被 hot/itemcf/tag（上限 1.0）压在后面？尝试提高 `freshness-weight`/`popularity-weight` 或改 `RankingService` 权重，用回放观察 `new` 主来源占比与多样性；算一算：如果新内容 14 天窗口内所有人都看到，会不会伤害“已看/同作者/同类目”的约束？（读 `RerankService`。）

### 练习 4：写一个“同标题”边界测试（20 分钟）

`RerankServiceTest.normalisedTitleDuplicatesKeepTheFirstHighestRankedVideo` 只用了两个相似标题。试着补一个测试：**标题仅大小写/空格不同**、以及 **两个都不是最高分** 时的去重。提示：构造 `RankingService.Ranked` 需要 `QuotaFuser.FusedCandidate` + `Video` + 分数；断言保留下来的应该是“排在前面的”（不是分数高的；进入 rerank 前已按分排序）。

### 练习 5：给 `RecallOrchestrator` 加一个“并发调用不串数据”测试（30 分钟）

用 2 个线程各带不同 `RecallRequest` 并发调用同一 orchestrator，通道按 `request.userId()` 返回不同候选，断言各自 outcome 只含自己的候选。想：为什么用 `CountDownLatch` 造 barrier、为什么不该用 `Thread.sleep(200)` 断言耗时。

### 练习 6：把兜底改成“带轻微随机探索”并评估风险（30 分钟）

例如在 `FallbackService` 的 pass 2 随机洗牌。先想清楚：会破坏哪些测试（确定性顺序）、`Rerank`/`tests` 怎么变、`docs/RESULTS.md` 哪些数字/结论会失效、没有 `Random` seeded 的测试会不会 flaky。**结论**：在推荐链路里引入随机性前，要设计可注入的 `Random`/seed 与可复现代理。

### 练习 7：复跑基准（30 分钟，注意读结果要诚实）

按 [RESULTS.md 的复现步骤](RESULTS.md#7-复现步骤) 跑 `benchmark.py` 与回放（先确认旧服务器已停/数据准备）；与你机器上的数字对比。练习写一段“可以说什么/不能说什么”：localhost？单实例？时长？是否含 H2 写入？fallback 算不算错误？P99.9 和 max 要不要一起报？

### 练习 8：给 `ActionService` 加幂等（进阶）

给 `ActionReportRequest` 加可选 `clientEventId`，`user_action` 加唯一索引/新表，重复上报返回同一 `actionId`。思考：迁移旧表？`mvn test` 怎么保证不依赖 `.local`？失败后重试语义？没有真实需求前别把 MVP 复杂化——这也是工程判断。

---

## 8. 术语表

| 术语 | 本项目的含义 |
| --- | --- |
| 召回（recall） | 从全量视频里快速找出一批“可能相关”的候选；本项目 4 路各最多返回 200 候选池 |
| 配额（quota） | 每路在融合时最多贡献的条数；由 `putativePoolSize=200` 与权重最大余数分配得到 60/80/40/20 |
| 融合（fuse） | 按配额截断 + 跨路合并去重（保留最高分），产出一个候选列表和每路计数 |
| 排序（ranking） | 对融合候选逐条打 `finalScore`；当前是手工权重线性公式 |
| 重排（rerank） | 在排序结果上做业务约束：已看、标题去重、作者/类目上限、窗口打散 |
| 打散（diversify） | 在前 `diversityWindow=3` 个可选项中优先挑类目/作者都不同于上一个的 |
| 兜底（fallback） | 正常链路失败/为空时用热门榜（及已看放宽）保证有内容可看；响应 `fallback=true` 且 `fallbackReason` 可解释 |
| 已看 | 近 7 天 actionType 3..7 的视频；推荐默认不返回 |
| 正反馈（positive） | `rating >= 4`（映射到 actionType>=4）；用于历史画像与 ItemCF 种子 |
| 曝光 / 点击 | actionType 1 / 2；不算正反馈也不直接算已看（点击后播放才算） |
| 冷启动 | 无历史用户（`no_history`）、未知用户（`missing_user`）→ 热门兜底；新内容通道缓解新视频冷启动 |
| 半衰期 | 新鲜度每 30 天减半（`0.5^(ageDays/30)`） |
| 时间衰减 | `seedDecay^rank`（ItemCF 种子）/ `historyDecay^rank`（标签历史）——越久远权重越低 |
| 仿真时钟 | `videorec.clock.fixed-instant` 或 `manifest.referenceTime`，让窗口/测试不随真实时间变 |
| 开放环 / 闭环 | 开放环按目标速率发（看是否达标）；闭环按并发尽快发（看吞吐上限，延迟含排队） |
| 兜底可解释性 | `fallbackReason` + `channelTrace.status/timeout/error` + `costMs` 都在响应里，便于归因 |

---

## 9. 命令速查

```bash
# 测试
mvn test                                  # 全部 51 个，无需数据/网络
mvn -Dtest=QuotaFuserTest test            # 单个类
mvn -Dtest=RecommendApiIntegrationTest#user1DefaultRecommendationUsesAllChannelsAndCaps test

# 数据
python scripts/prepare_data.py --reference-time 2026-12-23T12:00:00Z
python scripts/make_test_fixture.py      # 重建提交的测试夹具（改夹具才需要）

# 运行
mvn -DskipTests package
java -jar target/videorec-0.1.0.jar --videorec.data-dir=.local
# 指定绝对 data dir 时同时覆盖 --spring.datasource.url（见 README）

# 观测
curl "http://127.0.0.1:8080/api/v1/health"
curl "http://127.0.0.1:8080/api/v1/recommend?userId=1&count=5"
curl "http://127.0.0.1:8080/api/v1/rec/logs?limit=5"

# 基准 / 回放（需要先启动服务与 .local 数据）
python scripts/benchmark.py --rate 1000 --concurrency 64 --duration 30 --warmup 8 \
  --target-qps 1000 --target-p99-ms 150 --output .local/bench.json
python scripts/eval_replay.py --users 200 --seed 42 --data-dir .local --output .local/replay.json

# 语法检查（只改注释后 sanity）
python -m py_compile scripts/*.py
```

---

## 最后：这份代码“没做什么”

读源码时请同时记住边界（详见 [README 的“实现 vs 计划”](../README.md#实现-vs-计划未实现项) 与 [RESULTS.md 的局限](RESULTS.md#8-未测量--未验证--局限)）：

- 没有 Redis / MySQL / 向量召回 / 学习排序模型 / 在线学习 / A/B 实验 / 鉴权 / 限流 / 容器化；
- 用户行为时间是**合成重放**的，影片元数据大部分**合成**；数据来自 MovieLens 1M（非商业研究用途，见 README 数据许可）；
- 实测只是 localhost 单实例、30 秒、`GET /recommend` 的短时数字；没有 CTR/留存等业务效果，没有覆盖率数字；
- 注释里的解释是“帮助理解设计意图”，若与代码/测试冲突，以代码与测试为准并欢迎修正注释。
