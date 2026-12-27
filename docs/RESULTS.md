# VideoRec v0.1 实测结果（Tests / Benchmark / Replay）

本文记录 **2026-12-23 在本机真实运行** 得到的全部数字，包括环境、命令、请求数、QPS、分位延迟、错误率、测试数与复现方法。目标值（1000 QPS / P99 < 150 ms）与实测值分开陈述；未测项明确列为“未验证”。

## 结论速览

| 项目 | 目标 | 实测 | 判定 |
| --- | --- | --- | --- |
| `mvn test` | 全通过 | **51 / 51 通过**（0 failed、0 error、0 skipped） | 通过 |
| 固定速率 1000 QPS × 30 s · 第 1 轮 | 1000 QPS，P99 < 150 ms | **999.9 QPS，P99 12.65 ms，错误率 0%**（30,000 请求） | 按脚本 SLO 判定 `met=true` |
| 固定速率 1000 QPS × 30 s · 第 2 轮 | 同上 | **1000.0 QPS，P99 6.40 ms，错误率 0%**（30,000 请求） | 按脚本 SLO 判定 `met=true` |
| 闭环 32 并发 × 20 s（补充，不是 SLO） | — | 2603.2 QPS，P99 51.03 ms，错误率 0%（52,093 请求） | 参考 |
| 200 用户回放 `count=20`（补充） | — | 0 错误、0 兜底；4,000 条；hot 41.9% / itemcf 26.3% / tag 26.3% / new 5.5% | 行为 sanity check |

- **SLO 定义（脚本口径）**：`qps_met = achieved_qps >= target_qps × 0.99`（允许 1% 的调度误差）；`p99_met = P99 <= target_p99_ms`；两者都 true 才 `met=true`。第 1 轮 999.9 是 30000 / 30.002 s 的舍入结果，按该口径达标；若把 1000.000 当作硬性最小值，则第 1 轮差 0.1 QPS，如实记录。
- 压测只覆盖本机 localhost、单实例、仅 `GET /api/v1/recommend`（含同步 H2 `rec_log` 写入）、30 秒；**不是生产容量结论，也不代表其他机器/数据规模的结果**。局限见文末。
- 测试与基准的原始 JSON 已提交：`docs/benchmarks/recommend-1000qps-run1.json`、`docs/benchmarks/recommend-1000qps-run2.json`、`docs/benchmarks/recommend-closed-loop-c32.json`、`docs/replay-200.json`。

---

## 1. 环境

| 项 | 值 |
| --- | --- |
| 日期 | 2026-12-23（Asia/Shanghai，晚间） |
| 主机名 / 平台 | `mrl`；`Windows-11-10.0.26300-SP0`（Microsoft Windows 11 专业版 10.0.26300） |
| CPU | Intel(R) Core(TM) Ultra 5 225F；10 物理核 / 10 逻辑处理器（`os.cpu_count()=10`） |
| 内存 | 总物理内存约 15.6 GB；基准开始前环境检查时空闲约 0.6 GB（同机还有其他进程在跑，机器**非独占**） |
| JDK | OpenJDK 21.0.10 LTS（`java -version`），编译 `--release 17` / Java 17 language level |
| Maven | Apache Maven 3.9.9 |
| Python（基准与数据脚本） | 3.14.4（仅标准库；`prepare_data.py` 另需 numpy/scipy） |
| 应用 | Spring Boot 3.3.5（embedded Tomcat，`server.tomcat.threads.max=200`、`min-spare=20`）、H2 2.2.224（file、`MODE=MySQL`）、HikariCP `maximum-pool-size=24` |
| JVM 参数 | 未加 `-Xmx` / GC 调优，Spring Boot 默认 JVM ergonomics |
| 被测进程启动 | `java -jar target/videorec-0.1.0.jar --videorec.data-dir=.local`（默认端口 8080，无 `-Xmx`） |
| 基准客户端 | Python 3.14.4，与服务器**同机**，通过 `http://127.0.0.1:8080` 回环；`http.client` 长连接（每个 worker 复用一条 keep-alive 连接，出错时重连） |
| 数据状态 | `.local/`，`manifest.referenceTime=2026-12-23T12:00:00Z`（epoch 1798027200）；6,040 用户 / 3,883 视频 / 1,000,209 行为 / 80,106 相似对 / 200 热榜 |

启动导入耗时（真实日志，约 13.3 秒；**不计入**下述吞吐/延迟）：

| 阶段 | 耗时 |
| --- | --- |
| users | 80 ms |
| videos | 44 ms |
| user_actions（1,000,209 行） | 12,871 ms |
| item_similarity（80,106 行） | 316 ms |
| hot_videos（200 行） | 3 ms |
| **总计** | **13,336 ms** |

### 运行状态说明

- 第 1 轮 benchmark 之前，删除了 `.local/db/` 并从全新 H2 文件启动应用；第 1 轮、第 2 轮、闭环补测共用**同一个应用进程**。因此后两轮运行时 `rec_log` 已经包含之前轮次和 warmup 的请求行（`rec_log` 随请求持续增长）；读路径完全一致但不处于“空表”状态。未在轮次之间重启应用，也没有清空 `rec_log`。
- warmup 为 8 秒**闭环**（按 `--concurrency` 尽快发，不计入结果）——warmup 也会写 `rec_log`，只是不计入统计。
- 基准之前做过一次 3 秒 / 100 QPS 的小探针（300 请求，0 错误，P99 25.77 ms），以及若干手动冒烟请求；不计入下方结果。
- 基准期间应用日志无 `ERROR` / `WARN`（进程输出日志当时 33 行，`Select-String -Pattern 'ERROR|WARN|Exception'` 无匹配；基准后未再采集）。
- 200 用户回放是在同一次应用进程、基准之后运行的；期间没有任何失败/兜底。

---

## 2. 测试结果

命令（`videorec/` 下）：

```bash
mvn test
```

真实输出摘要（2026-12-23）：

```text
Tests run: 51, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
Total time:  7.772 s
```

- 写完 README / RESULTS 后的最终复跑（`mvn -q test`）：退出码 0；`target/surefire-reports/TEST-*.xml` 汇总 **51 tests / 0 failures / 0 errors / 0 skipped**（各类耗时合计 4.55 s：3.56 + 0.742 + 0.056 + 0.011 + 0.019 + 0.161 + 0.003）。`-q` 下日志里出现的调用栈来自“单路异常/超时”测试的有意异常日志，不是测试失败（failures/errors 为 0 可证）。

> 2026-12-27 增补 `GET /api/v1/action/state`（按观众 ID 读取喜欢/收藏/看完状态）后的复跑：`mvn -q test` 退出码 0；`target/surefire-reports/TEST-*.xml` 汇总 **52 tests / 0 failures / 0 errors / 0 skipped**（7 个测试类耗时合计 6.521 s），其中 `RecommendApiIntegrationTest` 为 15 条（新增状态契约、错误处理和上报后即时可见性测试）。上面 2026-12-23 的 51 tests 摘要保留为当时基线；当前数量以下表和本次复跑为准。

| 测试类 | 数量 | 类型 |
| --- | --- | --- |
| `QuotaFuserTest` | 9 | 单元（JUnit 5） |
| `RecallOrchestratorTest` | 6 | 单元 |
| `RankingServiceTest` | 5 | 单元 |
| `RerankServiceTest` | 8 | 单元 |
| `TitlesTest` | 3 | 单元 |
| `RecommendApiIntegrationTest` | 15 | 集成（`@SpringBootTest` + MockMvc + 内存 H2 + 夹具） |
| `TimeoutFallbackIntegrationTest` | 6 | 集成（可注入慢/异常通道验证超时与兜底） |
| **合计** | **52** | 31 单元 + 21 集成 |

- 干净环境可重复：集成测试使用 `src/test/resources/fixture/`（30 视频 / 7 用户 / 40 行为 / 110 相似对 / 30 热榜）+ `jdbc:h2:mem:...`，不读取 `.local/`、MovieLens 或网络，不依赖真实时钟（演示时钟固定为 `2027-01-15T08:00:00Z`）。
- 覆盖点（详见 [README](../README.md#测试)）：配额分配与融合去重、4 路并行/单路超时/整体超时/异常/全部失败、打分公式/新鲜度/下架黑名单、已看过滤/标题去重/同作者 2 条/同类目 4 条/窗口打散、接口成功/边界/错误体、`POST /action/report` 持久化及“下一次推荐立即生效”、`GET /action/state` 按 ID 回读 4/5/6 状态及错误处理、`rec_log` 归因、兜底 `missing_user`/`no_history`/`filtered_empty`/`overall_timeout` 等。
- 没有伪造指标：所有断言针对真实返回值/真实 H2 状态；超时用测试 bean 注入的延时通道产生，不依赖 `Thread.sleep` 竞速（夹具测试里另有放宽阈值，避免跨机 CI 抖动；具体见测试源码）。
- 未生成 JaCoCo/覆盖率报告；未专门统计代码覆盖率数字。

---

## 3. 基准方法

脚本：[`scripts/benchmark.py`](../scripts/benchmark.py)（仅 Python 标准库）。它驱动真实 HTTP 的 Spring Boot 进程，测量路径包含：Tomcat → `RecommendController` → 推荐链路（4 路召回、融合、排序、重排）→ H2 `rec_log` 同步插入 → JSON 序列化 → 回环响应。

### 固定速率（开放环，目标压测）

```bash
python scripts/benchmark.py --base-url http://127.0.0.1:8080 \
  --rate 1000 --concurrency 64 --duration 30 --warmup 8 \
  --users 6040 --seed 20261223 --target-qps 1000 --target-p99-ms 150 \
  --output docs/benchmarks/recommend-1000qps-run1.json
```

- 请求：`GET /api/v1/recommend?userId=<uniform 1..6040>&scene=home&count=20&device=web`；用户 id 按 `random.Random(seed * 1000 + worker_index [+7])` 均匀采样（有放回）。两轮 seed：20261223（run1）、20261224（run2）。
- **开放环固定速率**：总槽数 = `rate × duration` = 30,000；64 个 worker 通过带锁的共享计数器取下一个绝对时间槽 `started_at + slot/rate`，`sleep` 到点就发；若已落后，不等待、不降速（脚本按实际发出的请求计 `achieved_qps = 总请求 / 实际耗时`）——服务端跟不上时会体现在 achieved QPS < 目标，而不是被客户端悄悄限速。`deadline+0.5s` 之后未发的槽直接放弃。
- **延迟定义**：`t0` 在 `conn.request(...)` 前、`t1` 在 `resp.read()` 完整读完响应后；单位 ms，含服务端处理 + 本机回环传输；使用每个 worker 的 keep-alive 长连接（不包含每次新建 TCP 连接的握手；连接出错会关闭并重连）。**服务端 `costMs` 与客户端延迟是两个不同口径**，本文报告的是客户端观测延迟。
- **请求计数**：`requests` = 窗口内发出的全部请求（成功 + 错误）；`error_rate = errors / requests`。成功判定：HTTP 200、响应为 JSON、`items` 为非空 list；非 200 记 `http_<code>`，非法 JSON 记 `invalid_json`，空 items/结构错误记 `invalid_body`，传输异常按异常类名记入 `error_breakdown`。没有重试。
- **fallback 不是错误**：`fallback=true` 的 200 响应算成功，单独统计 `fallback_responses` / `fallback_rate`。空/无正反馈用户设计上走兜底。
- **分位数**：`scripts/benchmark.py` 的 nearest-rank 实现（`percentile()`，对升序成功延迟列表）。`sample_count` 只计成功请求（本次 0 错误，因此等于请求数）。
- **warmup**：先跑 8 秒**闭环**（64 worker 尽快发），其请求不进入统计；只用于 JIT/连接/页缓存预热。
- **QPS 判定**：见“结论速览”的脚本口径（≥ 目标的 99% 且 P99 ≤ 150 ms）。
- `--output` 的 JSON 同时保存 config、environment（hostname/platform/Python/cpu_count/服务端 health 快照片段）、result、slo。

### 闭环（容量补测）

```bash
python scripts/benchmark.py --base-url http://127.0.0.1:8080 \
  --rate 0 --concurrency 32 --duration 20 --warmup 5 --users 6040 --seed 20261223 \
  --output docs/benchmarks/recommend-closed-loop-c32.json
```

`--rate 0` 时每个 worker 收到响应后立刻发下一条（闭环、尽力而为吞吐）。这是 32 并发下“能跑到多快”的补充观察；**不是 SLO 达标测试**，因为闭环会主动制造排队，延迟比目标压测高。

### 200 用户回放（行为快照，不是相关性评估）

```bash
python scripts/eval_replay.py --users 200 --seed 42 --data-dir .local \
  --output docs/replay-200.json
```

`random.Random(42)` 从 `user_actions.csv` 的 6,040 个用户中无放回均匀抽 200 个，逐个调用 `recommend?userId=…&count=20&scene=home&device=web`；从 `.local/user_actions.csv` 读取每个用户 rating≥4（actionType≥4）的正反馈历史，统计返回视频与历史的交集等。**未做离线模型评估/CTR 指标**。

---

## 4. 固定速率目标压测结果

### 4.1 第 1 轮（seed 20261223，全新 H2 文件 + 首次加载后的首个 30 秒）

| 指标 | 数值 |
| --- | --- |
| target rate / concurrency / duration / warmup | 1000 QPS / 64 / 30 s / 8.02 s |
| requests（总请求，含错误） | **30,000** |
| elapsed / achieved QPS | 30.002 s / **999.9 QPS** |
| errors / error_rate | **0 / 0.0%**（`error_breakdown: {}`） |
| fallback responses / rate | 30 / 0.100% |
| latency mean | 2.43 ms |
| min / P50 | 0.45 / **1.66 ms** |
| P90 / P95 | 2.50 / 3.15 ms |
| **P99** | **12.65 ms** |
| P99.9 | 89.97 ms |
| max | 479.92 ms |
| latency samples | 30,000 |
| SLO 判定 | 目标 1000 QPS / P99 150 ms → `qps_met=true`（999.9 ≥ 990）、`p99_met=true` → **met=true** |

原始 JSON：[`docs/benchmarks/recommend-1000qps-run1.json`](benchmarks/recommend-1000qps-run1.json)

### 4.2 第 2 轮（seed 20261224，同进程，已累计前一轮及 warmup 的 rec_log 行）

| 指标 | 数值 |
| --- | --- |
| target rate / concurrency / duration / warmup | 1000 QPS / 64 / 30 s / 8.02 s |
| requests（总请求，含错误） | **30,000** |
| elapsed / achieved QPS | 30.001 s / **1000.0 QPS** |
| errors / error_rate | **0 / 0.0%** |
| fallback responses / rate | 7 / 0.0233% |
| latency mean | 1.93 ms |
| min / P50 | 0.49 / **1.64 ms** |
| P90 / P95 | 2.37 / 2.86 ms |
| **P99** | **6.40 ms** |
| P99.9 | 26.89 ms |
| max | 45.72 ms |
| latency samples | 30,000 |
| SLO 判定 | `qps_met=true`、`p99_met=true` → **met=true** |

原始 JSON：[`docs/benchmarks/recommend-1000qps-run2.json`](benchmarks/recommend-1000qps-run2.json)

### 4.3 两轮对比与解读

- 两轮都达到目标：P99 12.65 / 6.40 ms 远低于 150 ms，0 错误；平均延迟 2.43 / 1.93 ms，P50 1.66 / 1.64 ms。
- **差异明显**：第 1 轮的 P99.9（89.97 ms）和 max（479.92 ms）比第 2 轮（26.89 / 45.72 ms）高一截，说明存在约一次百毫秒级的长尾；两轮之间负载、数据库行数、同机其他进程都不同，未采集 JVM GC 日志/CPU 占用，**无法确定长尾具体来源**（可能候选：JVM GC、OS 调度、同机其他工作负载、H2 检查点等）。不应承诺“max < 50 ms”。
- 第 2 轮 P99 更低不表示“越跑越快”；只是两轮各自独立采样，样本量各 30,000 不足以给出稳定尾部估计。要得到可靠的 P99.9/容量结论需要更长时间、隔离机器的重复实验（未做）。
- fallback 率（0.100% / 0.0233%）来自随机采到无正向历史的用户：这些用户按设计走热门兜底，**不是错误**。按 seed 20261223 的 30,000 次请求中有 30 次兜底；seed 20261224 有 7 次。未记录这些 fallback 的 `fallbackReason` 分布（不猜测）。
- 请求是 `count=20`、`scene=home`、`device=web`、固定用户池 1..6040 的均匀采样；没有覆盖其他 scene/device/count、写接口、热点用户倾斜或恶意输入。
- 服务器日志未出现 ERROR/WARN/Exception；`error_breakdown` 为空。

---

## 5. 闭环容量补测（32 并发，20 秒）

> 目的：看非定速时这台机器/这个进程还能跑多快。闭环下延迟包含排队，**不能**拿 P99 51 ms 去对照 150 ms 的 SLO。

| 指标 | 数值 |
| --- | --- |
| mode / concurrency / duration / warmup | closed-loop / 32 / 20 s / 5.02 s |
| requests | **52,093** |
| elapsed / achieved QPS | 20.011 s / **2603.2 QPS** |
| errors / error_rate | **0 / 0.0%** |
| fallback responses / rate | 17 / 0.0326% |
| latency mean | 12.17 ms |
| min / P50 | 1.30 / 9.17 ms |
| P90 / P95 | 23.76 / 31.56 ms |
| **P99** | **51.03 ms** |
| P99.9 | 80.40 ms |
| max | 133.28 ms |
| latency samples | 52,093 |

原始 JSON：[`docs/benchmarks/recommend-closed-loop-c32.json`](benchmarks/recommend-closed-loop-c32.json)

- 32 并发下的最大值 133.28 ms 仍小于 150 ms（仅是这一次观测，不是保证）。
- 32 并发闭环平均延迟 12.17 ms × 2603.2 QPS ≈ 32（Little's Law 自洽），说明主要受客户端并发数限制；**没有继续探索更高并发/更多 worker 的极限**，不要把这个数字当系统容量上限。
- 本轮是同一 JVM、同一个 H2 文件（`rec_log` 已累计很多行）上的第三段测试；没有重启应用。

---

## 6. 200 用户在线回放（行为快照）

原始结果：[`docs/replay-200.json`](replay-200.json)（含 `perUser` 明细与指标定义）。指标定义以 JSON 里的 `metricDefinitions` 为准。

| 指标 | 实测 |
| --- | --- |
| 采样 | `random.Random(42)` 无放回抽 200 个用户（来自 `user_actions.csv` 的 6,040 人），每人 `count=20` |
| requests / errors | 200 / **0** |
| returned items | 4,000（200 × 20，全部满 20 条） |
| fallback users | **0** |
| distinct items returned | 449 |
| 主召回来源占比 | `hot` 1,676（41.90%）；`itemcf` 1,053（26.32%）；`tag` 1,052（26.30%）；`new` 219（5.48%） |
| 平均每用户去重类目数 | **7.75**（共 18 个类目） |
| 平均每用户去重作者数 | **18.32** |
| 平均命中已有正反馈（rating≥4 / actionType≥4） | **4.36 / 20**；177 / 200 用户至少命中 1 条 |
| 相邻同类目最长连续段（全体最大值） | 4 |
| 未返回已看 | 按重排规则过滤（近 7 天已看）；本次回放脚本未单独统计该交集，由单测/集成测试覆盖 |

解读与限制：

- 渠道占比接近“hot 30% 配额之外、itemcf/tag 因候选与打分更常占据排名前列”的预期；`new` 只占 5.5%（10% 配额，且新内容分数上限约 0.6，会被 hot/itemcf/tag 的高分项挤后）。这不是“准确率”，只是链路行为合理性的 sanity check。
- 平均 4.36 条命中用户已有正反馈，是用户兴趣复现的粗略信号；但推荐结果**并没有刻意排除旧正反馈**（只排除近 7 天已看），所以不能把该数字当作 CTR/留存提升证据。
- 没有 held-out 测试集、点击标签、人工标注或 A/B 实验；**不声称任何推荐质量/业务收益数字**。
- 同一次回放会写 200 行 `rec_log`；之后 `rec_log` 行数继续增加（未统计总数）。

---

## 7. 复现步骤

前置：JDK 21（或 17+）、Maven 3.9+、Python 3.9+ + `numpy`/`scipy`（只用于 `prepare_data.py`）；本仓库无 Docker/MySQL/Redis 依赖。

```bash
cd videorec

# 1) 生成与本文一致的数据（确定性；与 benchmark JSON 中 referenceEpochSeconds=1798027200 对齐）
python scripts/prepare_data.py --reference-time 2026-12-23T12:00:00Z

# 2) 测试（不需要 .local 或 MovieLens）
mvn test

# 3) 打包并从干净 H2 文件启动
rm -rf .local/db                      # 可选：确保空表；Windows 可用 PowerShell 删除 .local\db
mvn -DskipTests package
java -jar target/videorec-0.1.0.jar --videorec.data-dir=.local
# 等 /api/v1/health 返回 UP（本机约 13 秒）

# 4) 另开终端，第 1 轮
python scripts/benchmark.py --base-url http://127.0.0.1:8080 \
  --rate 1000 --concurrency 64 --duration 30 --warmup 8 --users 6040 --seed 20261223 \
  --target-qps 1000 --target-p99-ms 150 --output docs/benchmarks/recommend-1000qps-run1.json

# 5) 第 2 轮（不同 seed；先同一进程直接重跑）
python scripts/benchmark.py --base-url http://127.0.0.1:8080 \
  --rate 1000 --concurrency 64 --duration 30 --warmup 8 --users 6040 --seed 20261224 \
  --target-qps 1000 --target-p99-ms 150 --output docs/benchmarks/recommend-1000qps-run2.json

# 6) 闭环容量补测
python scripts/benchmark.py --base-url http://127.0.0.1:8080 \
  --rate 0 --concurrency 32 --duration 20 --warmup 5 --users 6040 --seed 20261223 \
  --output docs/benchmarks/recommend-closed-loop-c32.json

# 7) 回放（在基准之后；会新增 rec_log 行）
python scripts/eval_replay.py --users 200 --seed 42 --data-dir .local --output docs/replay-200.json
```

- 数据准备已实测可复现：以同一参数重跑到临时目录，`manifest.json` 完全相等，6 个 CSV 的 SHA-256 全部一致。
- 机器/数据/进程状态不同，复跑数值（尤其 P99.9/max 与 QPS 余量）会有差异；本文只对上述环境负责。
- 从其他目录启动时 `--videorec.data-dir` 必须指向 `videorec/` 的绝对路径，并同步覆盖 `spring.datasource.url`（见 README 配置表注释）。

---

## 8. 未测量 / 未验证 / 局限

- **只测了** `GET /api/v1/recommend`（`count=20`、`scene=home`、`device=web`、用户均匀采样）在 localhost 单机单实例的上限行为；没有测 `POST /api/v1/action/report` 的吞吐、混合读写、并发上报对推荐延迟的影响、`rec_logs` 查询。
- **时长有限**：固定速率 30 s、闭环 20 s；没有长时间稳定性/内存泄漏/GC/`rec_log` 增长后的性能回归测试（30 s 内未出现错误或明显劣化）。没有测 JVM 堆占用、CPU 使用率、线程数、H2 文件增长、磁盘 IO、GC 次数。未开 JFR/async-profiler。
- **环境非隔离**：同机有其他进程（含其他 Java 应用/agent 会话），内存空闲仅约 0.6 GB；没有独占机器、CPU pinning、禁用超线程等控制。run1 与 run2 的尾部差异说明环境噪声可能存在。
- **没有扩容/极限测试**：未用更高并发/更长预热/不同客户端机器/多实例；没有测冷启动第一个请求的延迟（启动导入约 13.3 s 单独记录）。
- **没有覆盖率数字**：未跑 JaCoCo；测试数 51 是真实计数，但“51 个测试”不等于“高覆盖率”。
- **没有生产级验证**：未接 Redis/MySQL/向量库/模型服务；未做鉴权/限流/安全测试/混沌故障注入（超时与异常通过可注入测试通道模拟）。
- **没有线上相关性/业务效果**：200 用户回放只是行为 sanity check；没有任何 CTR、留存、观看时长、GMV 类指标，不能声称推荐“更准”或带来收益。
- **没有压测目标与实测的混淆**：1000 QPS / P99 < 150 ms 是任务目标；结果是上面两轮各自 30,000 请求的真实记录；未将目标值写入结果字段。JSON 中 `slo` 字段来自 `--target-qps` / `--target-p99-ms` 的判定，原始数值独立可查。
- **未实现能力**（Redis、MySQL、向量召回、学习排序、在线更新、A/B、鉴权、容器化等）见 [README 的“实现 vs 计划”](../README.md#实现-vs-计划未实现项)，均未在本文以“已实现”口径出现。

---

## 9. 原始数据文件

| 文件 | 内容 |
| --- | --- |
| [`docs/benchmarks/recommend-1000qps-run1.json`](benchmarks/recommend-1000qps-run1.json) | 第 1 轮固定 1000 QPS：config / environment / result / slo |
| [`docs/benchmarks/recommend-1000qps-run2.json`](benchmarks/recommend-1000qps-run2.json) | 第 2 轮固定 1000 QPS（seed 20261224） |
| [`docs/benchmarks/recommend-closed-loop-c32.json`](benchmarks/recommend-closed-loop-c32.json) | 闭环 32 并发容量补测 |
| [`docs/replay-200.json`](replay-200.json) | 200 用户回放：指标定义、汇总、每用户明细（49.9 KB） |

> 所有 JSON 都由脚本在 2026-12-23 的真实运行中写出，未手工编辑；`hostname` 字段为 `mrl`，`server_health` 为运行时 `/api/v1/health` 的返回快照。
