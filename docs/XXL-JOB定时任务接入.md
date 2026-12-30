# XXL-JOB 定时任务接入

> 2026-12-01 落地。范围：`OrderCompensateTask`（item）、`DeadLetterSweepTask`（voucher）两个任务从本地 `@Scheduled` 迁到 XXL-JOB。

## 一、为什么引入

原来的 `@Scheduled` 有三个绕不过去的问题：

1. **多实例重复执行**。`@Scheduled` 是纯进程内的定时器，起两个实例就是两个定时器，各自到点就转。虽然业务侧靠状态 CAS 兜住了正确性，但会造成重复扫表、重复打日志。
2. **没有可视化和干预手段**。任务到底跑没跑、跑了几秒、失败了几次，只能去 grep 日志。想手动补跑一次也没有入口。
3. **没有失败重试与告警**。`@Scheduled` 抛异常就吞在本地，没人知道。

XXL-JOB 把"什么时候触发"这件事从每个进程里抽出来，集中到一个调度中心统一管理。

## 二、部署形态：调度中心必须与执行器同机

| 角色 | 是什么 | 部署形态 |
|---|---|---|
| 调度中心 `xxl-job-admin` | 带 Web 后台的独立服务，负责配置任务、按 cron 触发、记录执行日志 | **本机独立进程**，8088 端口 |
| 执行器 `xxl-job-core` | 嵌在业务服务里的组件，启动后主动向调度中心注册，被动等待"跑一下 xxxHandler" | **jar 依赖，不额外起进程** |

执行器的运行方式是：启动 → 向调度中心注册自己的地址 → 每 30 秒心跳 → 调度中心按 cron 算出该触发了 → 反向 HTTP 调执行器的 `/run` → 执行器找到对应的 `@XxlJob` 方法执行 → 回写执行结果。

**执行器是完全被动的**，但注册方向和执行方向相反：

```
执行器 ──注册/心跳（主动发起）──▶ 调度中心
调度中心 ──触发指令（反向 HTTP）──▶ 执行器
```

**这条反向连接决定了部署形态**：调度中心必须能主动访问到执行器的 IP。开发机没有公网 IP，云服务器上的容器永远不可能连进来。所以只要业务服务跑在本机，调度中心就必须一起待在本机，不能放在服务器容器里。

（早期版本曾把调度中心放进服务器容器、把 item/voucher 也一起推上服务器来迁就它，代价是每次改代码都要推 112MB 的 jar，且服务器内存吃紧。现改为本机部署，数据库仍通过 SSH 隧道连服务器的 `xxl_job` 库，配置不用重建。）

## 三、内存压缩（低配机器上必须做）

官方包不设堆上限，JVM 默认取物理内存 1/4，在 3.6G 的机器上约 900MB，是颗定时炸弹。三刀压到 229MB：

| 层面 | 措施 | 为什么 |
|---|---|---|
| JVM | `-Xms128m -Xmx128m`（固定堆）、`MaxMetaspaceSize=128m`、`ReservedCodeCacheSize=48m`、`MaxDirectMemorySize=32m`、`Xss512k` | 堆锁死上限，杜绝失控；元数据与代码缓存卡上限防膨胀 |
| 垃圾回收 | `+UseSerialGC` | 小堆上 G1 的卡表/region 结构要多占 30MB 左右，低频应用用 SerialGC 更划算 |
| 线程池 | `triggerpool.fast.max` 200→10、`slow.max` 100→5、Tomcat `threads.max` 200→20、Hikari 10→5 | **这是内存虚高的最大元凶**：默认备着 300 个调度线程，实际只有 2 个任务 |
| 数据 | `logretentiondays` 30→7 | 防 `xxl_job_log` 无限增长 |

实测（同机对照）：**默认参数 318.5MiB → 压缩后 221.9MiB，稳定运行 229MiB**。

## 四、任务迁移清单

| 任务 | 服务 | JobHandler | Cron | 阻塞策略 | 路由 |
|---|---|---|---|---|---|
| 订单补偿 | item | `orderCompensateHandler` | `0 0/1 * * * ?`（每分钟） | 单机串行 | FIRST |
| 超时关单 | item | `orderExpireHandler` | `0 0/1 * * * ?`（每分钟） | 单机串行 | FIRST |
| 今日推荐 | item | `recommendRefreshHandler` | `0 0 3 * * ?`（每天 3 点） | 单机串行 | FIRST |
| 死信清扫 | voucher | `deadLetterSweepHandler` | `0 0 * * * ?`（每小时整点） | 单机串行 | FIRST |

**为什么「超时关单」排在最优先迁**：它是几个任务里唯一"多实例会真出事"的——两个实例同时扫到同一批待关闭订单会重复调用取消，虽然 CAS 让它推不动，但会刷大量"订单状态已变化"的 ERROR。

### 唯一没迁的：ES 同步

`EsSyncTask`（10 秒一次）**刻意留在 `@Scheduled`**，理由：

1. 调度中心每 5 秒扫一轮待触发任务，10 秒一次的密度会把时间轮扫描和触发线程池长期占满；
2. 每次触发都是"HTTP 往返 + 带锁查库"，收益只是问一句"数据变了吗"，性价比极低；
3. 集中式调度适合**每分钟以上的低频关键任务**，高频探测留本地更合适。

它改用 **Redis 任务锁**保证多实例互斥，落在 `CacheClient#executeIfLocked`：

```java
boolean executed = cacheClient.executeIfLocked("lock:task:es-sync-ingredient", 60L, () -> {
    ingredientService.syncEs();
});
```

语义要点：

- **抢不到就跳过本轮，不排队**。定时任务 10 秒后还有一轮，排队等着上一轮结束没意义。
- 锁的 value 是 UUID，解锁走 Lua 比对删除，不会误删别人刚抢到的锁。
- TTL 60 秒的取舍：要大于任务最长耗时（正常几百毫秒），又要尽量短——持锁实例被 kill 时，其他实例最多等这么久。
- 这是"替换 ShedLock 的最小实现"，不引入新依赖。能力边界要说清：**只有互斥，没有持久化补偿**。

**"本轮跳过"的日志用 INFO 级**：单实例部署时永远不会出现，一旦出现就说明存在多实例竞争，属于运维需要知道的事实。

### 改造内容

- `pom` 引入 `xxl-job-core`（版本在根 pom 统一管理，2.4.1 与调度中心严格对齐）
- `intellrecipe-common` 新增 `XxlJobConfig`，用 `@ConditionalOnClass` + `@ConditionalOnProperty` 双条件控制生效，并设为 `provided` 依赖，不污染 gateway 这类纯网关模块
- 任务类去掉 `@Scheduled`，方法改标 `@XxlJob("xxxHandler")`，内部用 `XxlJobHelper.log(...)` 写执行日志、`handleFail(...)` 标记失败
- `RecommendTask` 的**启动预热**留在 `ApplicationRunner`（它依赖"本进程刚启动"这个时机，与调度中心无关），但把原来的 `Thread.sleep(10s)` 改成异步执行——原写法会阻塞 Spring 主启动线程，把"启动完成"硬拖后 10 秒

## 五、六个必须知道的坑

### 1. 执行器上报 IP：默认留空，跨机部署才写死

执行器注册时会上报一个"我在这，来调我"的地址。同机部署（调度中心与执行器都在本机）时留空最好，让 XXL-JOB 自动探测网卡。

**只有在跨机部署时才需要写死**：例如调度中心在 Docker 容器里、执行器在宿主机上，宿主机有 `10.1.0.15`、`172.17.0.1`、`172.18.0.1` 多个地址，自动探测可能挑中一个容器路由不到的，现象是**注册成功、但一调度就连接超时**；那种情况要固定成 `172.18.0.1`（`docker_default` 网桥网关，容器视角下的宿主机）。

现在配置里是 `${XXL_JOB_EXECUTOR_IP:}`，默认空 → 自动探测；需要跨机时用环境变量覆盖即可。

### 2. `fixedDelay` 和 cron 不是一回事

`@Scheduled(fixedDelay=60s)` 的语义是"上次跑完再等 60 秒"，天生不会自己套自己。cron 是"每分钟整点触发"，如果某轮跑了 90 秒，下一次触发点已经到了。

所以任务的**阻塞处理策略必须选「单机串行」**，后到的触发会排队等前一个跑完，语义才和原来对齐。

### 3. `misfire_strategy` 默认值会吞掉补跑

默认 `DO_NOTHING` 的语义是：任务过期（比如调度中心停机错过了触发点）就**直接跳过，只把下次时间往后推**，不会补跑。

验证时就踩了这个：手动把 `trigger_next_time` 置 0，任务并没有执行。改成 `FIRE_ONCE_NOW` 后立刻补跑成功。

对死信清扫这种"每小时一次、错过一次就少还一次库存"的任务，应该用 `FIRE_ONCE_NOW`。

### 4. `XxlJobHelper.log` 支持 `{}` 占位符

2.4.1 内部用的是 slf4j 的 `MessageFormatter`（不是 `MessageFormat`），所以 `{}` 是有效占位符，写法和 `log.info` 一致。

### 5. Windows 下执行日志会变成乱码 `æœ¬è½®`

`XxlJobHelper.log` 是把内容追加到执行器本地文件（`logs/xxl-job/日期/<logId>.log`），Windows 默认字符集是 GBK，而调度中心页面读文件时按 UTF-8 解码，中文就成了一堆 `æœ¬è½®æ— å¾…è¡¥å¿` 之类的乱码。

解决：执行器启动时加 `-Dfile.encoding=UTF-8`。已在 `work/start-services.sh` 里固化。

### 6. 执行器端口写死会让第二个实例"注册正常但调度 500"

这个坑最隐蔽，是实测中撞出来的：

```
14:25:00  job 2/4 → 200   （两个实例都在，看起来一切正常）
14:26:00  job 2/4 → 500   （停掉第二个实例之后，反而全挂了）
```

**根因**：`xxl.job.executor.port` 写死 9999。起第二个实例时，两个进程抢同一个端口——先绑上的那个才有端口，另一个 Netty 绑定失败。而**注册线程不依赖端口**，它照样每 30 秒上报"我在 10.243.77.70:9999"，注册表看着完全正常。

于是现状是：抢到端口的是实例 B，调度中心把活派给 9999，实际由 B 执行；一旦 B 被停掉，9999 消失，而 A 的绑定早已失败且**不会重试**，任务立刻全 500。

**修法**：端口改成 `${XXL_JOB_EXECUTOR_PORT:9999}`，由启动方按实例分配。`work/start-services.sh` 用 `server.port + 20000` 自动算（8082→28082、8092→28092），规则单一、永不撞车。

**排错口诀**：调度 500 但 `xxl_job_registry` 里有记录时，第一反应不是"网络问题"，而是 `curl` 一下那个上报的地址——如果连不上，就是执行器根本没在这个端口上监听。

## 六、验证数据

```
xxl_job_registry（本机部署，地址为执行器自动探测的网卡 IP）:
  intellrecipe-item     http://10.243.77.70:28082/
  intellrecipe-voucher  http://10.243.77.70:28083/

xxl_job_log:
  job 2 (orderCompensateHandler)   trigger_code=200  handle_code=200  每分钟
  job 3 (deadLetterSweepHandler)   trigger_code=200  handle_code=200  每小时
  job 4 (orderExpireHandler)       trigger_code=200  handle_code=200  每分钟
  job 5 (recommendRefreshHandler)  trigger_code=200  handle_code=200  每天 3 点

执行器日志 logs/xxl-job/2026-12-01/<logId>.log:
  76.log  本轮无超时待支付订单
  74.log  [RecommendTask] 开始刷新今日推荐食材 / 刷新完成
  3.log   死信清扫完成：保留阈值 24 小时，本轮放弃并补偿 0 条，耗时 347ms
```

**任务锁验证（EsSyncTask 多实例互斥）**

方法：用脚本手工 `SET lock:task:es-sync-ingredient NX EX 40` 占锁 32 秒，观察双实例（8082 + 8092）行为。

```
占锁前：8082 与 8092 各 0 次跳过（触发相位错开，都会抢到锁）
占锁中：8082 跳过 4 次，8092 跳过 4 次   ← 32 秒 / 10 秒 ≈ 3~4 轮，完全对上
释放后：8082 不再跳过，恢复正常执行
```

这说明两个实例确实在竞争同一把 Redis 锁，锁一被外部占住就双双让路。

**启动阻塞修复验证**：`RecommendTask` 的预热日志线程名从 `[main]` 变成 `[onPool-worker-9]`，主启动线程不再被 `sleep` 拖住。

## 七、运维备忘

| 项 | 值 |
|---|---|
| 启动调度中心 | `bash work/start-xxl-job-admin.sh`（另有 `stop` / `status`） |
| 后台地址 | `http://localhost:8088/xxl-job-admin`（本机直连，**不需要隧道**） |
| 默认账号 | `admin` / `123456`（**必须改**） |
| 数据库 | `127.0.0.1:3307/xxl_job`（SSH 隧道到服务器 MySQL，与业务服务同一个） |
| 执行器端口 | `server.port + 20000`（8082→28082、8083→28083、8092→28092），同机多实例不会撞车 |
| 通信令牌 | `IntellRc2026XxlJobToken`，调度中心启动参数与服务 `xxl.job.access-token` 必须一致 |
| 执行日志 | `logs/xxl-job/yyyy-MM-dd/<logId>.log`，保留 7 天 |

**服务启动顺序**：先起调度中心，再起业务服务。反了也能自愈（执行器每 30 秒重试注册），但那一轮调度会记 `trigger_code=500`。

**服务器内存**：调度中心与 item/voucher 已从服务器撤下，`available` 从 354MB 回到约 1.3GB，只保留 7 个中间件容器。

## 八、任务的固有代价

迁移后触发权完全交给调度中心：**调度中心挂了 / 执行器没注册上，任务就是不跑**，不会再像本地定时器那样"只要进程活着就会转"。

所以调度中心本身的可用性要当核心链路对待（`restart: always` 已配、MySQL 连接要监控）。如果后续要降低这个风险，可以给关键任务保留一条"本地定时 + 分布式锁"的降级路径。
