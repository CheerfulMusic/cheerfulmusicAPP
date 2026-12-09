"""Present bounded production replica aggregates and allow-listed channel observations."""
import math
import re

from evidence import evidence_rows, integer, mapping, timestamp


def number(value):
    if type(value) in (int, float) and math.isfinite(value) and value >= 0:
        return value
    return None


def business_rows(node_b: dict, channel_rows: list, receipts: dict) -> dict[str, list[dict]]:
    sections = {k: [] for k in ("flows", "models", "tasks", "finance")}
    node = mapping(node_b)
    metrics = mapping(node.get("businessMetrics"))
    observed = node.get("utc")
    minutes = integer(metrics.get("windowMinutes"))
    window = f"近 {minutes} 分钟" if minutes else "未知时间窗口"

    def add(section, label, value, detail, at=observed, age=60, level="normal"):
        stamp = at if timestamp(at) else None
        sections[section].append(dict(label=label, value=str(value) if value is not None else None,
                                      detail=detail, observedAt=stamp, maxAgeSeconds=age,
                                      level=level if value is not None and stamp else "unknown"))

    def groups(name, field="count"):
        rows = metrics.get(name)
        if isinstance(rows, list) and all(isinstance(r, dict) and integer(r.get(field)) is not None for r in rows):
            return rows
        return None

    def stats(section, name, rows, success, endings, latency="平均耗时"):
        cohort = [r for r in rows or [] if r.get("state") in endings]
        total = sum(int(r["count"]) for r in cohort)
        ok = sum(int(r["count"]) for r in cohort if r["state"] == success)
        reason = "采样不可用" if rows is None or not minutes else ("无终态样本" if not total else f"{ok}/{total} 成功")
        detail = f"{window}，分母含 {'、'.join(endings)}，{reason}"
        add(section, name + "成功率", f"{ok/total:.1%}" if total and minutes else None, detail,
            level="warning" if total > ok else "normal")
        valid = total and minutes and all(number(r.get("avgSeconds")) is not None for r in cohort)
        avg = sum(r["avgSeconds"] * int(r["count"]) for r in cohort) / total if valid else None
        add(section, name + latency, f"{avg:.2f} 秒" if avg is not None else None, detail + "，按终态样本数加权")
        if rows is not None and minutes:
            add(section, name + "完成速率", f"{total/minutes:.2f} 次/分", detail + "，按创建窗口折算")

    routes = (("gpt", "GPT", "openai"), ("dola", "BytePlus", "byteplus"),
              ("kie-primary", "KIE 主", "kie-suno"), ("kie-b", "KIE B", "kie-suno:b"),
              ("kie-c", "KIE C", "kie-suno:c"), ("ace", "ACE", "ace-music"))
    music, lyrics, calls, tasks = (groups(k) for k in ("music", "lyrics", "modelCalls", "tasks"))
    music_states = ("SUCCEEDED", "FAILED", "CANCELLED")
    stats("flows", "音乐", music, "SUCCEEDED", music_states)
    stats("flows", "歌词", lyrics, "SUCCEEDED", ("SUCCEEDED", "FAILED", "UNKNOWN"))

    channels = {}
    for item in channel_rows or []:
        if not isinstance(item, dict):
            continue
        key = item.get("channel"), item.get("metric")
        current = channels.get(key, {})
        if (timestamp(item.get("observedAt")) or "") >= (timestamp(current.get("observedAt")) or ""):
            channels[key] = item
    history = evidence_rows(mapping(receipts))["models"]
    historic = {r["label"].removeprefix("历史 · "): r for r in history}
    limits = mapping(node.get("monitorLimits"))
    occupancy = groups("occupancy")

    def account(queue):
        return re.sub(r"^kie-suno-vocal-adjustment(?=:|$)", "kie-suno", queue) if isinstance(queue, str) else None

    for channel, label, provider in routes:
        text_model = channel in ("gpt", "dola")
        source = calls if text_model else music
        rows = None if source is None else [r for r in source if (r.get("provider") if text_model else account(r.get("model"))) == provider]
        endings = ("SAVED", "REJECTED", "UNKNOWN") if text_model else music_states
        prefix = label + (" " if text_model else " 最终路由任务")
        stats("models", prefix, rows, endings[0], endings, "平均耗时" if text_model else "整单平均耗时")
        if text_model:
            pending = groups("modelPending")
            count = None if pending is None else sum(int(r["count"]) for r in pending if r.get("provider") == provider)
            add("models", label + " 等待回执的调用", count, "所有创建时间，当前 SENDING 状态")
        else:
            add("models", label + " 供应商尝试失败总数", None, "回退可改写任务渠道，缺少完整的逐次调用归属")
            rejected = groups("musicRejectedRoutes")
            if channel.startswith("kie"):
                count = None if rejected is None or not minutes else sum(int(r["count"]) for r in rejected
                    if account(r.get("model")) == provider and r.get("error") == "KIE_REJECTED")
                add("models", label + " 已归属的 KIE 拒绝记录", count, window + "，仅计 KIE_REJECTED",
                    level="warning" if count else "normal")
        failures = [r for r in rows or [] if r.get("state") in endings[1:]]
        details = [f"{r.get('httpStatus') or r.get('error') or r['state']} × {r['count']}" for r in failures]
        add("models", prefix + "异常终态", sum(int(r["count"]) for r in failures) if rows is not None and minutes else None,
            window + "，" + ("、".join(details) or "按异常终态计数"), level="warning" if failures else "normal")
        fields = [("prepaid_balance" if text_model else "credit_balance", "可用余额", "供应商余额" if text_model else "供应商积分"),
                  ("cost_today_utc", "当日费用", "UTC 日账单"),
                  ("occupied", "并发占用", "在途任务"), ("concurrency_limit", "并发上限", "配置上限")]
        if text_model:
            fields.extend([("rpm", "每分钟请求上限", "请求/分"), ("tpm", "每分钟 Token 上限", "Token/分")])
        for key, title, unit in fields:
            item = channels.get((channel, key), {})
            val = number(item.get("value")) if item.get("collectionFailed") is False else None
            if key in ("cost_today_utc", "prepaid_balance"):
                currency = item.get("unit")
                if isinstance(currency, str) and re.fullmatch(r"[A-Za-z]{3}", currency):
                    unit += "，" + currency.upper()
                else:
                    val = None
                    unit += "，缺少币种"
            prop = None
            if key == "concurrency_limit" and not text_model:
                prop = "qingfeng.generation." + ("ace-max-in-flight" if channel == "ace" else "kie-max-in-flight-per-account")
            if text_model and key in ("rpm", "tpm"):
                prop = f"qingfeng.ai.capacity.text.{provider}.{key}"
            if prop and integer(limits.get(prop)) is not None:
                add("models", label + " 应用配置" + title, limits[prop], "B 节点 Worker 采样的应用配置")
                if val is None:
                    add("models", label + " " + title, limits[prop], "应用配置上限，供应商未提供有效采样")
                    continue
            if key == "occupied" and not text_model and occupancy is not None:
                count = sum(int(r["count"]) for r in occupancy if account(r.get("model")) == provider)
                add("models", label + " " + title, count, "生产 B 副本按调度占用规则计数，含同账号人声队列")
                continue
            backup = None
            if not item and channel.startswith("kie"):
                backup = historic.get(label + " 供应商积分余额" if key == "credit_balance" else
                                      "KIE 每账号在途上限" if key == "concurrency_limit" else "")
            if not item and channel == "ace" and key == "concurrency_limit":
                backup = historic.get("ACE 在途上限")
            if not item and channel == "dola" and key in ("rpm", "tpm"):
                backup = historic.get("BytePlus 每分钟" + ("请求" if key == "rpm" else " Token") + "上限")
            if backup and backup["value"] is not None:
                add("models", label + " " + title, backup["value"], "历史回执，" + unit,
                    backup["observedAt"], backup["maxAgeSeconds"])
            else:
                add("models", label + " " + title, val, ("渠道采样，" if val is not None else "缺少有效采样，") + unit,
                    item.get("observedAt"), integer(item.get("maxAgeSeconds")) or 60)
        if text_model:
            for key, metric in (("daily-tokens", "每日 Token 上限"), ("daily-requests", "每日请求上限")):
                limit = integer(limits.get(f"qingfeng.ai.capacity.text.{provider}.{key}"))
                add("models", label + " " + metric, limit, "B 节点 Worker 的应用配置上限")
            usage = groups("modelUsage", "requests")
            for period, period_label in (("MINUTE", "本分钟"), ("DAY", "今日")):
                sample = [r for r in usage or [] if r.get("model") == provider and r.get("period") == period]
                for key, title in (("requests", "请求"), ("tokens", "Token")):
                    value = integer(sample[0].get(key)) if len(sample) == 1 else None
                    add("models", label + " " + period_label + title, value, "应用侧 UTC 配额计数器")

    for source, label, bad in ((music, "音乐", ("FAILED",)), (lyrics, "歌词", ("FAILED", "UNKNOWN"))):
        failed = None if source is None or not minutes else sum(int(r["count"]) for r in source if r.get("state") in bad)
        add("tasks", label + "异常任务", failed, window + "创建，当前状态为 " + "、".join(bad),
            level="warning" if failed else "normal")
    retry_counts = [integer(r.get("retried")) for r in music or []]
    retries_window = sum(retry_counts) if music is not None and minutes and None not in retry_counts else None
    add("tasks", "窗口内创建且曾重试的音乐任务", retries_window, window + "创建，包括已终结任务",
        level="warning" if retries_window else "normal")

    def task_count(label, states):
        value = None if tasks is None else sum(int(r["count"]) for r in tasks if r.get("state") in states)
        add("tasks", label, value, "不限创建时间，" + "、".join(states),
            level="warning" if value and "SUBMISSION_UNKNOWN" in states else "normal")
    task_count("排队任务", ("QUEUED", "WAITING"))
    task_count("运行任务", ("SUBMITTING", "RUNNING", "SAVING"))
    task_count("待处置任务", ("SUSPENDED", "SUBMISSION_UNKNOWN"))
    add("tasks", "未终结积压", None if tasks is None else sum(int(r["count"]) for r in tasks), "所有采样中的活动状态，不限创建时间")
    oldest = [integer(r.get("oldestSeconds")) for r in tasks or []]
    add("tasks", "最老活动任务", f"{max(oldest)} 秒" if oldest and None not in oldest else None, "所有活动状态自创建以来的最大时长")
    music_tasks = [r for r in tasks or [] if r.get("model") not in ("LYRICS", "AGENT", "COVER")]
    retries = [integer(r.get("retried")) for r in music_tasks]
    add("tasks", "有重试的活动音乐任务", sum(retries) if tasks is not None and None not in retries else None,
        "提交或归档多次，或查询曾失败，按任务去重", level="warning" if any(retries) else "normal")
    for r in tasks or []:
        add("tasks", f"{r.get('model')} · {r.get('state')}", r["count"], "该状态活动任务，不限创建时间")

    for key, title in (("payments", "支付订单"), ("credits", "积分流水"), ("refunds", "退款事件记录"), ("paymentInbox", "支付回调")):
        rows = groups(key)
        add("finance", title, sum(int(r["count"]) for r in rows) if rows is not None and minutes else None,
            window + ("，逐阶段计数，同一退款可产生多条记录" if key == "refunds" else "，按记录创建时间统计"))
        for r in rows or []:
            amount = r.get("amount")
            detail = window + "，记录数"
            if amount is not None:
                detail += f"，合计 {amount} {r.get('unit') or ''}"
            kind = r.get("kind")
            add("finance", f"{title} · {kind}" + (f" · {r['unit']}" if r.get("unit") else ""), r["count"], detail,
                level="warning" if kind in ("MANUAL", "FAILED", "failed", "terminal_failed", "terminal_canceled") else "normal")
    manual = groups("paymentManual")
    manual_count = None if manual is None else sum(int(r["count"]) for r in manual if r.get("kind") == "MANUAL")
    add("finance", "全龄人工支付回调", manual_count, "所有创建时间，当前 MANUAL 状态；缺采样时历史遗留事项仍待核验",
        level="warning" if manual_count else "normal")
    ages = [integer(r.get("oldestSeconds")) for r in manual or [] if r.get("kind") == "MANUAL" and int(r["count"])]
    add("finance", "最老人工支付回调", f"{max(ages)} 秒" if ages and None not in ages else None,
        "自回调入库以来；按事件计数", level="warning")
    checks = groups("ledgerChecks")
    for key, title in (("balanceMismatch", "账户余额与流水差异"), ("negativeBalance", "负积分账户"),
                       ("refundMismatch", "积分退回与原扣分差异")):
        match = [r for r in checks or [] if r.get("kind") == key]
        count = int(match[0]["count"]) if len(match) == 1 else None
        add("finance", title, count, "全量一致性检查，未采集时当前状态未知",
            level="critical" if count else "normal")
    return sections
