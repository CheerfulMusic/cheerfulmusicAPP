"""Translate allow-listed local receipts into historical, timestamped observations."""
from datetime import datetime, timezone
import math
import re


def mapping(obj):
    return obj if isinstance(obj, dict) else {}


def timestamp(value):
    if isinstance(value, str):
        try:
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            if parsed.tzinfo:
                return parsed.astimezone(timezone.utc).isoformat()
        except (ValueError, OverflowError):
            pass
    return None


def integer(value):
    if type(value) is int and value >= 0:
        return value
    if isinstance(value, str) and re.fullmatch(r"[0-9]{1,18}", value):
        return int(value)
    return None


def table(receipt, key, width):
    lines = receipt.get(key)
    if not isinstance(lines, list):
        return None
    rows = []
    for line in lines:
        if not isinstance(line, str) or len(parts := line.split("\t")) != width:
            return None
        rows.append(parts)
    return rows


def count_groups(rows, matches):
    if rows is None or any(integer(row[-1]) is None for row in rows):
        return None
    return sum(int(row[-1]) for row in rows if matches(row))


def evidence_rows(receipts: dict) -> dict[str, list[dict]]:
    sections = {key: [] for key in ("flows", "models", "tasks", "infra", "finance")}

    def source(name):
        return mapping(receipts.get(name))

    def add(section, label, value, detail, at=None, level="normal"):
        sections[section].append(dict(label="历史 · " + label,
                                      value=None if value is None else str(value),
                                      detail=detail, observedAt=timestamp(at),
                                      maxAgeSeconds=60,
                                      level=level if value is not None and timestamp(at) else "unknown"))

    for node in ("A", "B"):
        signup = source("signup-" + node + ".json")
        counts = mapping(signup.get("signup"))
        paired = integer(signup.get("paired"))
        attempts = integer(counts.get("attempt", 0))
        valid = (signup.get("journalExit") == 0 and signup.get("windowMinutes") == 60
                 and isinstance(signup.get("signup"), dict) and paired is not None
                 and attempts is not None and paired <= attempts)
        value = None
        if valid and attempts:
            value = f"{paired}/{attempts} ({paired / attempts:.1%})"
        detail = "近一小时可配对的注册尝试与成功日志"
        if valid and not attempts:
            detail += "，该节点无尝试样本"
        add("flows", f"节点 {node} 注册成功率", value, detail, signup.get("utc"))

    counts = source("counts-A.json")
    at = counts.get("observed")
    jobs = table(counts, "ai_capacity_job", 4)
    for state, label in (("SUCCEEDED", "成功"), ("FAILED", "失败"), ("UNKNOWN", "结果未知")):
        value = count_groups(jobs, lambda r: r[0] == "LYRICS" and r[1] == state)
        add("flows", "歌词" + label, value, "近 24 小时创建的歌词任务", at,
            "warning" if value and state != "SUCCEEDED" else "normal")

    routes = table(counts, "musicByRoute", 3)
    balances = source("balance-receipt.json")
    for route, label, key in (("kie-suno", "KIE 主", "primary"), ("kie-suno:b", "KIE B", "b"),
                              ("kie-suno:c", "KIE C", "c"), ("ace-music", "ACE", None)):
        tally = [count_groups(routes, lambda r: r[:2] == [route, state])
                 for state in ("SUCCEEDED", "FAILED", "CANCELLED")]
        value = None if None in tally else f"{tally[0]} 成功 / {tally[1]} 失败 / {tally[2]} 取消"
        add("models", label + " 音乐结果", value, "近 24 小时创建的音乐任务", at,
            "warning" if tally[1] else "normal")
        if key:
            balance = mapping(mapping(balances.get("balances")).get(key))
            credits = str(balance.get("credits", ""))
            valid = balance.get("status") == "read" and re.fullmatch(r"[0-9]{1,16}(\.[0-9]{1,8})?", credits)
            add("models", label + " 供应商积分余额", credits if valid else None,
                "供应商读取回执，单位 credits", balances.get("observedAt"))
        add("models", label + " 供应商当日费用", None, "缺少带币种的供应商日账单")
        add("models", label + " 并发占用", None, "现有数据库回执缺少逐路由在途数")

    for field, title, width in (("activeMusic", "未终结音乐任务", 2), ("activeAI", "活动模型任务", 3)):
        add("tasks", title, count_groups(table(counts, field, width), lambda r: True),
            "采样时数据库任务数", at)

    cap = source("capacity-B.json")
    config = mapping(mapping(mapping(cap.get("roles")).get("worker")).get("configured"))
    for key, label in (
        ("generation.max-in-flight", "全部音乐任务在途上限"),
        ("generation.kie-max-in-flight-per-account", "KIE 每账号在途上限"),
        ("generation.ace-max-in-flight", "ACE 在途上限"),
        ("providers.kie.rate-limit.creates-per-ten-seconds", "KIE 每十秒创建上限"),
        ("providers.kie.rate-limit.reads-per-second", "KIE 每秒读取上限"),
        ("ai.capacity.text.byteplus.rpm", "BytePlus 每分钟请求上限"),
        ("ai.capacity.text.byteplus.tpm", "BytePlus 每分钟 Token 上限"),
        ("ai.capacity.text.byteplus.daily-tokens", "BytePlus 每日 Token 上限"),
    ):
        add("models", label, integer(config.get("qingfeng." + key)), "Worker 配置值", cap.get("observed"))

    pay = source("payment_watch_dec09-A.json")
    stamp = table(pay, "observation", 2)
    paid_at = stamp[0][0].replace(" ", "T") + "Z" if stamp else None
    orders = table(pay, "orders24", 3)
    for state, label in (("PAID", "支付成功订单"), ("CANCELLED", "已取消订单")):
        add("finance", label, count_groups(orders, lambda r: r[1] == state),
            "近 24 小时新建订单，按采样时状态统计", paid_at)
    for key, index, width, label in (("balances", 1, 3, "物化积分账户账实不符"),
                                     ("balances", 2, 3, "负积分账户"),
                                     ("refundMismatch", 1, 2, "积分退回与原扣分不符")):
        rows = table(pay, key, width)
        value = integer(rows[0][index]) if rows and len(rows) == 1 else None
        add("finance", label, value, "采样时全量核对", paid_at, "critical" if value else "normal")
    manual = count_groups(table(pay, "webhooks", 2), lambda r: r[0] == "MANUAL")
    add("finance", "人工处理支付回调", manual, "包括退款等事件，按事件计数", paid_at,
        "warning" if manual else "normal")
    pointer = table(source("payment_watch_pointer-A.json"), "distinctManualRefunds", 1)
    add("finance", "人工退款资源", integer(pointer[0][0]) if pointer and len(pointer) == 1 else None,
        "历史 24 小时人工退款回调，按退款资源去重；原回执无采样时间")

    alb = source("alb-snapshot.json")
    targets = alb.get("snapshot")
    for node in ("A", "B"):
        item = mapping(targets[0]).get(node) if isinstance(targets, list) and targets else None
        valid = (isinstance(item, list) and len(item) == 2 and integer(item[0]) is not None
                 and item[1] in ("Available", "Unavailable", "Draining", "Configuring"))
        add("infra", "ALB 节点 " + node, f"{item[1]} · 权重 {item[0]}" if valid else None,
            "节点状态与流量权重", alb.get("observed"), "normal" if valid and item[1] == "Available" else "warning")

    media = source("media-receipt.json")
    ms = media.get("firstMs")
    elapsed = media.get("playedSeconds")
    ok = (type(ms) in (int, float) and math.isfinite(ms) and ms >= 0
          and type(elapsed) in (int, float) and elapsed > 0 and isinstance(media.get("media"), list)
          and [206, "audio/mpeg"] in media["media"])
    add("infra", "CDN 浏览器首播", f"{ms / 1000:.3f} 秒" if ok else None,
        "公开作品单次浏览器采样，CDN 分段响应且播放时钟已推进", media.get("utc"))
    return sections
