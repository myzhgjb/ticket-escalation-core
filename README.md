# 客服工单升级与跨时区等待（Ticket Escalation）

把"客户提交工单 → 分诊 → 处理 → 等客户补充 → SLA 超时自动升级 → 人工审批赔付 → 解决关单"这条真实客服链路做成可恢复的长任务：跨时区只算客服在线时段、升级通知严格幂等、每一步落检查点。

---

## 一、这个项目想解决什么

客服 SLA 的坑几乎都不在"算一个倒计时"上，而在长任务的时间语义：

- 客户在洛杉矶周五晚上 8 点提工单，上海客服已经下班。如果按日历时间计时，周一上班时这张 P1 工单已经"超时 60 小时"；
- 客服要等客户补日志，工单进入 `WAITING_CUSTOMER`。等待期如果继续计时，责任会算到客服头上；客户回复后又要从零重算，承诺时长就形同虚设；
- 每天定时扫描超时工单时，同一张单可能被扫到几十次。如果每次都发升级短信，客户会被轰炸；
- 赔付、强制升级这类敏感动作必须有主管审批，且审批队列重启后不能丢；
- 服务重启、进程被 `kill -9` 时，工单不能重复创建、不能丢状态。

本项目把上面每一条都做成了可运行代码：`SlaClock` 做跨时区值班窗口计时，`TicketEngine` 做状态推进与升级判定，`IdempotencyService` 保证同级别只通知一次，`ApprovalGate` 做人工门禁。

---

## 二、核心工程点

### 1. 跨时区 SLA：只累计客服在线时段

问题：客户与客服不在同一时区，日历时间不能代表"承诺响应时长"。

做法：`SlaClock.businessSeconds(from, to, zone, 09:00, 18:00)` 把区间按客服所在时区（Asia/Shanghai）逐日展开，只累计工作日 09:00–18:00 的秒数；客户时区只用于时间线里的换算说明（例如"客户时间比客服晚 16 小时"）。

效果：夜间/周末提交的工单不会被算成超时。测试里验证了周五 17:00 → 周一 10:00 只累计 2 小时，夜间 22:00 → 次日 09:30 只累计 30 分钟。

### 2. 暂停/恢复计时：等待客户不背锅

问题：`WAITING_CUSTOMER` 期间继续计时会制造虚假超时；简单清零又会丢掉已经消耗的时间。

做法：工单把 SLA 拆成 `已累计秒数 + 当前计时段起点`。转等待客户时把当前段折算进累计值并清空起点（暂停），客户回复时用新起点继续（恢复）。暂停期间无论过多久，`consumedSeconds` 都不再增长。

前端顶部倒计时条会显示"计时已暂停"，并给出"距离自动关单还剩多少小时"。

### 3. 自动升级三级规则 + 幂等通知

问题：升级规则容易写成散落的 if，且重复扫描会重复发通知。

做法：

| 触发条件 | 升级级别 |
|---|---|
| SLA 消耗 ≥ 100% | L1 超时提醒 |
| 回复轮次 ≥ 3 且消耗 ≥ 50% | L2 团队升级 |
| VIP 客户消耗 ≥ 60% | L2 团队升级 |
| VIP 客户消耗 ≥ 100% | L3 管理层介入 |

取所有命中条件的最高级别。通知按"工单号 + 级别"生成幂等键（内容指纹带优先级与客户），写入幂等账本 `RUNNING → DONE`。同一张工单被扫描 3 次，L1 通知仍只发 1 条——测试 `escalationNotificationIsIdempotent` 直接断言审计里 `notify_level` 只有 1 条。

### 4. 检查点与崩溃恢复

每完成一步（create / triage / start_work / escalate / notify / wait / reply / resolve / close）追加一条 JSONL，包含 seq、step、state 与完整工单快照。写失败直接抛异常中止，不允许"以为写成功了"继续跑。

读取时逐行解析，崩溃留下的半行 JSON 自动跳过。服务启动时 `@PostConstruct` 扫描未完结 run 并重建内存上下文；`resume` 接口从最后一条检查点续跑，测试里验证恢复后工单总数仍为 1（不重复建单）。

### 5. 人工审批门禁

赔付属于"花钱"的敏感动作：`requestCompensation` 只创建审批并冻结工单（`awaitingApproval=true`），不直接打款；`approve` 才走幂等入账（幂等键 = 审批号 + 摘要），`reject` 回滚。审批队列落盘 `approvals.json`，重启后 `load()` 重新加载；重复决策直接抛异常。

---

## 三、架构

```
┌────────────────────────────────────────────────────────────┐
│  浏览器工作台（原生 HTML/CSS/JS）                            │
│  看板 · SLA 倒计时 · 升级路径 · 时间线 · 审批卡              │
└───────────────────────┬────────────────────────────────────┘
                        │ fetch /api/*
┌───────────────────────▼────────────────────────────────────┐
│ TicketController（读写接口分离，统一异常出口）                │
└───────────────────────┬────────────────────────────────────┘
                        │
┌───────────────────────▼────────────────────────────────────┐
│ TicketEngine                                               │
│  状态推进 → 计时/暂停 → 升级判定 → 幂等通知 → 检查点 → 审计  │
└──┬──────────┬──────────┬──────────┬──────────┬─────────────┘
   │          │          │          │          │
Checkpoint  Idempotency Approval   Audit     SlaClock
  JSONL       账本      队列        JSONL     跨时区窗口
```

状态流转：

```
NEW ──分诊──► TRIAGED ──开工──► IN_PROGRESS ──超时──► ESCALATED
                                      │  ▲                │
                              转等待  │  │ 客户回复        │ 解决
                                      ▼  │                ▼
                              WAITING_CUSTOMER ──72h──► CLOSED
                                      │
                                      └──解决──► RESOLVED ──关单──► CLOSED
```

非法跳步（如 `NEW → RESOLVED`、`CLOSED → 任意`）由 `TicketState.requireTransitionTo` 拒绝。

---

## 四、目录结构

```
ticket-escalation
├── pom.xml
├── README.md
├── screenshots
│   ├── 01-workbench.png
│   └── 02-approval-gate.png
└── src
    ├── main
    │   ├── java/com/myzhgjb/ticket
    │   │   ├── TicketAgentApplication.java
    │   │   ├── statemachine/TicketState.java
    │   │   ├── domain/{Ticket,TicketEvent,SlaClock,SlaPolicy}.java
    │   │   ├── checkpoint/{Checkpoint,CheckpointStore}.java
    │   │   ├── idempotency/IdempotencyService.java
    │   │   ├── approval/{PendingApproval,ApprovalGate}.java
    │   │   ├── audit/AuditService.java
    │   │   ├── engine/{TicketEngine,CrashSimulatedException}.java
    │   │   └── api/TicketController.java
    │   └── resources
    │       ├── application.yml
    │       └── static/{index.html,style.css,app.js}
    └── test/java/com/myzhgjb/ticket
        ├── Fixture.java
        ├── SlaClockTest.java
        └── TicketFlowTest.java
```

---

## 五、运行

### 1. 环境要求

- JDK 17
- Maven 3.9+
- 不需要数据库、不需要 npm、不需要联网（无 CDN）

### 2. 打包

```bash
export PATH="$HOME/.workbuddy/binaries/maven/apache-maven-3.9.9/bin:$PATH"
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B clean package -DskipTests
```

真实输出（节选）：

```
[INFO] Building ticket-escalation 1.0.0
[INFO] --- jar:3.3.2:jar (default-jar) @ ticket-escalation ---
[INFO] Building jar: .../target/ticket-escalation-1.0.0.jar
[INFO] BUILD SUCCESS
```

### 3. 启动

```bash
java -jar target/ticket-escalation-1.0.0.jar --server.port=8141
```

真实启动日志（节选）：

```
Tomcat initialized with port 8141 (http)
o.s.b.a.w.s.WelcomePageHandlerMapping : Adding welcome page: class path resource [static/index.html]
Tomcat started on port 8141 (http) with context path ''
Started TicketAgentApplication in 3.236 seconds (process running for 3.864)
```

### 4. 打开工作台 / 调接口示例

浏览器访问 `http://127.0.0.1:8141/`，首次加载会自动生成 7 张演示工单（也可点「生成演示数据」）。

```bash
# 创建工单
curl -X POST http://127.0.0.1:8141/api/tickets -H "Content-Type: application/json" \
  -d '{"subject":"支付回调超时","customer":"星环科技","customerZone":"America/Los_Angeles","vip":true,"priority":"P1","category":"线上故障"}'

# 推进（分诊 → 开工 → 评估升级）
curl -X POST http://127.0.0.1:8141/api/tickets/TK-xxxx/advance

# 扫描：自动关单 + 重新评估升级
curl -X POST http://127.0.0.1:8141/api/scan

# 提交赔付审批 → 主管批准
curl -X POST http://127.0.0.1:8141/api/tickets/TK-xxxx/compensation \
  -H "Content-Type: application/json" -d '{"amountYuan":500,"reason":"SLA 超时补偿"}'
curl -X POST http://127.0.0.1:8141/api/approvals/AP-xxxx/approve \
  -H "Content-Type: application/json" -d '{"operator":"客服主管","comment":"同意"}'
```

### 5. 跑测试

```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY mvn -B test
```

真实结果：

```
[INFO] Tests run: 8, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.ticket.SlaClockTest
[INFO] Tests run: 16, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.ticket.TicketFlowTest
[INFO] Tests run: 24, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

---

## 六、运行截图

### 01-workbench.png — 工单看板与 SLA 倒计时

![](screenshots/01-workbench.png)

从图里能看到：

- 7 列看板按状态分列：新工单 / 已分诊 / 处理中 / 等待客户 / 已升级 / 已解决 / 已关单，每列带计数；
- 卡片上的迷你 SLA 条按绿 / 黄 / 红着色，P3 超时单显示 63%，右侧大环 + 横条同步展示"已用 300 / 目标 480 分钟"；
- 升级路径 L0→L3 节点中，L1、L2 已点亮，L3 未触发，右侧红字说明触发原因；
- 时间线里每条客户相关事件带紫色时区换算说明（"客户时间比客服晚 16 小时"）；
- 底部检查点列表 7 条（create → triage → start_work → escalate_L2 → state_escalated → notify_L1 → notify_L2）。

### 02-approval-gate.png — VIP 超时 L3 与赔付审批

![](screenshots/02-approval-gate.png)

从图里能看到：

- 选中 VIP 客户工单后 SLA 环显示 100% 红色，标题"已超出 SLA"，目标 60 分钟已用 76 分钟；
- 升级路径 L1 / L2 / L3 全部点亮，L3 为当前节点，说明同时命中"SLA 超时 + VIP 60% + VIP 超时"；
- 右侧赔付审批卡显示 PENDING、审批号、金额与"批准 / 驳回"按钮（审批是工单真正的暂停点）；
- 时间线显示两条幂等通知（L1/L2 各一次，含 12 位幂等键前缀与回执号），以及 approval_pending 事件；
- 底部检查点里能看到 notify_L3 与 approval_pending 都已落盘。

---

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | KPI、SLA 政策、审计事件、检查点 run 数 |
| GET | `/api/tickets` | 工单列表（含 SLA 计算后的视图字段） |
| GET | `/api/tickets/{id}` | 工单详情 + 检查点 + 审计 + 挂起审批 |
| POST | `/api/tickets` | 创建工单 |
| POST | `/api/tickets/{id}/advance` | 推进（分诊 / 开工 / 评估升级） |
| POST | `/api/tickets/{id}/wait` | 转等待客户（暂停计时） |
| POST | `/api/tickets/{id}/reply` | 客户回复（恢复计时） |
| POST | `/api/tickets/{id}/resolve` | 标记解决 |
| POST | `/api/tickets/{id}/close` | 关单 |
| POST | `/api/tickets/{id}/compensation` | 提交赔付审批 |
| POST | `/api/tickets/{id}/crash?after=2` | 模拟进程被强杀 |
| POST | `/api/tickets/{id}/resume` | 从检查点恢复 |
| POST | `/api/scan` | 扫描：自动关单 + 重新评估升级 |
| GET | `/api/approvals` | 待审批队列 |
| POST | `/api/approvals/{id}/approve` | 批准（幂等入账） |
| POST | `/api/approvals/{id}/reject` | 驳回 |
| GET | `/api/audit?ticketId=` | 审计日志 |
| GET | `/api/policy` | SLA 优先级政策 |
| POST | `/api/demo` | 生成演示数据 |
| POST | `/api/reset` | 清空演示数据 |

---

## 八、实测数据

演示数据（7 张工单）实测：

| 指标 | 数值 | 说明 |
|---|---|---|
| 工单总数 | 7 | 覆盖 7 种状态中的 6 种 |
| 未完结 | 5 | 含 1 张等待客户 |
| 已升级 | 2 | VIP 工单 L3、多轮未解决 L2 |
| 已超时 | 1 | P1 超出 60 分钟值班时长 |
| 升级通知 | 5 条 | L1/L2/L3 逐级各一次，重复扫描不增 |
| 检查点 | 7 个 run | 每张工单的完整链路 |
| SLA 达标率 | 100% | 已解决的 1 张在目标内完成 |
| 单测 | 24 项全绿 | 4.728s 跑完（手工装配，不起 Spring） |

崩溃恢复实测：P2 工单在第 2 步后强杀，内存上下文丢弃，`resume` 从第 3 条检查点恢复，工单总数仍为 1，检查点只追加不回退。

---

## 九、与原版/理想方案的差距

- 通知、审批、入账都是进程内模拟（写本地 JSONL/JSON），没有接真实短信网关与财务系统；
- 值班时段是全局配置，尚未支持按技能组/节假日日历差异化；
- 自动关单只按等待时长判定，未接入"客户已读/未读"等更细的信号；
- 状态推进由接口触发（便于演示），真实系统应挂定时任务 + 消息队列；
- 未实现多租户隔离与权限模型，审计里的 operator 是前端传值。

## 十、许可

MIT
