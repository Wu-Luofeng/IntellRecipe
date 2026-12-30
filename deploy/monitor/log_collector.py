"""
将本地服务日志实时采集到云服务器 Elasticsearch。

等价于 Filebeat 的 log input + 少量 processor，但只有几 MB 内存。

【为什么应用不打日志文件】
应用只输出 stdout（12-Factor "logs as event streams"），由启动脚本重定向到
    logs/<service>-<port>.log
文件名里的端口就是实例身份。多实例部署时每个进程写自己的文件，物理上不存在
"两个写入者共享一个 inode"，因此不会有 O_APPEND 交错、轮转 rename 争抢等问题。

【本采集器的职责】
1. 自动发现：扫描目录里所有符合 <service>-<port>.log 的文件，不维护固定清单
   —— 起第二个实例、改端口、加服务，都不需要改这个脚本
2. 按文件记录读取偏移（state 落盘，重启不重读）
3. 以时间戳开头的行是新事件，其余行（异常堆栈）追加到上一条
4. 正则解析出 trace_id / level / thread / logger / instance，写入独立字段
5. bulk 写入 intellrecipe-logs-YYYY.MM.dd
6. 先写 ES 成功再推进偏移（at-least-once）：ES 抖动时本批会被重读，
   宁可重复也不能丢——日志丢一条就是永久失去排查线索，重复只是多占几 KB。

用法：
    python deploy/monitor/log_collector.py
"""
import json
import re
import time
import urllib.request
from datetime import datetime
from pathlib import Path

LOG_DIR = Path(r"E:\study\javaCode\springboot\IntellRecipe\logs")
STATE_FILE = Path(r"E:\study\javaCode\tools\collector-state.json")
ES_URL = "http://127.0.0.1:9200"

# 单轮最多读 2MB：防止 ES 长时间不可用后恢复时一次性吞几百 MB 撑爆 bulk。
# 没读完的部分留在原地，下一轮接着读。
MAX_READ_BYTES = 2 * 1024 * 1024

# 首次见到某文件时最多回看 8MB（正常单文件几百 KB）
INITIAL_LOOKBACK = 8 * 1024 * 1024

# 实例身份来自文件名：item-service-8082.log -> service=item-service, instance=8082
# 用非贪婪匹配，避免 intellrecipe-gateway-10010 被拆成 intellrecipe / gateway-10010
LOG_FILE_RE = re.compile(r"^(?P<service>.+?)-(?P<instance>\d+)\.log$")

# 索引模板：由采集器自己保证，因为它最清楚自己要写哪些字段。
# 不显式声明的话，ES 会给字段做"动态映射"——纯数字字符串 instance="8082" 会被推成
# text + keyword 子字段，于是 Kibana 里直接对 instance 聚合会报 fielddata 错误，
# 必须写成 instance.keyword 才行。这类"能查到但聚不了"的坑只会在做看板时才暴露。
INDEX_TEMPLATE = {
    "index_patterns": ["intellrecipe-logs-*"],
    "template": {
        "settings": {
            "index": {
                "number_of_shards": "1",
                # 单节点集群：副本必须为 0，否则集群永远 yellow（副本无处分配）
                "number_of_replicas": "0",
                "refresh_interval": "5s",
            }
        },
        "mappings": {
            "properties": {
                "@timestamp": {"type": "date"},
                "service": {"type": "keyword"},
                "instance": {"type": "keyword"},   # 实例身份：同一个 service 的多个端口
                "level": {"type": "keyword"},
                "trace_id": {"type": "keyword"},
                "thread": {"type": "keyword"},
                "logger": {"type": "keyword"},
                "host": {"type": "keyword"},
                "message": {"type": "text", "analyzer": "standard"},
            }
        },
    },
    "priority": 200,
}

# 2026-11-30 14:39:39.021  INFO [75b452e82ac144a1] [nio-8083-exec-2] c.Xxx : message
LINE_RE = re.compile(
    r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\w+)\s+"
    r"\[([^\]]*)\]\s+\[([^\]]*)\]\s+(\S+)\s+:\s?(.*)$"
)


def load_state():
    if STATE_FILE.exists():
        try:
            return json.loads(STATE_FILE.read_text(encoding="utf-8"))
        except Exception:
            return {}
    return {}


def save_state(state):
    STATE_FILE.parent.mkdir(parents=True, exist_ok=True)
    STATE_FILE.write_text(json.dumps(state), encoding="utf-8")


def decode_bytes(data):
    """
    日志文件在 Windows 上是 GBK（JVM 的 file.encoding 随系统区域走），
    而采集器原先硬用 UTF-8 解码，结果所有中文在 ES 里都是 "????" 乱码。

    这里先按 UTF-8 严格解码，失败再回退 GBK：
      - UTF-8 校验很严（非法续字节立刻报错），能成功解成 UTF-8 基本就是真的 UTF-8；
      - 纯 ASCII 行两种编码结果一致，不影响判断；
      - 将来把 JVM 改成强制 UTF-8 输出（-Dfile.encoding=UTF-8），这里无需再改。
    """
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return data.decode("gbk", errors="replace")


def discover():
    """扫描目录，返回 [(文件名, service, instance)]，不依赖硬编码清单"""
    found = []
    for p in sorted(LOG_DIR.glob("*.log")):
        m = LOG_FILE_RE.match(p.name)
        if m:
            found.append((p.name, m.group("service"), m.group("instance")))
    return found


def read_new_lines(name, state):
    """
    读取新增内容，返回 (完整行列表, 新偏移)。不修改 state —— 由调用方在
    bulk 成功后才提交，保证"写的日志一定进过 ES"。

    只消费到最后一个换行符为止：读到的最后一段可能是写了一半的行（进程正在写），
    也可能被截断在 UTF-8 多字节字符中间。这两种情况都不能当完整事件处理，
    否则会解析出半行日志，而且下次重读还会重复一遍。等它写完整再读。
    """
    path = LOG_DIR / name
    if not path.exists():
        return [], None
    size = path.stat().st_size
    if name not in state:
        state[name] = max(0, size - INITIAL_LOOKBACK)
    offset = state[name]
    if size < offset:          # 文件被轮转/截断，从头读
        offset = 0
    if size == offset:
        return [], None
    with open(path, "rb") as f:
        f.seek(offset)
        data = f.read(min(size - offset, MAX_READ_BYTES))
    cut = data.rfind(b"\n")
    if cut < 0:                # 整段还没写完一行，下一轮再来
        return [], None
    data = data[: cut + 1]
    return decode_bytes(data).splitlines(), offset + len(data)


def parse_events(service, instance, lines):
    """把行组装成事件：时间戳开头 = 新事件，其余 = 堆栈续行"""
    events = []
    current = None
    for line in lines:
        m = LINE_RE.match(line)
        if m:
            if current:
                events.append(current)
            ts, level, trace_id, thread, logger, msg = m.groups()
            # Gateway(WebFlux) 的 MDC 不传播，traceId 被手动拼在 message 开头： [id] GET /path -> 200
            if not trace_id:
                inline = re.match(r"^\[([0-9a-fA-F]{8,64})\]\s*(.*)$", msg)
                if inline:
                    trace_id = inline.group(1)
            current = {
                # 日志行里是东八区本地时间（logback %d 不带时区后缀），必须显式补 +08:00。
                # 否则 ES 会当成 UTC 解析，Kibana 按浏览器时区渲染时整体偏移 8 小时，
                # 表现为"面板大部分是空的"——查的时间段根本不是刚产生日志的时间段。
                "@timestamp": ts.replace(" ", "T") + "+08:00",
                "service": service,
                "instance": instance,
                "level": level,
                "trace_id": trace_id,
                "thread": thread,
                "logger": logger,
                "message": msg,
            }
        elif current:
            current["message"] += "\n" + line
    if current:
        events.append(current)
    return events


def bulk_index(events, index):
    """
    返回 True 表示可以提交读取偏移（本批不必重读），False 表示必须重读。

    区分"重试有意义"和"重试没意义"的失败，否则会陷入死循环：
      - 网络异常 / ES 不可用 / 5xx / 429  → 重读（过一会儿可能就好了）
      - 文档级 4xx（如 mapping 冲突）      → 不重读，打错误日志后跳过
                                              这种错误重试一万次也是一样的结果，
                                              卡在原地会让后面的日志永远进不来
    """
    if not events:
        return True
    payload = []
    for e in events:
        payload.append(json.dumps({"index": {"_index": index}}, ensure_ascii=False))
        payload.append(json.dumps(e, ensure_ascii=False))
    body = ("\n".join(payload) + "\n").encode("utf-8")
    req = urllib.request.Request(
        ES_URL + "/_bulk",
        data=body,
        headers={"Content-Type": "application/x-ndjson"},
    )
    try:
        raw = urllib.request.urlopen(req, timeout=20).read().decode("utf-8", "replace")
    except Exception as exc:
        print("[WARN] bulk 请求失败，本批将重读:", exc)
        return False

    try:
        resp = json.loads(raw)
    except Exception:
        # HTTP 通了但响应不可解析，多半是代理返回了错误页；反复重读也解不开，放行
        print("[WARN] bulk 响应无法解析，跳过本批:", raw[:200])
        return True

    if not resp.get("errors"):
        return True

    statuses = [it["index"].get("status", 200) for it in resp.get("items", [])]
    bad = [s for s in statuses if s >= 300]
    retryable = [s for s in bad if s == 429 or s >= 500]
    if retryable:
        print(f"[WARN] bulk 部分失败（{len(bad)} 条，含可重试状态 {sorted(set(retryable))}），本批将重读")
        return False
    print(f"[ERROR] bulk 有 {len(bad)} 条文档级错误（状态 {sorted(set(bad))}），重试无用，跳过")
    return True


def ensure_template():
    """
    启动时把索引模板推到 ES。幂等：重复执行只是覆盖成同一份定义。
    模板只对"之后新建的索引"生效，已存在的索引用不了——所以字段类型改过之后
    需要删索引重采，否则新旧 mapping 会一直不一致。
    """
    req = urllib.request.Request(
        ES_URL + "/_index_template/intellrecipe-logs",
        data=json.dumps(INDEX_TEMPLATE, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="PUT",
    )
    try:
        urllib.request.urlopen(req, timeout=10).read()
        print("[collector] index template 已同步（instance/service/level/trace_id 均为 keyword）")
    except Exception as exc:
        print("[WARN] index template 同步失败，继续采集:", exc)


def main():
    state = load_state()
    ensure_template()
    print(f"[collector] watching {LOG_DIR}  (按 <service>-<port>.log 自动发现)")
    while True:
        index = "intellrecipe-logs-" + datetime.now().strftime("%Y.%m.%d")
        batch, pending = [], {}
        for name, service, instance in discover():
            lines, new_offset = read_new_lines(name, state)
            if not lines:
                continue
            batch.extend(parse_events(service, instance, lines))
            pending[name] = new_offset
        if batch:
            # 先写 ES，成功才推进偏移。反过来的话，bulk 失败时这批日志就永久丢了。
            if bulk_index(batch, index):
                state.update(pending)
                save_state(state)
                print(f"[collector] indexed {len(batch)} events from {len(pending)} file(s)")
            else:
                print(f"[collector] 未提交偏移，{len(batch)} 条将在下一轮重读")
        time.sleep(2)


if __name__ == "__main__":
    main()
