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
        "manual_override": cfg.manual_override,
        "last_seen": (cfg.last_seen.replace(tzinfo=timezone.utc) if cfg.last_seen.tzinfo is None else cfg.last_seen).isoformat() if cfg.last_seen else None,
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
        if (window_end - since) > timedelta(hours=168):
            since = window_end - timedelta(hours=168)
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
            hours = min(max(int(hours_raw), 1), 168)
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
        # Increase resolution smoothly when zoomed in (down to 5s ESP32 native rate)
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

    if changes:
        cfg.updated_by = current_user.username
        cfg.pending_actor = current_user.username
        cfg.pending_source = "web"
        cfg.pending_action = ", ".join(changes)
        db.session.commit()
    check_and_send_alerts(current_app, cfg)

    return jsonify({"ok": True, "changes": changes})
