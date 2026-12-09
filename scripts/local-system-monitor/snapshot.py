"""Build the browser view from aggregate receipts. No network or database access here."""
import datetime as dt
import json
import math
from pathlib import Path

from business import business_rows
from evidence import evidence_rows, mapping, timestamp

TITLES = {"flows": "业务链路", "models": "模型渠道", "tasks": "任务队列",
          "infra": "基础设施", "finance": "支付与积分"}
LIVE_AGE = 35


def read_json(path):
    try:
        with path.open("rb") as f:
            data = f.read(512 * 1024 + 1)
        if len(data) <= 512 * 1024:
            return mapping(json.loads(data))
    except (OSError, ValueError, RecursionError):
        pass
    return {}


def latest_sample(path):
    # The legacy collector appends one JSON line. Ignore unfinished writes.
    try:
        with path.open("rb") as stream:
            stream.seek(0, 2)
            end = stream.tell()
            stream.seek(max(0, end - 128 * 1024))
            lines = stream.read().split(b"\n")
        for line in reversed(lines[:-1]):
            try:
                row = mapping(json.loads(line))
            except (ValueError, RecursionError):
                continue
            if timestamp(row.get("utc")):
                return row
    except OSError:
        pass
    return {}


def epoch_stamp(value):
    if type(value) in (int, float):
        try:
            return dt.datetime.fromtimestamp(value, dt.timezone.utc).isoformat()
        except (ValueError, OverflowError, OSError):
            pass
    return None


def metric(label, value, detail, at, level="normal", ttl=LIVE_AGE):
    return dict(label=label, value=str(value) if value is not None else None,
                detail=detail, observedAt=timestamp(at), maxAgeSeconds=ttl,
                level=level if value is not None and timestamp(at) else "unknown")


def authentication(nodes):
    samples = [mapping(n.get("authMetrics")) for n in nodes]
    stamps = [epoch_stamp(s.get("observedAt")) for s in samples]
    at = min(stamps) if all(stamps) else None
    ready = (at and all(s.get("available") is True and s.get("complete") is True
                        and s.get("windowSeconds") == 300 for s in samples)
             and abs(samples[0]["observedAt"] - samples[1]["observedAt"]) <= 20)
    reason = "近 5 分钟 · A/B 业务日志"
    if not ready:
        reason += "；两节点窗口不完整或未对齐"
    rows = []
    for key, name in (("signup", "注册"), ("login", "登录")):
        records = [mapping(s.get(key)) for s in samples]
        counts = [r.get("success") for r in records] + [r.get("failed") for r in records]
        valid = ready and any(type(i) is int for i in counts) and all(
            i is None or type(i) is int and i >= 0 for i in counts)
        ok = sum((i or 0) for i in counts[:2]) if valid else 0
        total = sum((i or 0) for i in counts) if valid else 0
        explanation = reason
        if total:
            explanation += f"；{ok}/{total} 条已记录终态成功"
        elif ready:
            explanation += "；无可配对的业务终态" if key == "signup" else "；缺少登录成功终态观测"
        rows.append(metric(name + "成功率", f"{ok/total:.1%}" if total else None,
                           explanation, at, "warning" if total > ok else "normal"))
        if key == "signup":
            covered = ready and all(
                {"success", "failed"} <= r.keys() and
                (r["success"] is None and r["failed"] is None or
                 all(type(r[k]) is int and r[k] >= 0 for k in ("success", "failed")))
                for r in records)
            if not covered:
                rows[-1].update(value=None, level="unknown", detail=reason + "；采样不完整")
            elif not total:
                rows[-1].update(value="无样本", detail=reason + "；无样本（0 条注册终态）", level="unknown")
            rows.append(metric("注册样本数", total if covered else None,
                               reason + "；成功与失败终态合计", at))
        latencies = []
        if ready:
            for n, r in zip(nodes, records):
                val = r.get("p95Ms")
                if type(val) in (int, float) and math.isfinite(val) and val >= 0:
                    latencies.append(f"{n['node']} {val:,.1f} ms")
        rows.append(metric(name + "耗时 P95", " / ".join(latencies) or None,
                           reason + "；同节点配对，分别统计", at))
    for key, name in (("nativeRejections", "原生认证拒绝"), ("otpDeliveryRejected", "验证码投递拒绝")):
        count = sum((s.get(key) or 0) for s in samples) if ready else None
        rows.append(metric(name, count, reason + "；明确记录的拒绝事件数", at,
                           "warning" if count else "normal"))
    return rows


def logto_rate(receipts):
    source = read_json(receipts / "logto-site-signin.json")
    start = timestamp(source.get("startUtc"))
    end = timestamp(source.get("endUtc"))
    label = "Logto 认证成功率"
    description = "本站自托管 Logto · SignIn.Submit 登录提交终态"
    if not source:
        return metric(label, "未接入", description + "；缺少持续只读审计数据源", None, "unknown")
    if (not start or not end or source.get("label") != "self-host"
            or source.get("http") != 200 or source.get("siteApplicationKnown") is not True
            or source.get("exhaustedOrBoundary") is not True or not isinstance(source.get("events"), list)
            or not 299 <= (dt.datetime.fromisoformat(end) - dt.datetime.fromisoformat(start)).total_seconds() <= 301):
        return metric(label, None, description + "；审计窗口不完整", end)
    ok = total = 0
    for event in source["events"]:
        if not isinstance(event, list) or len(event) != 5:
            return metric(label, None, description + "；审计格式异常", end)
        scope, key, result, _, count = event
        if scope == "site" and key == "Interaction.SignIn.Submit":
            if result not in ("Success", "Error") or type(count) is not int or count < 0:
                return metric(label, None, description + "；终态无法识别", end)
            total += count
            ok += count if result == "Success" else 0
    return metric(label, f"{ok/total:.1%}" if total else "无样本",
                  description + f"；{ok}/{total}", end, "warning" if total > ok else "normal")


class Snapshot:
    def __init__(self, collector, redis_observer, receipts):
        self.collector = Path(collector)
        self.redis = Path(redis_observer)
        self.receipts = receipts
        self.history = evidence_rows(receipts)
        self.nodes = {"A": {}, "B": {}}
        self.cpu = {}
        self.share = {}

    def cpu_utilization(self, node, at, ticks):
        if not at or not ticks:
            return None
        name = node["node"]
        previous = self.cpu.get(name)
        if previous and previous[0] == at:
            return previous[2]
        value = None
        if previous and ticks.get("bootId") and ticks.get("bootId") == previous[1].get("bootId"):
            elapsed = (dt.datetime.fromisoformat(at) - dt.datetime.fromisoformat(previous[0])).total_seconds()
            if 0 < elapsed < 65:
                total = ticks["total"] - previous[1]["total"]
                idle = ticks["idle"] - previous[1]["idle"]
                if total > 0 and 0 <= idle <= total:
                    value = (total - idle) * 100 / total
        self.cpu[name] = (at, ticks, value)
        return value

    def infrastructure(self, nodes, edge):
        rows = []
        for name, node in zip(("A", "B"), nodes):
            at = timestamp(node.get("utc"))
            system = mapping(node.get("systemMetrics"))
            cpu = self.cpu_utilization(node, at, mapping(system.get("cpuTicks")))
            mem = mapping(system.get("memKiB"))
            total, free = mem.get("total"), mem.get("available")
            used = (100 - 100 * free / total if type(total) is int and type(free) is int
                    and 0 <= free <= total and total > 0 else None)
            probes = mapping(system.get("probes"))
            units = mapping(system.get("units"))
            db = mapping(system.get("mysql"))

            def add(label, value, detail, level="normal"):
                rows.append(metric(name + " · " + label, value, detail, at, level))

            add("CPU 使用率", f"{cpu:.1f}%" if cpu is not None else None,
                "相邻内核采样差值，扣除 idle 和 iowait", "warning" if cpu is not None and cpu >= 90 else "normal")
            add("内存使用率", f"{used:.1f}%" if used is not None else None,
                f"可用 {free / 2**20:.2f} / 总计 {total / 2**20:.2f} GiB" if used is not None else "等待 MemAvailable",
                "warning" if used is not None and used >= 90 else "normal")
            state = units.get("api")
            api_ready = probes.get("apiReady")
            add("API", ("运行中" if state == "active" else state) if state else None,
                f"就绪端点 HTTP {probes.get('api') or '未知'} · 应用状态 " +
                ("UP" if api_ready is True else "异常" if api_ready is False else "未知"),
                "critical" if state != "active" or api_ready is False else "warning" if api_ready is None else "normal")
            logto = probes.get("logtoDiscovery")
            add("Logto", "发现文档有效" if logto is True else "发现异常" if logto is False else None,
                f"OIDC discovery · HTTP {probes.get('logto') or '未知'}", "critical" if logto is False else "normal")
            connected, maximum = db.get("threadsConnected"), db.get("maxConnections")
            add("MySQL 连接", f"{connected} / {maximum}" if isinstance(connected, int) and maximum else None,
                f"运行线程 {db.get('threadsRunning') if db.get('threadsRunning') is not None else '未知'}",
                "warning" if maximum and connected is not None and connected >= .85 * maximum else "normal")
            ro = db.get("readOnly")
            add("MySQL 角色", "只读" if ro is True else "可写" if ro is False else None,
                "预期 A 主库、B 只读副本", "critical" if ro is not None and ro != (name == "B") else "normal")
            if name == "B":
                lag, io, sql = db.get("lagSeconds"), db.get("replicaIo"), db.get("replicaSql")
                healthy = all(v == "Yes" for v in (io, sql))
                if not healthy and (io in ("No", "Connecting") or sql == "No"):
                    delay = "复制线程未就绪"
                else:
                    delay = f"{lag} 秒" if healthy and type(lag) is int else None
                add("MySQL 复制", delay, f"I/O {io or '未知'} · SQL {sql or '未知'}",
                    "critical" if not healthy else "warning" if lag and lag > 10 else "normal")
                state = units.get("worker")
                add("音乐 Worker", "运行中" if state == "active" else state,
                    "systemd 进程状态", "critical" if state != "active" else "normal")
            else:
                state = units.get("redis")
                add("登录 Redis", "运行中" if state == "active" else state,
                    "systemd 进程状态", "critical" if state != "active" else "normal")
                redis = mapping(system.get("redis"))
                policy = redis.get("restart")
                add("Redis 异常重启策略", policy, "systemd 有效策略", "warning" if policy == "no" else "normal")
                persistence = mapping(redis.get("persistence"))
                aof = persistence.get("appendonly")
                sync = persistence.get("appendfsync")
                add("Redis AOF 配置", f"{aof} / {sync}" if aof and sync else None,
                    "配置文件中的 appendonly / appendfsync", "critical" if aof == "no" else "normal")
        for name in ("A", "B"):
            probe = read_json(self.redis / ("observer-node-" + name + ".json"))
            ping = mapping(probe.get("connectivity")).get("pingMs")
            rows.append(metric(name + " → 登录 Redis", f"{ping:.3f} ms" if type(ping) in (float, int) else None,
                               "既有 30 秒探针 · TLS PING", epoch_stamp(probe.get("epoch")), ttl=90))
        check = read_json(self.redis / "scheduled-last.json")
        ok = check.get("ok")
        rows.append(metric("Redis 双节点探针", "正常" if ok is True else "探针异常" if ok is False else None,
                           "两侧探测结果", check.get("utc"), "critical" if ok is False else "normal", 90))
        enabled = check.get("deliveryEnabled")
        rows.append(metric("Redis 故障邮件", "已启用" if enabled is True else "未启用" if enabled is False else None,
                           "独立观察端投递开关", check.get("utc"), "warning" if enabled is False else "normal", 90))
        sh = self.share
        reachable = sh.get("sharePage")
        rows.append(metric("公开分享页", "可访问" if reachable is True else "探测失败" if reachable is False else None,
                           "现有峰会探针 · 页面包含该作品规范地址", sh.get("utc"),
                           "warning" if reachable is False else "normal"))
        for key, title, detail, ttl in (("alb", "ALB 后端控制面", "监听器健康与双节点状态回执", 180),
                                         ("albData", "ALB 公网入口", "直连负载均衡 · TLS 与规范域名重定向", 155),
                                         ("cdn", "媒体 CDN", "公开音频两字节 Range · 每 120 秒", 155)):
            result = mapping(edge.get(key))
            ok = result.get("healthy")
            rows.append(metric(title, "正常" if ok is True else "探测异常" if ok is False else None,
                               detail, result.get("observedAt"), "critical" if ok is False else "normal", ttl))
        return rows

    def read(self, edge=None):
        for name in self.nodes:
            data = read_json(self.collector / ("live-" + name + ".json"))
            new_at = timestamp(data.get("utc"))
            old_at = timestamp(self.nodes[name].get("utc"))
            if data.get("node") == name and new_at and (not old_at or new_at >= old_at):
                self.nodes[name] = data
        self.share = latest_sample(self.collector / "samples.jsonl") or self.share
        nodes = list(self.nodes.values())
        channels = [row for node in nodes for row in (node.get("channelMetrics") or [])]
        replica = self.nodes["B"]
        db = mapping(mapping(replica.get("systemMetrics")).get("mysql"))
        lag = db.get("lagSeconds")
        reliable = (db.get("readOnly") is True and db.get("replicaIo") == "Yes"
                    and db.get("replicaSql") == "Yes" and type(lag) is int and 0 <= lag <= 30)
        if not reliable:
            # A live collector clock alone does not establish that replica data is current.
            replica = dict(replica, businessMetrics=None)
        sections = business_rows(replica, channels, self.receipts)
        sections["flows"] = authentication(nodes) + [logto_rate(self.collector)] + sections["flows"]
        sections["infra"] = self.infrastructure(nodes, edge or {})
        for key, historic in self.history.items():
            sections[key].extend(row for row in historic if row["value"] is not None)
        times = [timestamp(n.get("utc")) for n in nodes]
        return {"collectedAt": max((t for t in times if t), default=None),
                "sections": [{"id": key, "title": title, "rows": sections[key]} for key, title in TITLES.items()]}
