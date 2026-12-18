

# Beta 冲刺阶段成员二交付文档

> 阶段：Beta 冲刺
> 角色：语音接口 / 高并发设计 / 测试补充
> 更新日期：2026-12-17

## 1. 本阶段交付概述

Beta 冲刺阶段围绕“语音链路可用、系统稳定性可讲、关键闭环可测”三个目标，完成三项工作：

1. **语音接口改造**：接入真实百炼 ASR/TTS，打通 `ASR → Agent → 真实天气 → TTS` 全链路；
2. **高并发与高可用设计**：结合当前“无数据库、内存会话、单实例”的现状，输出分层演进设计文档，明确问题、方法与关键点；
3. **自动化测试补充**：为“行程修改与冲突复检”编排闭环补充 6 个测试用例，并将天气冲突 fixture 上提为共享基类，保证同口径回归。

---

## 2. 交付物清单

| 序号 | 交付物                 | 路径                                                    | 说明                                                         |
| ---- | ---------------------- | ------------------------------------------------------- | ------------------------------------------------------------ |
| 1    | 语音接口修改说明       | `docs/voice/语音接口修改说明.md`（按仓库实际路径）      | 链路、改动文件、冒烟问题与修复、最终配置、验证方式           |
| 2    | 高并发与高可用设计说明 | `docs/design/high-concurrency-design.md`                | 设计阶段文档，暂不实现；含问题、分层方案、关键点、实施优先级 |
| 3    | 行程修改与编排测试报告 | `docs/test/行程修改与编排测试报告.md`（按仓库实际路径） | 6 个编排用例、fixture 复用设计、运行结果与覆盖度自评         |

---

## 3. 语音接口改造（已实现并验证）

### 3.1 整体链路

```tex
硬件 WAV（16k/16bit/单声道）
  → 真实 ASR（DashScope paraformer-realtime-v2，WebSocket）
  → AgentService（DeepSeek：search_city + get_weather → OpenMeteo 真实天气）
  → 真实 TTS（DashScope CosyVoice-v2）
  → 返回 answer 文本 + WAV 音频（json 格式下为 audioBase64）
```

不再固定广州：ASR 识别用户说出的任意城市，交给 Agent 查询该城市真实天气。

### 3.2 代码改动

改动集中在 `backend/src/main/java/com/example/wea_trav_assistant/voice`：

| 文件                      | 改动                                                         |
| ------------------------- | ------------------------------------------------------------ |
| `DashScopeAsrClient.java` | JDK `HttpClient` + WebSocket 接入 `paraformer-realtime-v2`：`run-task → task-started → 逐帧发 PCM → finish-task → 解析 result-generated/task-finished` |
| `DashScopeTtsClient.java` | 接入 CosyVoice 非实时合成，返回 WAV（兼容 Base64 与 URL 下载两种返回） |
| `VoiceProperties.java`    | 新增 `apiKey`、`asrModel`、`ttsModel`、`ttsVoice` 配置       |
| `WavUtils.java`           | 新增 `readPcm()`，从 WAV 提取 PCM 供 ASR 使用                |
| `MockAsrClient.java`      | 去掉写死“广州”，改为中性桩文本，仅测试用                     |
| `application.properties`  | 语音 Key 与 LLM Key 分离、模型/音色配置、provider 开关       |

### 3.3 冒烟问题与修复

| 问题                         | 原因                                                         | 修复                                                         |
| ---------------------------- | ------------------------------------------------------------ | ------------------------------------------------------------ |
| 401 Key 混用                 | `voice.api-key` 误绑到存 DeepSeek Key 的 `DASHSCOPE_API_KEY` | 语音 Key 独立为 `DASHSCOPE_VOICE_API_KEY`，`resolveApiKey()` 兜底同步调整 |
| AccessDenied 模型未授权      | Key 访问模型范围未含 `paraformer-realtime-v2`                | 百炼控制台将 Key 权限改为全部或勾选该模型，确认开通实时识别、地域为华北2 |
| 超时：finish-task 缺 `input` | payload 发 `{}`，服务端不认音频结束                          | 改为 `{"input": {}}`                                         |
| 超时：音频瞬间灌入           | 8 秒音频紧循环一次发完，引擎挂起                             | 改为约 100ms/帧节奏发送，放独立后台线程避免阻塞读线程        |
| TTS `Model not exist`        | 默认 `cosyvoice-v1` 不存在，音色需带后缀                     | 模型改 `cosyvoice-v2`，音色改 `longxiaochun_v2`              |

### 3.4 最终配置与验证

```powershell
$env:DASHSCOPE_API_KEY = "sk-DeepSeekKey"          # LLM
$env:DASHSCOPE_VOICE_API_KEY = "sk-百炼Key"         # 语音
$env:VOICE_PROVIDER = "dashscrop"
```

```properties
voice.provider=${VOICE_PROVIDER:mock}
voice.api-key=${DASHSCOPE_VOICE_API_KEY:}
voice.asr-model=${VOICE_ASR_MODEL:paraformer-realtime-v2}
voice.tts-model=${VOICE_TTS_MODEL:cosyvoice-v2}
voice.tts-voice=${VOICE_TTS_VOICE:longxiaochun_v2}
```

验证结果：真实人声 WAV 输入后，ASR 识别“广州今天的天气怎么样？”，Agent 调 `search_city` + `get_weather` 查到真实天气，TTS 合成 WAV 返回；`mvn -o compile`、上下文加载、`VoiceChatServiceTest` / `VoiceChatControllerTest` / `AudioValidatorTest` 及全量测试通过。`VOICE_PROVIDER=mock` 可回退本地桩。

---

## 4. 高并发与高可用设计（设计阶段，暂不实现）

### 4.1 问题描述

当前为 Spring Boot 3 单体、单实例、**无数据库**、会话存本机内存。大量并发时先出问题的三处：

1. 外部 API（Open-Meteo、高德、大模型、ASR/TTS）配额与延迟；
2. 慢外部调用占用 Tomcat 线程与 HTTP 连接，导致排队或拒绝服务；
3. 内存会话导致重启丢失、无法多实例扩展。

本质：瓶颈在**外部依赖配额/延迟/失败传播**与**有状态导致扩展受限**，不在本机 CPU。

### 4.2 分层解决思路

| 层次   | 手段                     | 解决什么问题                   |
| ------ | ------------------------ | ------------------------------ |
| 接入层 | 限流、超时               | 防突发流量、防慢调用拖垮线程   |
| 缓存层 | 本地缓存 → Redis（演进） | 减少外部调用、降延迟与配额消耗 |
| 容错层 | 降级、重试、熔断         | 外部失败不崩溃、不返回假数据   |
| 状态层 | 会话外置（演进）         | 重启不丢、多实例扩展           |
| 运维层 | 健康检查、监控、压测     | 发现瓶颈、验证扩容             |

### 4.3 关键设计点

- **缓存**：Cache-Aside；天气 30min、景点列表 1h、详情 6h、路线 30min；当前用 `ConcurrentHashMap + TTL`，Redis 作为演进；
- **限流/超时**：限流落在 `/api/chat`、`/api/voice/chat`，令牌桶 2 次/秒、突发 5，超限 429；外部调用均设 connect/read timeout；
- **降级**：天气失败返回缓存或 `DATA_INCOMPLETE`；景点/路线失败返回 `API_UNAVAILABLE`；大模型失败走规则兜底；ASR/TTS 失败返回明确错误码；
- **原则**：不返回假数据、不把 null 当无风险、不静默失败；
- **无状态**：会话迁 Redis（key=`session:{sessionId}`，TTL 24h），Nginx 反代 + `/health` 摘除异常实例。

### 4.4 关键所在

1. 瓶颈在外部依赖，优先缓存 + 超时 + 降级；
2. 降级必须明确，`DATA_INCOMPLETE` / `API_UNAVAILABLE` 优于猜测正常；
3. 缓存防穿透/雪崩（空结果短 TTL、TTL 抖动）；
4. 限流优先落在耗时接口；
5. 扩展前提是无状态；
6. 分阶段：当前只落地超时 + 降级 + 本地缓存，Redis/限流/外置作为演进。

### 4.5 当前阶段实施优先级

1. 外部调用超时 + 失败降级；
2. 本地缓存天气/景点/路线；
3. 单机限流拦截器；
4. Redis 缓存、Session 外置、多实例（按用户量触发）。

---

## 5. 自动化测试补充（已实现并通过）

### 5.1 测试目标

验证“修改 → 复检 → 路线更新”编排闭环在复用冲突引擎前提下行为正确，覆盖：未确认、已确认、其他时段保留、修改后复检、路线更新，另加全室内定稿收尾用例。

### 5.2 Fixture 复用设计

将原 `WeatherConflictServiceTest` 内联的 `weather()` / `attraction()` / `item()` / `planWith()` 上提为包级基类 `ConflictTestFixtures`：

```
ConflictTestFixtures
   ├── WeatherConflictServiceTest        extends ConflictTestFixtures（原 19 用例行为不变）
   └── ItineraryModifyOrchestrationTest  extends ConflictTestFixtures（新增 6 用例）
```

好处：同口径（阈值与户外判定一致）、回归保护（原 19 用例全绿证明基类提取未改行为）、可扩展。

### 5.3 用例与结果

| 用例              | 覆盖点                                        | 结果 |
| ----------------- | --------------------------------------------- | ---- |
| C-01 未确认       | 存在阻断冲突不得定稿，投影含建议与原始 period | 通过 |
| C-02 已确认       | 户外改室内后复检无时段级冲突、无开放时间冲突  | 通过 |
| C-03 其他时段保留 | 只改命中时段，其余景点与时间原样保留          | 通过 |
| C-04 修改后复检   | 日级风险保留、时段冲突清零、投影去重          | 通过 |
| C-05 路线更新     | 时段替换后 routes 同步更新，无被删景点残留    | 通过 |
| C-06 全室内定稿   | 无时段级阻断，日级 HIGH 保留但不阻断定稿      | 通过 |

运行结果（离线、仅 conflict 包）：

```bash
cd backend
./mvnw -o test \
  -Dtest=WeatherConflictServiceTest,WeatherAlertToolTest,ItineraryModifyOrchestrationTest,ConflictTestFixtures \
  -Dsurefire.failIfNoSpecifiedTests=false
```

| 测试类                           | 用例数 |  失败 |  错误 |  跳过 |
| -------------------------------- | -----: | ----: | ----: | ----: |
| ItineraryModifyOrchestrationTest |      6 |     0 |     0 |     0 |
| WeatherAlertToolTest             |      3 |     0 |     0 |     0 |
| WeatherConflictServiceTest       |     19 |     0 |     0 |     0 |
| **合计**                         | **28** | **0** | **0** | **0** |

结论：**BUILD SUCCESS，28 用例全部通过**。

### 5.4 已知提示与后续建议

- `WeatherAlertToolTest` 运行时出现 Mockito self-attaching 与 byte-buddy 告警，属 JDK 25 + Mockito inline mock maker 已知提示，不影响断言；后续可在 surefire 配 `argLine` 显式挂 mockito agent；
- 测试阶段会触发 `openapi-generator-maven-plugin` 重新生成模型，属正常生命周期；
- 后续建议：编排逻辑稳定后抽成正式 `ItineraryOrchestrator` 服务类，本测试改为对其单测，断言不变；路线更新可补“交通偏好生效”用例；CI 中将 `conflict.*` 作为专属门禁。

---

## 6. 验收对照

| 验收项                   | 对应交付                                     | 状态 |
| ------------------------ | -------------------------------------------- | ---- |
| 语音链路真实可用         | 第 3 节，真实人声全链路验证通过              | ✅    |
| 语音异常处理可追溯       | 第 3.3 节 5 类问题原因与修复记录             | ✅    |
| 高并发问题描述与方案     | 第 4 节问题、分层方法、关键点、优先级        | ✅    |
| 高并发不夸大、不虚假实现 | 明确“设计阶段、暂不实现”，区分当前落地与演进 | ✅    |
| 编排闭环测试覆盖         | 第 5 节 6 个用例 + 覆盖度自评                | ✅    |
| 测试回归保护             | fixture 上提后原 19 用例全绿                 | ✅    |
| 测试结果可复现           | 命令、Surefire 汇总、耗时明细                | ✅    |

---

## 7. 本阶段未做 / 边界说明

1. 高并发方案**仅完成设计**，未引入 Redis/数据库，未做 Session 外置与多实例部署；
2. 语音接口真实 ASR/TTS 已通，但 ESP32 端当前仅解析 `answer` 文本显示 LCD，TTS 音频播放为后续扩展；
3. 编排逻辑目前由测试内辅助方法模拟，尚未抽成正式 `ItineraryOrchestrator` 服务类（已在后续建议中列出）；
4. Mockito 自附加告警未处理，不影响用例结果。

---

## 8. 一句话总结

Beta 冲刺阶段完成了**语音真实链路接入与 5 类冒烟问题修复**、输出了**结合无数据库现状的高并发分层演进设计**、并补充了**6 个编排闭环用例且 28 个冲突相关测试全绿**，三项交付均有文档、有验证、有边界说明。