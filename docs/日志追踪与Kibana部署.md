# 全链路日志追踪 + Kibana 部署说明

> 更新时间：2026-12-30
> 目标：一次请求从网关进来，跨多个微服务，所有相关日志用同一个 `traceId` 串起来，
> 集中到 ES，在 Kibana 里一次搜索就能看到完整调用链。

> **内存说明（2026-12-30）**：单机 4G 内存紧张，Kibana 常驻约 230MB（还会让 ES 堆多占 100MB+），
> 已从默认启动里摘掉（`docker-compose.yml` 里 `profiles: ["logs"]`、`restart: "no"`）。
> 日志照常采集进 ES；需要看板时再单独拉起：
> `cd docker && sudo docker compose --profile logs up -d kibana`，看完 `sudo docker stop intellrecipe-kibana` 即可。

---

## 一、现在的部署形态

```
本地浏览器 / curl
   │  http://127.0.0.1:10010
   ▼
Gateway(10010)  ──生成/透传 X-Trace-Id──►  user/item/voucher/diet/recipe
   │                                             │
   │  Feign 调用时把 traceId 塞进请求头             │
   │  ◄──────────────────────────────────────────┘
   │
   │  各服务只打 stdout，启动脚本重定向到 logs/<service>-<port>.log
   │  （文件名带端口 = 实例身份，多实例天然隔离；每行带 [traceId]）
   ▼
Python 采集器（本机，每 2 秒扫一次增量，按文件名自动发现）
   │  bulk 写入
   ▼
127.0.0.1:9200（SSH 隧道）──► 云服务器 Elasticsearch 7.17.24
                                    │
                                    ▼
                              Kibana 7.17.24（云端 5601）
                              http://127.0.0.1:5601（走隧道）
```

| 组件 | 位置 | 端口 | 说明 |
|---|---|---|---|
| Kibana 7.17.24 | 云服务器 Docker | 5601 | Node 堆限 512M，仅通过 SSH 隧道访问 |
| Elasticsearch 7.17.24 | 云服务器 Docker | 9200 | 单节点，堆 256M |
| 日志采集器 | 本机 Python | — | `deploy/monitor/log_collector.py` |
| 服务启动脚本 | 本机 Bash | — | `work/start-services.sh`，决定日志落到哪个文件 |
| SSH 隧道 | 本机 | 3307/6380/5672/9200/5601 | `deploy/local-dev/start-tunnel.ps1` |
| 本地 Nacos | 本机 | 8848 | 与云端注册中心隔离 |

Kibana 索引模式：`intellrecipe-logs-*`，时间字段 `@timestamp`。

---

## 二、traceId 怎么实现的

四个组件，覆盖"入口 → 进程内 → 跨服务"三段。

### 1. 网关入口：`TraceIdGlobalFilter`

`intellrecipe-gateway/.../filter/TraceIdGlobalFilter.java`

- 取请求头 `X-Trace-Id`，没有就生成 16 位（`IdUtil.fastSimpleUUID().substring(0,16)`）；
- 把 traceId 写进转发给下游的请求头；
- 同时回写响应头，前端/调用方出问题能把 id 直接给后端；
- 自己打一行访问日志：`[traceId] GET /path -> 200 (108ms)`。

**为什么网关不用 MDC**：Gateway 是 WebFlux（Netty + Reactor），线程会在多个 event loop 之间切换，
MDC 是 ThreadLocal 的，天然不传播。所以网关这层手动拼 traceId，不依赖 MDC。

### 2. 进程内：`TraceIdFilter`

`intellrecipe-common/.../trace/TraceIdFilter.java`

- Servlet Filter，`Ordered.HIGHEST_PRECEDENCE + 10`，排在所有过滤器之前；
- 有 header 就沿用，没有就生成（直连服务调试时）；
- `MDC.put("traceId", id)`，之后该线程所有日志自动带上，业务代码零侵入；
- `finally` 里 `MDC.remove()`，防止线程池复用串味。

### 3. 跨服务：`FeignTraceInterceptor`

`intellrecipe-common/.../trace/FeignTraceInterceptor.java`

- 全局 `RequestInterceptor`，所有 `@FeignClient` 自动生效；
- 从 MDC 取 traceId 塞进下游请求头；
- 没有它，B 服务会自己生成新 traceId，链路就断在服务边界。

### 4. 跨线程：`MdcTaskDecorator`

`intellrecipe-common/.../trace/MdcTaskDecorator.java`

- 提交任务时抓 traceId 快照，执行线程回放，结束清理；
- 给 `ThreadPoolTaskExecutor` 设置 `setTaskDecorator(new MdcTaskDecorator())` 即可；
- 解决异步任务日志断链 + 线程复用串味。

### 5. 日志格式

6 个服务的 `application.yml` 都加了：

```yaml
logging:
  pattern:
    console: "%d{yyyy-MM-dd HH:mm:ss.SSS} %5p [%X{traceId:-}] [%15.15t] %-40.40logger{39} : %m%n"
    file: "%d{yyyy-MM-dd HH:mm:ss.SSS} %5p [%X{traceId:-}] [%15.15t] %-40.40logger{39} : %m%n"
```

效果：

```
2026-11-30 14:39:38.485  INFO [75b452e82ac144a1] [nio-8083-exec-2] c.z.hikari.HikariDataSource : HikariPool-1 - Starting...
```

---

## 三、日志采集器

`deploy/monitor/log_collector.py`（替代 Filebeat，本机无需 Docker）

做的事和 Filebeat 的 log input 等价：

1. 按文件记录读取偏移（`E:\study\javaCode\tools\collector-state.json`），重启不重读；
2. 首次运行只回看最近 200KB，避免历史大日志灌爆 ES；
3. 以时间戳开头的行是新事件，其余行（异常堆栈）追加到上一条；
4. 正则解析出 `level / trace_id / thread / logger`；
5. 网关日志的 traceId 藏在 message 开头（`[id] GET ...`），单独兜底提取；
6. bulk 写入 `intellrecipe-logs-YYYY.MM.dd`。

启动：

```bash
cd E:/study/javaCode/springboot/IntellRecipe
python -u deploy/monitor/log_collector.py
```

---

## 四、怎么用

### 按 traceId 查完整链路

Kibana → Discover → 选索引模式 `intellrecipe-logs-*` → 搜索框输入：

```
trace_id: "75b452e82ac144a1"
```

或者直接查 ES：

```bash
curl -s "http://127.0.0.1:9200/intellrecipe-logs-*/_search" \
  -H "Content-Type: application/json" \
  -d '{"query":{"term":{"trace_id":"75b452e82ac144a1"}},"sort":[{"@timestamp":"asc"}]}'
```

### 常用查询

| 目的 | Kibana 查询 |
|---|---|
| 某服务错误 | `service: "voucher-service" and level: "ERROR"` |
| 某接口慢调用 | `message: "order/create" and message: "-> 200"` |
| 异常堆栈 | `level: "ERROR"` 后点开单条看 message 多行 |

---

## 五、启停顺序

```bash
# 1. 隧道（必须最先起）
powershell -ExecutionPolicy Bypass -File deploy/local-dev/start-tunnel.ps1

# 2. 本地 Nacos
powershell -ExecutionPolicy Bypass -File deploy/local-dev/start-nacos-local.ps1

# 3. 构建
mvn clean package -DskipTests

# 4. 六个服务（注意必须 unset SERVER__PORT，见下方坑）
unset SERVER__PORT && REDIS_PORT=6380 java -jar user-service/target/user-service-0.0.1-SNAPSHOT.jar
# ... item / voucher / diet / recipe / gateway 同理

# 5. 日志采集
python -u deploy/monitor/log_collector.py
```

### 必踩的坑：`SERVER__PORT` 环境变量

WorkBuddy 自身注入了 `SERVER__PORT=55876`。Spring Boot 的宽松绑定会把它解析成
`server.port=55876`，**覆盖所有 application.yml 的端口**，导致服务全部启动失败或端口错乱。
Nacos 也中过这个招（日志里随机端口 55876）。

启动任何 Spring Boot 进程前执行 `unset SERVER__PORT`。

---

## 六、Kibana 部署命令（已执行，供重建参考）

```bash
sudo docker run -d --name kibana --network docker_default --restart always \
  -p 5601:5601 \
  -e ELASTICSEARCH_HOSTS=http://intellrecipe-es:9200 \
  -e NODE_OPTIONS=--max-old-space-size=512 \
  -e XPACK_SECURITY_ENABLED=false \
  -e TELEMETRY_OPTIN=false \
  -e I18N_LOCALE=zh-CN \
  kibana:7.17.24
```

四个关键点：
- `NODE_OPTIONS=--max-old-space-size=512`：不加它会按物理内存要 1.4G，3.7G 的服务器直接爆；
- 版本必须和 ES 完全一致（7.17.24）；
- 端口绑定建议后续改成 `-p 127.0.0.1:5601:5601`，避免公网暴露；
- `XPACK_SECURITY_ENABLED=false`：单机开发不启用登录，所以**更不能暴露公网**。

---

## 七、过程中发现的安全问题（重要）

排查 Redis 报 `MISCONF` 时发现：

```
Failed opening the RDB file tj-agent (in server root dir /etc/cron.d) for saving: Permission denied
```

这是**典型的 Redis 未授权访问 RCE 手法**：攻击者把 `dir` 改成 `/etc/cron.d`、
`dbfilename` 改成 `tj-agent`，试图往 cron 写计划任务。

**已确认未成功**：
- `/etc/cron.d/tj-agent` 不存在（容器内权限不足，写入被拒）；
- 无挖矿/可疑进程；
- `~/.ssh/authorized_keys` 只有 2 条（用户自己的），root 无 key。

**已处理**：
1. `CONFIG SET dir /data`、`dbfilename dump.rdb`，`BGSAVE` 成功（status ok）；
2. 检查服务器上的 `redis.conf` 本身是干净的（攻击者只改了运行时状态）；
3. iptables 限制 6379 只允许 127.0.0.1：`DOCKER-USER` 链加 ACCEPT(127.0.0.1) + DROP(其他)。

**仍需处理（建议）**：
- `redis.conf` 里是 `bind 0.0.0.0` + `protected-mode no` + 弱密码 `123321`，建议改强密码、容器端口绑 127.0.0.1；
- 同样暴露公网的还有 3307(MySQL)、5672(RabbitMQ)、8848(Nacos)、9200(ES)，建议统一改为只监听 127.0.0.1 + SSH 隧道；
- iptables 规则重启会失效，需要 `netfilter-persistent save` 持久化。

---

## 八、第二轮：安全加固落地 + traceId 链路补齐（2026-11-30）

上一节列出的"仍需处理"已全部执行并验证。

### 8.1 安全加固

**端口收敛**：所有中间件的宿主机端口从 `0.0.0.0` 改为只绑 `127.0.0.1`，公网彻底不可达，
本地开发仍走 SSH 隧道，使用方式不变。

| 服务 | 原绑定 | 现绑定 |
|---|---|---|
| MySQL | `0.0.0.0:3307` | `127.0.0.1:3307` |
| Redis | `0.0.0.0:6379` | `127.0.0.1:6379` |
| Elasticsearch | `0.0.0.0:9200/9300` | `127.0.0.1:9200/9300` |
| Nacos | `0.0.0.0:8848/9848` | `127.0.0.1:8848/9848` |
| RabbitMQ | `0.0.0.0:5672/15672` | `127.0.0.1:5672/15672` |
| Kibana | `0.0.0.0:5601` | `127.0.0.1:5601` |

验证方式：从公网直连 9 个端口，全部 `CLOSED`；本地隧道 3307/6380/5672/9200/5601 全部 `OPEN`。

**Redis**（针对入侵事件的纵深防御）：
- `protected-mode` 由 `no` 改为 `yes`；
- `rename-command CONFIG ""`：入侵手法正是 `CONFIG SET dir /etc/cron.d`，禁用后彻底失效；
- `rename-command FLUSHALL/FLUSHDB ""`；`KEYS` 保留（`AdminController` 清缓存要用）；
- 密码由 `123321` 换为强口令，同步改到 5 个服务的 `application.yml` 默认值；
- 旧口令验证已失效、新口令 `PONG`。

> 注意：`redis.conf` 里的 `bind 0.0.0.0` 必须保留。docker 端口映射是 DNAT 到容器 IP，
> 容器内绑 `127.0.0.1` 会导致宿主机映射不通。公网隔离靠宿主机的 `127.0.0.1:6379:6379`。

**SSH**：
- `PasswordAuthentication no`、`PermitRootLogin no`、`MaxAuthTries 3`；
- 改前确认 `authorized_keys` 只有本机一把 key（指纹相同重复两条），无陌生 key；
- `sshd -t` 校验后 `systemctl reload ssh`；验证结果：密钥登录可用、密码登录返回
  `Permission denied (publickey)`。7 天内该机 SSH 爆破失败 3701 次，禁用密码后攻击面归零。

**Nacos 数据持久化**：原先未挂载 `/home/nacos/data`，容器重建即丢配置。
已导出并挂载 `./nacos/data`，重建后健康检查 200、端口收敛完成。

### 8.2 traceId 链路补齐

改造前的缺口：网关（WebFlux）日志行首是 `[]`，MQ 消费端是全新 traceId，链路在异步处断掉。

**（1）网关：显式绑定，而不是全局 Hook**

分析过三条路：
- `InheritableThreadLocal`：只在 `new Thread` 时复制父线程值，Reactor 的 event-loop 线程是复用的，不触发；
- `TransmittableThreadLocal`（TTL）：解决"向线程池 submit 任务"，而 Reactor 算子调度不走 submit 语义；
- `Hooks.onEachOperator` 全局还原：需要包装后仍保持 `Flux`/`Mono` 类型，Spring Cloud Gateway 内部有
  `(Flux)` 强转，返回自定义 `Publisher` 直接 `ClassCastException`；而 Reactor 3.4 的 `Flux` 并没有
  `lift()`，要做就得自己继承 `Flux` 写子类（Micrometer 的做法），侵入性过高。

最终实现：`doOnEach` 回调里显式 `bind` → 打日志 → `finally clear`。
`contextWrite` 仍把 traceId 写入 Reactor Context，保留语义，便于将来接入 Micrometer。

效果：`INFO [hook164910] [ctor-http-nio-3] TraceIdGlobalFilter : GET /ingredient/list -> 200 (1024ms)`

**（2）Feign**：原有 `FeignTraceInterceptor` 已生效，网关生成的 id 能传到被调服务。

**（3）MQ**：
- 生产：`TraceMessagePostProcessor` 挂在 `RabbitTemplate.setBeforePublishPostProcessors`
  （用 `BeanPostProcessor` 注入，兼容自动配置和手工 new 的实例），所有 `send/convertAndSend` 自动带 header；
- 消费：`@RabbitListener` 方法增加 `@Header(X-Trace-Id)` 参数，方法体首行 `bind`、外层 `finally clear`；
- 秒杀链路：`seckill.lua` 增加 `ARGV[4]=traceId` 并写入 `XADD stream.orders` 字段，
  `RedisStreamDispatcher` 从 Stream 记录取出后绑定再转发 MQ，`finally` 清理（该线程长期复用）。

验证：向 `voucher.direct` 投递带 `X-Trace-Id: mqtest165109` 的消息，消费日志为
`INFO [mqtest165109] [ntContainer#1-1] VoucherMqListener : 接收到订单消息...`

**（4）ES 索引模板**：原先 mapping 由动态推断，`service/trace_id/level` 都是 text，
Kibana 里按服务聚合直接报错。已建 `intellrecipe-logs-*` 模板，字段定为 keyword、`message` 为 text。
验证：`terms(service)` 聚合正常返回 6 个服务及各自条数。

### 8.3 顺带修掉的两个问题

1. **`.env` 丢失**：`docker/docker-compose.yml` 里用的是 `${REDIS_PASSWORD}`，但 `.env` 不在，
   密码实际是历史上硬编码进容器 `Cmd` 的。一旦重建容器，Redis 会变成**无密码**。
   已补齐 `docker/.env`（注意位置：compose 只读 `docker-compose.yml` 同级目录的 `.env`）。
2. **item-service 连不上 MQ**：`application.yml` 从未配置 `spring.rabbitmq`，一直用默认 `guest/guest`；
   服务端 `RABBITMQ_DEFAULT_USER=root`，重建后 guest 密码失效，报
   `PLAIN login refused: user 'guest' - invalid credentials`。已补齐 username/password。

### 8.4 环境坑备忘

- 工作区进程级存在 `SERVER__PORT=55876`，Spring Boot 宽松绑定会把它当 `server.port`，
  导致 Nacos 等服务绑到随机端口。启动前必须 `unset SERVER__PORT`。
- 构建前确认 C 盘有可用空间，空间耗尽时 Maven 会以 `EXCEPTION_IN_PAGE_ERROR` 崩溃，
  报错极具误导性（看起来像内存/字节码问题）。

---

## 九、第三轮：日志落盘改为纯 stdout（2026-12-01）

### 9.1 改了什么

改造前：`application.yml` 里配了 `logging.file.name: ${LOG_PATH}/item-service.log`，
由 logback 自己写文件并轮转。

改造后：**应用不写文件、不做应用内轮转，只输出 stdout**（12-Factor 的 "logs as event streams"）。
落到哪个文件由启动脚本决定：

```bash
SERVER_PORT=8082 java -jar item-service.jar >> logs/item-service-8082.log 2>&1
```

### 9.2 为什么必须改（多实例的真实风险）

固定路径的 `logging.file.name` 是一个**所有实例共用的常量**。只要同一服务的两个实例
cwd 相同，它们就会算出同一个路径、指向同一个 inode。这时有三层风险：

| 层 | 风险 | 说明 |
|---|---|---|
| 单次 write | 不覆盖 | `O_APPEND` 保证"移到末尾再写"在单次系统调用内原子 |
| 整行 | **半行交错** | 一条日志跨多次 write（长堆栈、缓冲边界）时，两个进程的片段会插在一起，采集端按行首时间戳切事件会解析失败 |
| 轮转 | **内容丢失** | 两个进程同时判断该轮转、同时 rename，一个成功另一个操作的可能是已被挪走的句柄，日志写进"已删除的 inode"，表现为文件莫名变少 |

Windows 上还更不可靠：`FILE_APPEND_DATA` 没有 POSIX `O_APPEND` 那样强的保证。

**结论：不要去"让共享变得安全"，而是取消共享。**
（logback 的 `prudent="true"` 能靠文件锁做到安全，但每次 write 都要抢锁，吞吐掉一个数量级。）

### 9.3 三层改动

| 层 | 文件 | 改动 |
|---|---|---|
| 应用 | 6 个 `application.yml` | 删 `logging.file` 与 `logging.logback.rollingpolicy`、`pattern.file`；加 `spring.output.ansi.enabled=never` |
| 启动 | `work/start-services.sh` | 统一 `SERVER_PORT=port java -jar ... >> logs/<service>-<port>.log` |
| 采集 | `deploy/monitor/log_collector.py` | 正则 `^(.+?)-(\d+)\.log$` 自动发现，解析出 `instance` 字段 |

`ansi.enabled=never` 不是可选优化：颜色转义码会插在行首，直接破坏采集器
`^时间戳` 的匹配，整条日志会被当成"上一条的续行"。实测本机重定向到文件时
Spring Boot 的 `detect` 已能自动关闭，但显式写死更保险。

### 9.4 顺带修掉的两个缺陷

**① 先记进度再写 ES → 会丢日志（at-most-once）**

原实现是 `save_state(state)` 后才 `bulk_index()`。ES 抖一下这批日志就永久丢了，
因为偏移已经推进，下一轮从新位置读，再也不会回头。

改为 **先写成功再提交偏移**（at-least-once）：失败就让偏移停在原地重读。
日志重复只是多占几 KB，丢一条就是永久失去线索。

同时区分了"重试有意义"和"重试没意义"的失败，否则会死循环：

```
网络异常 / ES 不可用 / 5xx / 429  → 不提交偏移，重读
文档级 4xx（如 mapping 冲突）      → 提交偏移，打 ERROR 后跳过
```

另加两条保护：单轮最多读 2MB（ES 长时间不可用后恢复不会一次吞几百 MB）；
只消费到最后一个换行符（读到写了一半的行或截断在多字节字符中间时不能当完整事件处理）。

**② 索引模板漏了 `instance` → 能查不能聚合**

ES 动态映射会把纯数字字符串 `instance="8082"` 推成 `text` + `.keyword` 子字段，
于是 Kibana 里直接对 `instance` 聚合报 fielddata 错误，必须写 `instance.keyword`。
这类"能查到但聚不了"的坑只在做看板时才暴露。

现在由采集器启动时自己 `PUT _index_template/intellrecipe-logs`（幂等），把
`instance`/`service`/`level`/`trace_id`/`thread`/`logger` 全部声明为 `keyword`。
模板只对新建索引生效，已存在的索引要删掉重采才能改 mapping。

### 9.5 验收（2026-12-01 实测）

同时起 `item-service:8082` 与 `item-service:8092`，各并发 40 个 `/ingredient/search`：

| 检查项 | 结果 |
|---|---|
| 跨实例污染 | 8082 文件里 `A8082-*` 出现 80 次、`A8092-*` 出现 **0** 次；反向同样 |
| 行完整性 | 两个文件各 80 行，无法解析的**半行 0 条** |
| 请求覆盖 | 编号 1~40 全部落位，无丢失 |
| ES 区分 | `item-service` 按 `instance` 聚合：8082 有 121 条、8092 有 117 条 |
| traceId 反查 | `A8082-7` 两条日志都在 `instance=8082`，`A8092-7` 都在 `instance=8092` |
| 网关分流 | 12 次请求后两实例各新增 **4578 字节**（各 6 次，轮询均衡） |
| Nacos | `192.168.12.1:8082`、`192.168.12.1:8092` 均 `healthy=true` |

### 9.6 还没解决的多实例问题

日志落盘只是多实例的一半。**另一半是 6 个 `@Scheduled` 定时任务会重复执行**
（`EsSyncTask` / `OrderExpireTask` / `OrderCompensateTask` / `DeadLetterSweepTask`），
方案见 `docs/本地多实例与可观测性改造方案.md` 阶段二（推荐 ShedLock）。

起双实例验证时，两个实例会同时跑 `EsSyncTask`（10s 一次），确实会重复写 ES 索引。

### 9.7 运维备忘

- 启动统一用 `bash work/start-services.sh`（无参起默认六件套，`item-service:8092` 起额外实例，
  `stop` 按 pid 文件停止，`list` 看在跑哪些）
- 日志文件：`logs/<service>-<port>.log`；旧命名的文件已归档到 `logs/archive/`
- 采集器自动发现新文件，**加实例、改端口都不用改采集器代码**
- 重建索引时历史日志会丢（模板只对新索引生效）。本次重建前 12:13 之前的日志
  在 `logs/archive/*.legacy` 里还留着原始文本，需要时可用一次性脚本补采
