import threading
import time
from datetime import datetime, timedelta, timezone
from sqlalchemy import text
from .models import db

_retention_started = False
_retention_lock = threading.Lock()


def downsample_old_telemetry(full_days: int = 7, vacuum_if_large: bool = False) -> dict:
    """
    Compact telemetry rows older than `full_days` into 1-minute averages.
    Processes one UTC day at a time to keep SQLite write locks brief (~tens of ms).
    Idempotent: only touches minutes with COUNT(*) > 1.
    """
    full_days = max(1, int(full_days))
    cutoff = (
        datetime.now(timezone.utc)
        .replace(tzinfo=None, second=0, microsecond=0)
        - timedelta(days=full_days)
    )
    cutoff_sql = cutoff.strftime("%Y-%m-%d %H:%M:%S.%f")

    min_ts_row = db.session.execute(
        text("SELECT MIN(timestamp) FROM telemetry WHERE timestamp < :cutoff"),
        {"cutoff": cutoff_sql},
    ).fetchone()
    if not min_ts_row or not min_ts_row[0]:
        return {"days": 0, "deleted": 0, "inserted": 0, "vacuumed": False}

    min_dt = datetime.fromisoformat(str(min_ts_row[0]).replace(" ", "T")).replace(
        hour=0, minute=0, second=0, microsecond=0
    )

    days_processed = 0
    total_deleted = 0
    total_inserted = 0

    day_start = min_dt
    while day_start < cutoff:
        day_end = min(day_start + timedelta(days=1), cutoff)
        start_sql = day_start.strftime("%Y-%m-%d %H:%M:%S.%f")
        end_sql = day_end.strftime("%Y-%m-%d %H:%M:%S.%f")

        agg_rows = db.session.execute(
            text(
                """
                SELECT
                    strftime('%Y-%m-%d %H:%M', timestamp) AS minute_key,
                    ROUND(AVG(temperature), 3) AS avg_temp,
                    CASE WHEN AVG(boiler_on) >= 0.5 THEN 1 ELSE 0 END AS on_flag,
                    MAX(overheat_active) AS oh_flag,
                    MAX(hourly_active) AS hr_flag,
                    reason AS last_reason,
                    MAX(id) AS last_id,
                    COUNT(*) AS cnt
                FROM telemetry
                WHERE timestamp >= :start AND timestamp < :end
                GROUP BY minute_key
                HAVING cnt > 1
                ORDER BY minute_key ASC
                """
            ),
            {"start": start_sql, "end": end_sql},
        ).fetchall()

        if agg_rows:
            # Restrict DELETE to exact compacted minutes so single-row historical entries stay untouched
            minute_params = [
                {
                    "timestamp": f"{row[0]}:30.000000",
                    "temperature": float(row[1]),
                    "boiler_on": int(row[2]),
                    "overheat_active": int(row[3] or 0),
                    "hourly_active": int(row[4] or 0),
                    "reason": row[5] or "unknown",
                }
                for row in agg_rows
            ]
            # Use SQLite temp-free exact delete per day range where minute is in agg_rows
            # Since SQLite allows fast indexed range deletion, delete all multi-row minutes via HAVING subquery
            deleted = db.session.execute(
                text(
                    """
                    DELETE FROM telemetry
                    WHERE timestamp >= :start
                      AND timestamp < :end
                      AND strftime('%Y-%m-%d %H:%M', timestamp) IN (
                          SELECT strftime('%Y-%m-%d %H:%M', timestamp)
                          FROM telemetry
                          WHERE timestamp >= :start AND timestamp < :end
                          GROUP BY strftime('%Y-%m-%d %H:%M', timestamp)
                          HAVING COUNT(*) > 1
                      )
                    """
                ),
                {"start": start_sql, "end": end_sql},
            ).rowcount

            db.session.execute(
                text(
                    """
                    INSERT INTO telemetry
                        (timestamp, temperature, boiler_on, overheat_active, hourly_active, reason)
                    VALUES
                        (:timestamp, :temperature, :boiler_on, :overheat_active, :hourly_active, :reason)
                    """
                ),
                minute_params,
            )
            db.session.commit()

            days_processed += 1
            total_deleted += max(0, deleted or 0)
            total_inserted += len(minute_params)
            time.sleep(0.05)

        day_start = day_end

    vacuumed = False
    if total_deleted > 0:
        conn = db.engine.raw_connection()
        prev_isolation = conn.isolation_level
        try:
            # VACUUM requires autocommit mode in Python sqlite3
            conn.isolation_level = None
            cur = conn.cursor()
            cur.execute("PRAGMA wal_checkpoint(PASSIVE);")
            if vacuum_if_large:
                freelist = cur.execute("PRAGMA freelist_count;").fetchone()[0]
                page_count = cur.execute("PRAGMA page_count;").fetchone()[0]
                if page_count > 0 and (freelist / page_count) >= 0.35:
                    cur.execute("PRAGMA wal_checkpoint(TRUNCATE);")
                    cur.execute("VACUUM;")
                    cur.execute("ANALYZE;")
                    vacuumed = True
        finally:
            conn.isolation_level = prev_isolation
            conn.close()

    return {
        "days": days_processed,
        "deleted": total_deleted,
        "inserted": total_inserted,
        "vacuumed": vacuumed,
    }


def start_retention_worker(app) -> None:
    """Start single daemon thread that periodically compacts old telemetry to 1-min averages."""
    global _retention_started
    with _retention_lock:
        if _retention_started:
            return
        _retention_started = True

    full_days = app.config.get("TELEMETRY_FULL_DAYS", 7)
    interval_sec = max(300, int(app.config.get("TELEMETRY_DOWNSAMPLE_INTERVAL_SEC", 21600)))

    def _loop():
        # Brief initial delay so startup and first ESP32 syncs stay uncontended
        time.sleep(30)
        while True:
            try:
                with app.app_context():
                    stats = downsample_old_telemetry(full_days=full_days, vacuum_if_large=True)
                    if stats["deleted"] > 0:
                        print(
                            f"[retention] compacted {stats['days']} days: "
                            f"{stats['deleted']} -> {stats['inserted']} rows "
                            f"(vacuumed={stats['vacuumed']})",
                            flush=True,
                        )
            except Exception as exc:
                print(f"[retention] failed: {exc}", flush=True)
                try:
                    with app.app_context():
                        db.session.rollback()
                except Exception:
                    pass
            time.sleep(interval_sec)

    threading.Thread(target=_loop, daemon=True, name="telemetry-retention").start()
