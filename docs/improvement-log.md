# 改造日志：Webhook 失败事件定时补偿

## 0. 说明

- 上游项目：[TDuckCloud/tduck-survey-form](https://github.com/TDuckCloud/tduck-survey-form)（填鸭表单社区版 6.0，MIT License）。原项目的 README、LICENSE 与原作者信息均保留，未做修改。
- 本仓库为 `FourVisions` 的 fork，本次改造在分支 `feature/my-business-improvement` 上完成。
- 改造范围：只针对 Webhook 事件投递的可靠性，不改变原项目已有接口、表结构与业务功能。

## 1. 问题与改造前基线

### 1.1 原有链路

1. `UserFormDataServiceImpl.saveFormResult()`（`tduck-form`）在表单数据入库后调用
   `FormWebHookUtils.pushFormDataSaveWebHook()` 发布 `AddWebhookEvent` 事件；
2. `AddWebhookEventListener.recordWebhookConfig()`（`tduck-webhook`，`@Async` + `@EventListener`）查询 `webhook_config`，
   先向 `webhook_event` 表写入一条 `status=pending, retry_times=0` 的记录，再调用
   `WebhookSenderService.sendWebhook()`；
3. `WebhookSenderService.sendWebhook()` 使用 Spring `RetryTemplate` 最多尝试 3 次（退避 100ms、300ms），
   每次尝试都在 `finally` 中 `retry_times + 1` 并更新 `status`、`last_error`、`update_time`；
4. **此后没有任何代码再读取或处理 `webhook_event`**。原代码 `AddWebhookEventListener` 中留有注释：
   `// 先入库 后期考虑定时任务做补偿`。

### 1.2 改造前复现（2026-12-27）

- mock 接收端固定返回 HTTP 500；
- 调用公开提交接口 `POST /user/form/data/public/create`，返回 `code=200`（`fm_user_form_data.id=211738`）；
- `webhook_event.id=146` 的结果：

  | 字段 | 值 |
  |---|---|
  | status | `failed` |
  | retry_times | `3` |
  | last_error | `http 推送异常返回状态码不是200` |
  | create_time | 2026-12-27 00:12:06 |
  | update_time | 2026-12-27 00:12:07 |

- mock 在约 0.4 秒内收到 3 次请求后停止；**等待 70 秒后再次查询，状态与 `update_time` 均无变化**。

结论：内存重试耗尽后事件永久停留在 `failed`；若进程在“事件入库后、第一次发送前”异常退出，事件会停留在 `pending`，同样无人处理。

## 2. 改造方案

状态机：

```
pending ──发送成功──> success
   │
   └─发送失败──> failed ──定时补偿──> success
                   │
                   └─达到最大尝试次数 / 关联配置不存在或未启用──> dead
```

- 最大尝试次数：`WEBHOOK_EVENT_MAX_RETRY_TIMES = 6`（首次异步发送最多 3 次 + 补偿阶段最多再补 3 次）；
- `dead` 为终态，表示需要人工排查，不再自动重试；
- 定时补偿任务每 30 秒扫描一次（`fixedDelay`，`initialDelay` 均为 30 秒），筛选条件：
  - `status in (pending, failed)`
  - `retry_times < 6`
  - `update_time <= 当前时间 - 30 秒`（避开与首次异步发送并发；首次发送最长约 3 × 3 秒超时 + 退避）
  - 按 `id` 升序，`LIMIT 20`
- 对每条事件通过 `webhookConfigId` 调用 `WebhookConfigService.getById()` 从数据库读取最新配置（不经过 `getWebhookConfig()` 的本地 LFU 缓存）；
- 配置存在且启用：复用 `WebhookSenderService.sendWebhook()` 重新投递；
- 配置不存在或未启用：直接标记为 `dead`；
- `WebhookSenderService.sendWebhook()` 在 `retryTemplate.execute(...)` 结束后判断：若状态仍为 `failed` 且 `retryTimes >= 6`，标记为 `dead`。

## 3. 改动清单（提交记录）

| 提交 | 说明 | 文件 |
|---|---|---|
| `ab6bd79` | feat: 开启定时任务支持并定义 Webhook 事件最大重试次数与终态常量 | `tduck-api/.../TduckApiApplication.java`（+2）、`tduck-webhook/.../constant/WebhookEventConstants.java`（+11） |
| `cc3242a` | feat: 新增 Webhook 失败事件定时补偿任务 | `tduck-webhook/.../service/task/WebhookEventRetryTask.java`（新增） |
| `e21a487` | feat: Webhook 事件达到重试上限或配置失效时标记为 dead 终态 | `tduck-webhook/.../service/sender/WebhookSenderService.java`（+10）、`WebhookEventRetryTask.java`（+5/-1） |
| `71ab88c` | test: 为 Webhook 事件定时补偿任务补充单元测试 | `tduck-webhook/pom.xml`（+5）、`tduck-webhook/src/test/.../WebhookEventRetryTaskTest.java`（新增） |
| 本文档所在提交 | docs: 补充改造说明与改造日志 | `docs/improvement-log.md`、`README.md` |

改动的业务代码共 4 个文件（1 个新增、3 个修改），另加 1 个测试文件与 1 个 pom 测试依赖。

## 4. 验证记录

### 4.1 环境与工具

- Windows 11，JDK 8（Temurin 1.8.0_514），IntelliJ IDEA 自带 Maven 3.9.9，MySQL 8.0.41；
- 项目实际**不使用 Redis、MongoDB**（所有 pom 无 Redis 依赖；`CacheUtils` 基于 Ehcache；Mongo 模板按配置条件装配且默认不启用）；
- 数据库：`tduck`，导入 `doc/tduck-v6.sql`（19 张表）；
- 测试数据：管理员通过接口创建并发布测试表单（`form_key=ZfNRuIeI`），配置 `webhook_config.id=64`；
- mock 接收端：本地 Node HTTP 服务，环境变量 `FAIL_TIMES=N` 表示前 N 次返回 500、其余返回 200；
  地址使用 `http://lvh.me:18080/hook`（域名解析到 127.0.0.1，因为 `SsrfValidator` 会拦截 `localhost` 和私网 IP 字面量）；
- 提交入口：`POST /user/form/data/public/create`；
- 观察方式：MySQL 查询 `webhook_event`、应用日志 `WebhookEventRetryTask`、mock 请求日志。

### 4.2 改造后场景（最终代码）

| 事件 id | 场景 | 过程 | 最终状态 | mock 请求 |
|---|---|---|---|---|
| 151 | 正常返回 200 | 首次发送直接成功；等待 50 秒跨过调度周期后无变化 | `success, 1` | 1 次 200 |
| 152 | 前 4 次 500、第 5 次起 200 | 首次 3 次失败（failed,3）→ 补偿第 4 次失败、第 5 次成功 | `success, 5` | 3×500 + 1×500 + 1×200 |
| 153 | 历史遗留 pending（有效配置，update_time 为 10 分钟前） | 补偿任务直接投递成功 | `success, 1` | 1 次 200 |
| 149 | 永远返回 500 | 首次 3 次失败 → 补偿 3 次失败 → 达到上限 | `dead, 6` | 6 次；此后 40 秒无新增请求 |
| 150 | 发送前配置被禁用 | 首次 3 次失败 → 补偿任务发现 `enabled=false`，不发送，标记 dead | `dead, 3` | 仅首次 3 次 |
| 154 | 配置不存在（configId=999999） | 补偿任务发现配置为空，不发送，标记 dead | `dead, 0` | 0 次 |

事件 #152、#153、#154 在同一轮调度（2026-12-27 11:24:44）中处理，日志、mock 请求记录与数据库最终状态一致。

### 4.3 单元测试

```
mvn -pl tduck-webhook -am test

Running com.tduck.cloud.webhook.service.task.WebhookEventRetryTaskTest
Tests run: 4, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.706 s
BUILD SUCCESS
```

覆盖：配置启用时重发、配置禁用时标 dead 且不发送、配置不存在时标 dead 且不发送、没有可补偿事件时不做任何操作。

## 5. 已知限制

1. **单实例假设**：定时任务没有分布式锁；多实例部署时多个实例可能同时捞到同一事件并重复投递，需要引入抢占或分布式锁。
2. **至少一次投递语义**：补偿可能造成下游重复收到同一事件（例如下游已处理但响应超时）。下游应以事件 id（`webhook_event.id` / 请求体中的 `id`）做幂等。
3. **固定扫描周期**：补偿以 30 秒为周期，没有逐次递增的退避；补偿阶段最多再补 3 次。
4. **共享发送器的尝试次数**：`sendWebhook()` 每次调用固定最多尝试 3 次。若事件因异常中断时 `retry_times` 恰为 4 或 5，最后一次补偿可能使尝试次数略超过 6；终态判断为 `>= 6`，不影响最终进入 `dead`。
5. **成功不清空 last_error**：事件从 failed 变为 success 后，`last_error` 仍保留上一次失败信息（展示层小瑕疵）。
6. **配置被禁用后的新事件**：监听器在发送前会检查配置，禁用后不会再创建新事件；补偿任务只处理已经入库的历史事件。
7. **升级前遗留数据**：改造前产生的事件 #146 为 `failed, retry_times=6`，不会自动变为 `dead`（新代码只处理新产生的耗尽事件），如有需要可人工处理。
8. **批量规模**：每 30 秒最多处理 20 条，事件大量堆积时按 id 顺序逐步消化。

## 6. 本地复现验证步骤（简版）

1. 创建 `tduck` 数据库并导入 `doc/tduck-v6.sql`；
2. 使用 JDK 8 启动 `tduck-api/target/tduck-api.jar`，通过启动参数覆盖数据库密码（不要修改仓库中的配置文件）；
3. 管理员登录后创建表单、添加表单项并发布；
4. 启动 mock 接收端，通过 `POST /webhook/config/save` 配置 Webhook（`sourceType=form`、`sourceId=formKey`、`url=http://lvh.me:18080/hook`、`requestType=POST`、`enabled=true`）；
5. 调用 `POST /user/form/data/public/create` 提交数据；
6. 查询 `webhook_event` 的 `status`、`retry_times`、`update_time` 并对照日志观察补偿过程。
