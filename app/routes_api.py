import calendar
import threading
import time
from datetime import datetime, timedelta, timezone
from functools import wraps
from flask import Blueprint, current_app, jsonify, request
from flask_login import current_user, login_required, login_user, logout_user
from sqlalchemy import text
from .alerts import check_and_send_alerts
from .models import AuditLog, BoilerConfig, Telemetry, User, db, utcnow

api_bp = Blueprint("api", __name__, url_prefix="/api")

# Short TTL cache to prevent repeated scans from concurrent browser tabs/widget polls
_telemetry_cache: dict[tuple, tuple[float, list]] = {}
_telemetry_cache_lock = threading.Lock()
_CACHE_TTL_SEC = 5.0
_MAX_CACHE_ENTRIES = 64

_stats_cache: dict[tuple, tuple[float, dict]] = {}
_stats_cache_lock = threading.Lock()
_STATS_CACHE_TTL_SEC = 15.0


def get_or_create_config() -> BoilerConfig:
    cfg = BoilerConfig.query.first()
    if not cfg:
        cfg = BoilerConfig(
            temp_min=current_app.config["DEFAULT_TEMP_MIN"],
            temp_max=current_app.config["DEFAULT_TEMP_MAX"],
            overheat_limit=current_app.config["DEFAULT_OVERHEAT_LIMIT"],
            hourly_minutes=current_app.config["HOURLY_RUN_MINUTES"],
        )
        db.session.add(cfg)
        db.session.commit()
    return cfg


def require_esp_token(fn):
    @wraps(fn)
    def wrapper(*args, **kwargs):
        token = request.headers.get("X-ESP-Token", "")
        if token != current_app.config["ESP_API_TOKEN"]:
            return jsonify({"error": "unauthorized"}), 401
        return fn(*args, **kwargs)
    return wrapper


@api_bp.route("/esp/sync", methods=["POST"])
@require_esp_token
def esp_sync():
    """
    ESP32 polls this endpoint over HTTP(S).
    Reports telemetry & receives latest user settings.
    ESP32 executes priority locally:
      1. Overheat (>= overheat_limit) -> OFF
      2. Direct user command (force_on / force_off)
      3. Hourly 5-min run
      4. Hysteresis (temp_min .. temp_max)
    """
    data = request.get_json(silent=True) or {}
    cfg = get_or_create_config()

    temp = data.get("temperature")
    boiler_on = bool(data.get("boiler_on", False))
    overheat_active = bool(data.get("overheat_active", False))
    hourly_active = bool(data.get("hourly_active", False))
    reason = str(data.get("reason", "unknown"))[:32]

    now = utcnow()
    if temp is not None:
        temp = float(temp)
        cfg.last_temp = temp
        db.session.add(
            Telemetry(
                timestamp=now,
                temperature=temp,
                boiler_on=boiler_on,
                overheat_active=overheat_active,
                hourly_active=hourly_active,
                reason=reason,
            )
        )

    cfg.boiler_on = boiler_on
    cfg.overheat_active = overheat_active
    cfg.hourly_active = hourly_active
    cfg.active_reason = reason
    cfg.last_seen = now

    if cfg.pending_action:
        db.session.add(
            AuditLog(
                timestamp=now,
                actor=cfg.pending_actor or "system",
                source=cfg.pending_source or "web",
                action=cfg.pending_action,
            )
        )
        cfg.pending_action = None
        cfg.pending_actor = None
        cfg.pending_source = None

    db.session.commit()
    check_and_send_alerts(current_app, cfg)

    return jsonify({
        "temp_min": cfg.temp_min,
        "temp_max": cfg.temp_max,
        "overheat_limit": cfg.overheat_limit,
        "hourly_enabled": cfg.hourly_enabled,
        "hourly_minutes": cfg.hourly_minutes,
        "alerts_enabled": cfg.alerts_enabled,
        "gas_m3_per_hour": cfg.gas_m3_per_hour,
        "gas_tariff": cfg.gas_tariff,
        "manual_override": cfg.manual_override,
        "server_time": int(now.timestamp()),
    })


@api_bp.route("/status", methods=["GET"])
def public_status():
    """Public read-only status for dashboard & charts."""
    cfg = get_or_create_config()
    online = False
    if cfg.last_seen:
        last_seen = cfg.last_seen
        if last_seen.tzinfo is None:
            last_seen = last_seen.replace(tzinfo=timezone.utc)
        online = (utcnow() - last_seen) < timedelta(seconds=30)

    earliest_row = db.session.execute(text("SELECT MIN(timestamp) FROM telemetry")).fetchone()
    earliest_iso = None
    if earliest_row and earliest_row[0]:
        raw_min = earliest_row[0]
        if isinstance(raw_min, str):
            earliest_iso = datetime.fromisoformat(raw_min.replace(" ", "T")).replace(tzinfo=timezone.utc).isoformat()
        else:
            earliest_iso = (raw_min.replace(tzinfo=timezone.utc) if raw_min.tzinfo is None else raw_min).isoformat()

    return jsonify({
        "online": online,
        "last_temp": cfg.last_temp,
        "boiler_on": cfg.boiler_on,
        "overheat_active": cfg.overheat_active,
        "hourly_active": cfg.hourly_active,
        "active_reason": cfg.active_reason,
        "temp_min": cfg.temp_min,
        "temp_max": cfg.temp_max,
        "overheat_limit": cfg.overheat_limit,
        "hourly_enabled": cfg.hourly_enabled,
        "hourly_minutes": cfg.hourly_minutes,
        "alerts_enabled": cfg.alerts_enabled,
        "gas_m3_per_hour": cfg.gas_m3_per_hour,
        "gas_tariff": cfg.gas_tariff,
        "manual_override": cfg.manual_override,
        "last_seen": (cfg.last_seen.replace(tzinfo=timezone.utc) if cfg.last_seen.tzinfo is None else cfg.last_seen).isoformat() if cfg.last_seen else None,
        "earliest_seen": earliest_iso,
        "updated_by": cfg.updated_by,
        "authenticated": current_user.is_authenticated,
    })


@api_bp.route("/telemetry", methods=["GET"])
def public_telemetry():
    """Public read-only telemetry history for charts (by ?start=&end=, ?date=YYYY-MM-DD, or ?hours=N)."""
    start_str = request.args.get("start")
    end_str = request.args.get("end")
    date_str = request.args.get("date")
    uniform = request.args.get("uniform") == "1"
    hours_raw = request.args.get("hours", "24")
    tz_raw = request.args.get("tz", "180")
    now_utc = utcnow()
    now_naive = now_utc.replace(tzinfo=None) if now_utc.tzinfo is not None else now_utc

    is_range = False
    hours = 24
    tz_offset_min = 180
    if start_str and end_str:
        try:
            s_dt = datetime.fromisoformat(start_str.replace("Z", "+00:00"))
            e_dt = datetime.fromisoformat(end_str.replace("Z", "+00:00"))
            since = s_dt.astimezone(timezone.utc).replace(tzinfo=None) if s_dt.tzinfo else s_dt
            window_end = e_dt.astimezone(timezone.utc).replace(tzinfo=None) if e_dt.tzinfo else e_dt
        except ValueError:
            return jsonify({"error": "invalid start/end ISO timestamp"}), 400
        if window_end <= since:
            return jsonify({"error": "end must be after start"}), 400
        if (window_end - since) > timedelta(hours=8760):
            since = window_end - timedelta(hours=8760)
        window_end = min(window_end, now_naive)
        if window_end <= since:
            return jsonify([])
        is_range = True
        sql_end = window_end
        end_op = "<="
        cache_key = ("range", start_str, end_str, uniform)
    elif date_str:
        try:
            day = datetime.strptime(date_str, "%Y-%m-%d")
        except ValueError:
            return jsonify({"error": "invalid date format, use YYYY-MM-DD"}), 400
        # Client timezone offset in minutes east of UTC (default 180 = UTC+3 MSK)
        try:
            tz_offset_min = max(-720, min(840, int(tz_raw)))
        except ValueError:
            tz_offset_min = 180
        since = day - timedelta(minutes=tz_offset_min)
        until = since + timedelta(days=1)
        if since > now_naive:
            return jsonify([])
        window_end = min(until, now_naive)
        sql_end = until
        end_op = "<"
        cache_key = ("date", date_str, tz_offset_min, uniform)
    else:
        try:
            hours = min(max(int(hours_raw), 1), 8760)
        except ValueError:
            hours = 24
        window_end = now_naive
        since = window_end - timedelta(hours=hours)
        sql_end = window_end
        end_op = "<="
        cache_key = ("hours", hours, uniform)

    now_mono = time.monotonic()
    with _telemetry_cache_lock:
        cached = _telemetry_cache.get(cache_key)
        if cached and (now_mono - cached[0]) < _CACHE_TTL_SEC:
            return jsonify(cached[1])

    total_sec = max((window_end - since).total_seconds(), 1.0)
    if is_range:
        # Increase resolution smoothly when zoomed in (down to 5s ESP32 native rate) and allow wider buckets for multi-week views
        if total_sec > 7 * 86400:
            num_buckets = 360
        else:
            num_buckets = min(300, max(24, int(total_sec // 5)))
    elif date_str:
        num_buckets = min(288, max(24, int(total_sec // 300)))
    elif uniform:
        if hours <= 6:
            num_buckets = 240  # 1.5 min per bucket
        elif hours <= 24:
            num_buckets = 288  # 5 min per bucket
        else:
            num_buckets = 288  # 15 min per bucket for 3d
    else:
        num_buckets = 300

    bucket_sec = total_sec / num_buckets
    # SQLAlchemy stores naive UTC timestamps in SQLite with space separator
    since_sql = since.strftime("%Y-%m-%d %H:%M:%S.%f")
    end_sql = sql_end.strftime("%Y-%m-%d %H:%M:%S.%f")

    if uniform:
        agg_sql = text(
            f"""
            SELECT
                CAST((julianday(timestamp) - julianday(:since)) * 86400.0 / :bucket_sec AS INTEGER) AS b,
                AVG(temperature) AS avg_temp,
                AVG(boiler_on) AS on_ratio,
                MAX(reason) AS last_reason
            FROM telemetry
            WHERE timestamp >= :since AND timestamp {end_op} :until
            GROUP BY b
            ORDER BY b ASC
            """
        )
        rows = db.session.execute(
            agg_sql,
            {"since": since_sql, "until": end_sql, "bucket_sec": bucket_sec},
        ).fetchall()

        bucket_map = {}
        for row in rows:
            idx = row[0]
            if idx is not None and 0 <= idx < num_buckets:
                bucket_map[int(idx)] = row

        result = []
        for i in range(num_buckets):
            b_ts = (since + timedelta(seconds=(i + 0.5) * bucket_sec)).replace(tzinfo=timezone.utc)
            row = bucket_map.get(i)
            if row is None:
                result.append({
                    "t": b_ts.isoformat(),
                    "temp": None,
                    "on": False,
                    "offline": True,
                    "reason": "offline",
                })
            else:
                result.append({
                    "t": b_ts.isoformat(),
                    "temp": round(float(row[1]), 2),
                    "on": float(row[2]) >= 0.3,
                    "offline": False,
                    "reason": row[3] or "unknown",
                })
    else:
        agg_sql = text(
            f"""
            SELECT
                CAST((julianday(timestamp) - julianday(:since)) * 86400.0 / :bucket_sec AS INTEGER) AS b,
                MAX(timestamp) AS last_ts,
                AVG(temperature) AS avg_temp,
                AVG(boiler_on) AS on_ratio,
                MAX(reason) AS last_reason
            FROM telemetry
            WHERE timestamp >= :since AND timestamp {end_op} :until
            GROUP BY b
            ORDER BY b ASC
            """
        )
        rows = db.session.execute(
            agg_sql,
            {"since": since_sql, "until": end_sql, "bucket_sec": bucket_sec},
        ).fetchall()

        result = []
        for row in rows:
            raw_ts = row[1]
            if isinstance(raw_ts, str):
                ts_iso = datetime.fromisoformat(raw_ts.replace(" ", "T")).replace(tzinfo=timezone.utc).isoformat()
            else:
                ts_iso = (raw_ts.replace(tzinfo=timezone.utc) if raw_ts.tzinfo is None else raw_ts).isoformat()
            result.append({
                "t": ts_iso,
                "temp": round(float(row[2]), 2),
                "on": float(row[3]) >= 0.3,
                "reason": row[4] or "unknown",
            })

    with _telemetry_cache_lock:
        if len(_telemetry_cache) >= _MAX_CACHE_ENTRIES:
            cutoff = now_mono - _CACHE_TTL_SEC
            stale_keys = [k for k, (ts, _) in _telemetry_cache.items() if ts < cutoff]
            for k in stale_keys:
                _telemetry_cache.pop(k, None)
            if len(_telemetry_cache) >= _MAX_CACHE_ENTRIES:
                _telemetry_cache.clear()
        _telemetry_cache[cache_key] = (now_mono, result)

    return jsonify(result)


def _summarize_minutes(minutes: list[tuple], start_m: int, end_m: int, gas_rate: float, gas_tariff: float, label: str) -> dict:
    """Summarize pre-aggregated 1-minute buckets (epoch_min, avg_temp, on_flag) over [start_m, end_m]."""
    obs = 0
    on_mins = 0
    starts = 0
    temp_sum = 0.0
    temp_min = None
    temp_max = None
    prev_m = None
    prev_on = None

    for m, avg_temp, on_flag in minutes:
        if m < start_m or m > end_m:
            continue
        obs += 1
        temp_sum += avg_temp
        if temp_min is None or avg_temp < temp_min:
            temp_min = avg_temp
        if temp_max is None or avg_temp > temp_max:
            temp_max = avg_temp
        if on_flag:
            on_mins += 1
            # Only count a real 0 -> 1 transition across contiguous observations (gap <= 10 min)
            if prev_on is False and prev_m is not None and (m - prev_m) <= 10:
                starts += 1
        prev_m = m
        prev_on = on_flag

    burn_hours = on_mins / 60.0
    observed_hours = obs / 60.0
    duty_pct = (on_mins / obs * 100.0) if obs > 0 else 0.0
    gas_m3 = burn_hours * gas_rate
    cost_rub = gas_m3 * gas_tariff
    return {
        "label": label,
        "burn_hours": round(burn_hours, 2),
        "observed_hours": round(observed_hours, 1),
        "duty_pct": round(duty_pct, 1),
        "starts": starts,
        "avg_temp": round(temp_sum / obs, 1) if obs > 0 else None,
        "min_temp": round(temp_min, 1) if temp_min is not None else None,
        "max_temp": round(temp_max, 1) if temp_max is not None else None,
        "gas_m3": round(gas_m3, 2),
        "cost_rub": round(cost_rub, 1),
    }


@api_bp.route("/stats", methods=["GET"])
def public_stats():
    """Public runtime & estimated gas summary for 24h, day, 7d, selected month, and full monthly daily bars."""
    cfg = get_or_create_config()
    gas_rate = float(cfg.gas_m3_per_hour)
    gas_tariff = float(cfg.gas_tariff)

    try:
        tz_offset_min = max(-720, min(840, int(request.args.get("tz", 180))))
    except ValueError:
        tz_offset_min = 180
    date_str = request.args.get("date")
    month_str = request.args.get("month")

    now_utc = utcnow()
    now_naive = now_utc.replace(tzinfo=None) if now_utc.tzinfo is not None else now_utc
    now_local = now_naive + timedelta(minutes=tz_offset_min)

    if date_str:
        try:
            day_local = datetime.strptime(date_str, "%Y-%m-%d")
        except ValueError:
            return jsonify({"error": "invalid date format, use YYYY-MM-DD"}), 400
    else:
        day_local = now_local.replace(hour=0, minute=0, second=0, microsecond=0)
        date_str = day_local.strftime("%Y-%m-%d")

    if month_str:
        try:
            m_dt = datetime.strptime(month_str, "%Y-%m")
            m_year, m_month = m_dt.year, m_dt.month
        except ValueError:
            return jsonify({"error": "invalid month format, use YYYY-MM"}), 400
    else:
        m_year, m_month = now_local.year, now_local.month
    month_str = f"{m_year:04d}-{m_month:02d}"

    cache_key = (date_str, month_str, tz_offset_min, round(gas_rate, 2), round(gas_tariff, 2))
    now_mono = time.monotonic()
    with _stats_cache_lock:
        cached = _stats_cache.get(cache_key)
        if cached and (now_mono - cached[0]) < _STATS_CACHE_TTL_SEC:
            return jsonify(cached[1])

    days_in_month = calendar.monthrange(m_year, m_month)[1]
    month_local_start = datetime(m_year, m_month, 1)
    month_local_end = month_local_start + timedelta(days=days_in_month)
    month_utc_start = month_local_start - timedelta(minutes=tz_offset_min)
    month_utc_end = month_local_end - timedelta(minutes=tz_offset_min)

    week_utc_start = now_naive - timedelta(days=7)
    day_utc_start = day_local - timedelta(minutes=tz_offset_min)
    day_utc_end = day_utc_start + timedelta(days=1)

    query_start = min(week_utc_start, month_utc_start, day_utc_start)
    query_end = min(now_naive, max(month_utc_end, day_utc_end, now_naive))
    # Ensure query window stays sane even if an empty future month is requested
    query_end = max(query_end, query_start)

    start_sql = query_start.strftime("%Y-%m-%d %H:%M:%S.%f")
    end_sql = query_end.strftime("%Y-%m-%d %H:%M:%S.%f")

    rows = db.session.execute(
        text(
            """
            SELECT
                CAST(strftime('%s', strftime('%Y-%m-%d %H:%M:00', timestamp)) AS INTEGER) / 60 AS epoch_min,
                AVG(temperature) AS avg_temp,
                AVG(boiler_on) AS on_ratio
            FROM telemetry
            WHERE timestamp >= :start AND timestamp <= :end
            GROUP BY epoch_min
            ORDER BY epoch_min ASC
            """
        ),
        {"start": start_sql, "end": end_sql},
    ).fetchall()

    # Keep boolean flag using 0.5 threshold so unbiased burn durations match retention compaction
    minutes = [(int(r[0]), float(r[1]), float(r[2]) >= 0.5) for r in rows if r[0] is not None]

    def to_epoch_min(dt_naive_utc: datetime) -> int:
        return int(dt_naive_utc.replace(tzinfo=timezone.utc).timestamp()) // 60

    now_m = to_epoch_min(now_naive)
    day_start_m = to_epoch_min(day_utc_start)
    day_end_m = to_epoch_min(day_utc_end) - 1
    week_start_m = to_epoch_min(week_utc_start)
    month_start_m = to_epoch_min(month_utc_start)
    month_end_m = min(to_epoch_min(month_utc_end) - 1, now_m) if month_utc_start <= now_naive else month_start_m - 1

    month_names = [
        "", "Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
        "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь",
    ]
    day_label = "Сегодня" if day_local.date() == now_local.date() else day_local.strftime("%d.%m")
    month_label = f"{month_names[m_month]} {m_year}"
    can_next_month = (m_year, m_month) < (now_local.year, now_local.month)

    daily = []
    for day_num in range(1, days_in_month + 1):
        d_local = datetime(m_year, m_month, day_num)
        d_utc_s = d_local - timedelta(minutes=tz_offset_min)
        d_s_m = to_epoch_min(d_utc_s)
        d_e_m = d_s_m + 1439
        s = _summarize_minutes(minutes, d_s_m, d_e_m, gas_rate, gas_tariff, d_local.strftime("%d.%m"))
        s["date"] = d_local.strftime("%Y-%m-%d")
        s["day"] = day_num
        daily.append(s)

    payload = {
        "gas_m3_per_hour": gas_rate,
        "gas_tariff": gas_tariff,
        "selected_date": date_str,
        "selected_month": month_str,
        "month_label": month_label,
        "can_next_month": can_next_month,
        "last_24h": _summarize_minutes(minutes, now_m - 1439, now_m, gas_rate, gas_tariff, "За 24 ч"),
        "day": _summarize_minutes(minutes, day_start_m, day_end_m, gas_rate, gas_tariff, day_label),
        "week": _summarize_minutes(minutes, week_start_m, now_m, gas_rate, gas_tariff, "7 дней"),
        "month": _summarize_minutes(minutes, month_start_m, max(month_start_m, month_end_m), gas_rate, gas_tariff, month_names[m_month]),
        "daily": daily,
    }

    with _stats_cache_lock:
        if len(_stats_cache) >= _MAX_CACHE_ENTRIES:
            _stats_cache.clear()
        _stats_cache[cache_key] = (now_mono, payload)

    return jsonify(payload)


@api_bp.route("/logs", methods=["GET"])
def public_logs():
    """Public read-only audit log for web & Android Actions tab."""
    from . import format_action_ru

    try:
        limit = max(1, min(200, int(request.args.get("limit", 100))))
    except ValueError:
        limit = 100

    rows = AuditLog.query.order_by(AuditLog.timestamp.desc()).limit(limit).all()
    out = []
    for row in rows:
        ts = row.timestamp.replace(tzinfo=timezone.utc) if row.timestamp.tzinfo is None else row.timestamp
        out.append({
            "id": row.id,
            "t": ts.isoformat(),
            "actor": row.actor,
            "source": row.source,
            "action": row.action,
            "label": format_action_ru(row.action),
        })
    return jsonify(out)


@api_bp.route("/auth/login", methods=["POST"])
def api_login():
    data = request.get_json(silent=True) or {}
    username = (data.get("username") or "").strip()
    password = data.get("password") or ""
    user = User.query.filter_by(username=username).first()
    if user and user.check_password(password):
        login_user(user, remember=True)
        return jsonify({"ok": True, "username": user.username})
    return jsonify({"error": "Неверный логин или пароль"}), 401


@api_bp.route("/auth/logout", methods=["POST"])
@login_required
def api_logout():
    logout_user()
    return jsonify({"ok": True})


@api_bp.route("/control", methods=["POST"])
@login_required
def update_control():
    """Authenticated control endpoint for hysteresis, manual override, hourly."""
    data = request.get_json(silent=True) or {}
    cfg = get_or_create_config()
    changes = []

    if "manual_override" in data:
        mode = data["manual_override"]
        if mode not in ("auto", "force_on", "force_off"):
            return jsonify({"error": "invalid manual_override"}), 400
        cfg.manual_override = mode
        changes.append(f"override={mode}")

    if "temp_min" in data or "temp_max" in data:
        t_min = float(data.get("temp_min", cfg.temp_min))
        t_max = float(data.get("temp_max", cfg.temp_max))
        if t_min >= t_max or t_min < 1.0 or t_max > 85.0:
            return jsonify({"error": "invalid hysteresis range (1 <= min < max <= 85)"}), 400
        cfg.temp_min = t_min
        cfg.temp_max = t_max
        changes.append(f"hysteresis={t_min}..{t_max}")

    if "hourly_enabled" in data:
        cfg.hourly_enabled = bool(data["hourly_enabled"])
        changes.append(f"hourly_enabled={cfg.hourly_enabled}")

    if "alerts_enabled" in data:
        cfg.alerts_enabled = bool(data["alerts_enabled"])
        changes.append(f"alerts_enabled={cfg.alerts_enabled}")

    if "gas_m3_per_hour" in data:
        rate = float(data["gas_m3_per_hour"])
        if rate < 0.1 or rate > 20.0:
            return jsonify({"error": "invalid gas_m3_per_hour (0.1 .. 20)"}), 400
        cfg.gas_m3_per_hour = round(rate, 2)
        db.session.commit()
        with _stats_cache_lock:
            _stats_cache.clear()

    if "gas_tariff" in data:
        tariff = float(data["gas_tariff"])
        if tariff < 0.0 or tariff > 500.0:
            return jsonify({"error": "invalid gas_tariff (0 .. 500)"}), 400
        cfg.gas_tariff = round(tariff, 2)
        db.session.commit()
        with _stats_cache_lock:
            _stats_cache.clear()

    if changes:
        cfg.updated_by = current_user.username
        cfg.pending_actor = current_user.username
        cfg.pending_source = "web"
        cfg.pending_action = ", ".join(changes)
        db.session.commit()
    check_and_send_alerts(current_app, cfg)

    return jsonify({"ok": True, "changes": changes})
