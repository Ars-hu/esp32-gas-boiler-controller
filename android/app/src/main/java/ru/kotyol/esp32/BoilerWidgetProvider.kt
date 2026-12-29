package ru.kotyol.esp32

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

class BoilerWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_REFRESH = "ru.kotyol.esp32.WIDGET_REFRESH"
        private val timeFmt = DateTimeFormatter.ofPattern("HH:mm")

        @Volatile
        private var cachedPoints: List<TelemetryPoint> = emptyList()

        @Volatile
        private var cachedTodayCost: Double? = null

        fun updateAll(
            ctx: Context,
            status: BoilerStatus,
            points: List<TelemetryPoint>? = null,
            todayCostRub: Double? = null
        ) {
            if (!points.isNullOrEmpty()) {
                cachedPoints = points
            }
            if (todayCostRub != null) {
                cachedTodayCost = todayCostRub
            }
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, BoilerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildViews(ctx, status, cachedPoints, cachedTodayCost)
            for (id in ids) {
                mgr.updateAppWidget(id, views)
            }
        }

        fun updateOffline(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, BoilerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildBaseViews(ctx)
            views.setTextViewText(R.id.widget_updated, "Нет сети")
            views.setTextViewText(R.id.widget_right_lbl, "Сервер оффлайн")
            views.setTextColor(R.id.widget_right_lbl, Color.parseColor("#F6C8CD"))
            for (id in ids) {
                mgr.updateAppWidget(id, views)
            }
        }

        private fun buildBaseViews(ctx: Context): RemoteViews {
            val views = RemoteViews(ctx.packageName, R.layout.boiler_widget)

            val openIntent = Intent(ctx, MainActivity::class.java)
            val openPi = PendingIntent.getActivity(
                ctx, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPi)

            val refreshIntent = Intent(ctx, BoilerWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPi = PendingIntent.getBroadcast(
                ctx, 1, refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_refresh, refreshPi)
            return views
        }

        private fun buildViews(
            ctx: Context,
            s: BoilerStatus,
            pts: List<TelemetryPoint>,
            todayCostRub: Double?
        ): RemoteViews {
            val views = buildBaseViews(ctx)
            views.setTextViewText(R.id.widget_updated, "Обн. ${LocalTime.now().format(timeFmt)}")

            // Split temperature into big integer + smaller decimal like Google Finance
            if (s.lastTemp != null) {
                val formatted = String.format(java.util.Locale.US, "%.1f", s.lastTemp)
                val parts = formatted.split(".")
                views.setTextViewText(R.id.widget_temp_int, parts[0])
                views.setTextViewText(R.id.widget_temp_dec, ".${parts.getOrElse(1) { "0" }}°")
            } else {
                views.setTextViewText(R.id.widget_temp_int, "--")
                views.setTextViewText(R.id.widget_temp_dec, "°")
            }

            // Compute delta over the 6h chart window (first non-null -> current)
            val validTemps = pts.mapNotNull { if (!it.offline) it.temp else null }
            val delta = if (validTemps.size >= 2 && s.lastTemp != null) {
                s.lastTemp - validTemps.first()
            } else null

            val isRisingOrOn = s.boilerOn || (delta != null && delta >= 0.05)
            val accentHex = when {
                !s.online -> "#F6C8CD"
                isRisingOrOn -> "#6EE798"
                else -> "#F6C8CD"
            }

            val reason = when (s.activeReason) {
                "hysteresis" -> "Гистерезис"
                "hourly_5m" -> "Почасовой 5м"
                "manual_on" -> "Ручной ВКЛ"
                "manual_off" -> "Ручной ВЫКЛ"
                "overheat" -> "Перегрев!"
                else -> "Авто"
            }
            views.setTextViewText(R.id.widget_subtitle, "ESP32 • $reason")

            if (delta != null) {
                val sign = if (delta >= 0) "+" else ""
                views.setTextViewText(
                    R.id.widget_delta,
                    "$sign${String.format(java.util.Locale.US, "%.1f°", delta)}"
                )
                views.setTextColor(
                    R.id.widget_delta,
                    Color.parseColor(if (delta >= 0) "#6EE798" else "#F6C8CD")
                )
            } else {
                views.setTextViewText(R.id.widget_delta, "")
            }

            // Today's estimated gas spend pill next to trend badge
            if (todayCostRub != null) {
                views.setViewVisibility(R.id.widget_cost_box, android.view.View.VISIBLE)
                views.setTextViewText(R.id.widget_cost_val, "~${Math.round(todayCostRub)} ₽")
            } else {
                views.setViewVisibility(R.id.widget_cost_box, android.view.View.GONE)
            }

            // Top-right circular indicator badge
            views.setInt(
                R.id.widget_badge_bg,
                "setBackgroundResource",
                if (isRisingOrOn && s.online) R.drawable.widget_circle_green else R.drawable.widget_circle_pink
            )
            views.setImageViewResource(
                R.id.widget_badge_icon,
                if (isRisingOrOn && s.online) R.drawable.ic_widget_arrow_up else R.drawable.ic_widget_arrow_down
            )

            // Left sub-card: hysteresis + mode
            val minStr = formatShortTemp(s.tempMin)
            val maxStr = formatShortTemp(s.tempMax)
            views.setTextViewText(R.id.widget_left_val, "$minStr–$maxStr°")
            val modeLabel = when (s.manualOverride) {
                "force_on" -> "Ручной ВКЛ"
                "force_off" -> "Ручной ВЫКЛ"
                else -> "Авто"
            }
            views.setTextViewText(R.id.widget_left_lbl, "ГИСТ. • $modeLabel")

            // Right sub-card: boiler state + connection
            views.setTextViewText(R.id.widget_right_val, if (s.boilerOn) "ВКЛ" else "ВЫКЛ")
            views.setTextViewText(R.id.widget_right_lbl, if (s.online) "ESP32 • Онлайн" else "ESP32 • Оффлайн")
            views.setTextColor(R.id.widget_right_lbl, Color.parseColor(if (s.online) "#6EE798" else "#F6C8CD"))
            views.setInt(
                R.id.widget_right_badge_bg,
                "setBackgroundResource",
                if (s.boilerOn) R.drawable.widget_circle_green else R.drawable.widget_circle_pink
            )
            views.setImageViewResource(
                R.id.widget_right_badge_icon,
                if (s.boilerOn) R.drawable.ic_widget_arrow_up else R.drawable.ic_widget_arrow_down
            )

            // Crisp sparkline chart bitmap
            val bmp = renderSparkline(pts, Color.parseColor(accentHex))
            views.setImageViewBitmap(R.id.widget_chart, bmp)
            return views
        }

        private fun formatShortTemp(v: Double): String {
            return if (abs(v - v.toInt()) < 0.05) v.toInt().toString()
            else String.format(java.util.Locale.US, "%.1f", v)
        }

        private fun renderSparkline(points: List<TelemetryPoint>, lineColor: Int): Bitmap {
            val w = 720
            val h = 150
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)

            val padX = 14f
            val padTop = 14f
            val padBottom = 10f
            val drawW = w - padX * 2f
            val drawH = h - padTop - padBottom

            // Baseline dashed line (always drawn so widget looks sharp even before data loads)
            val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(68, 255, 255, 255)
                strokeWidth = 2.2f
                style = Paint.Style.STROKE
                pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
            }

            val valid = points.mapIndexedNotNull { idx, p ->
                val t = p.temp
                if (p.offline || t == null) null else idx to t
            }
            if (valid.size < 2) {
                canvas.drawLine(padX, h / 2f, w - padX, h / 2f, dashPaint)
                return bmp
            }

            val minT = valid.minOf { it.second }
            val maxT = valid.maxOf { it.second }
            val spanT = (maxT - minT).coerceAtLeast(0.4)
            val firstTemp = valid.first().second
            val baseNorm = ((firstTemp - minT) / spanT).toFloat().coerceIn(0.08f, 0.92f)
            val baseY = padTop + drawH * (1f - baseNorm)
            canvas.drawLine(padX, baseY, w - padX, baseY, dashPaint)

            val maxIdx = (points.size - 1).coerceAtLeast(1)
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = lineColor
                strokeWidth = 5f
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, padTop, 0f, h - padBottom,
                    Color.argb(105, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor)),
                    Color.argb(0, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor)),
                    Shader.TileMode.CLAMP
                )
            }

            // Build smooth Bezier segments broken across offline gaps
            val seg = mutableListOf<Pair<Float, Float>>()
            var lastDot: Pair<Float, Float>? = null

            fun flush() {
                if (seg.size >= 2) {
                    val linePath = Path()
                    val fillPath = Path()
                    seg.forEachIndexed { i, (x, y) ->
                        if (i == 0) {
                            linePath.moveTo(x, y)
                            fillPath.moveTo(x, h - padBottom)
                            fillPath.lineTo(x, y)
                        } else {
                            val (px, py) = seg[i - 1]
                            val midX = (px + x) / 2f
                            linePath.cubicTo(midX, py, midX, y, x, y)
                            fillPath.cubicTo(midX, py, midX, y, x, y)
                        }
                    }
                    fillPath.lineTo(seg.last().first, h - padBottom)
                    fillPath.close()
                    canvas.drawPath(fillPath, fillPaint)
                    canvas.drawPath(linePath, linePaint)
                    lastDot = seg.last()
                } else if (seg.size == 1) {
                    lastDot = seg.first()
                }
                seg.clear()
            }

            for (i in points.indices) {
                val p = points[i]
                val t = p.temp
                if (p.offline || t == null) {
                    flush()
                } else {
                    val x = padX + (i.toFloat() / maxIdx) * drawW
                    val norm = ((t - minT) / spanT).toFloat().coerceIn(0f, 1f)
                    val y = padTop + drawH * (1f - norm)
                    seg.add(x to y)
                }
            }
            flush()

            // Glowing terminal dot at the latest reading
            lastDot?.let { (dx, dy) ->
                val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(90, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor))
                    style = Paint.Style.FILL
                }
                val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = lineColor
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(dx, dy, 13f, halo)
                canvas.drawCircle(dx, dy, 7.5f, dot)
            }
            return bmp
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildBaseViews(context))
        }
        fetchAndUpdate(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            fetchAndUpdate(context)
        }
    }

    private fun fetchAndUpdate(context: Context) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val api = BoilerApi(appCtx)
                val status = api.fetchStatus()
                val pts = runCatching { api.fetchTelemetry(hours = 6) }.getOrNull()
                val todayCost = runCatching { api.fetchStats().day.costRub }.getOrNull()
                updateAll(appCtx, status, pts, todayCost)
            } catch (_: Exception) {
                updateOffline(appCtx)
            } finally {
                pending.finish()
            }
        }
    }
}
