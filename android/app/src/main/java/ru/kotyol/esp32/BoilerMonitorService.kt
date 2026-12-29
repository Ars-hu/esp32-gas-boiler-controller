package ru.kotyol.esp32

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class BoilerMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private lateinit var api: BoilerApi
    private val lastAlertSent = ConcurrentHashMap<String, Long>()

    companion object {
        const val CHANNEL_STATUS = "boiler_status_ongoing"
        const val CHANNEL_ALERTS = "boiler_alerts_high"
        const val NOTIF_ID_STATUS = 1001
        private const val POLL_INTERVAL_MS = 15_000L
        private const val ALERT_COOLDOWN_MS = 15 * 60_000L

        fun start(ctx: Context) {
            val intent = Intent(ctx, BoilerMonitorService::class.java)
            ctx.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        api = BoilerApi(this)
        createChannels()
        startForeground(NOTIF_ID_STATUS, buildStatusNotification("Подключение к серверу...", "Ожидание данных"))
        startPolling()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        pollJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Постоянный статус котла", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Показывает текущую температуру, состояние и режим котла"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Аварии и предупреждения", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Уведомления о перегреве, замерзании, ручном режиме (<3°C / >50°C) и потере связи"
                enableVibration(true)
            }
        )
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (isActive) {
                runCatching { api.fetchStatus() }
                    .onSuccess { status ->
                        updateOngoingNotification(status)
                        val pts = if (tick % 4 == 0) runCatching { api.fetchTelemetry(hours = 6) }.getOrNull() else null
                        val todayCost = if (tick % 4 == 0) runCatching { api.fetchStats().day.costRub }.getOrNull() else null
                        BoilerWidgetProvider.updateAll(this@BoilerMonitorService, status, pts, todayCost)
                        evaluateAlerts(status)
                        tick++
                    }
                    .onFailure {
                        BoilerWidgetProvider.updateOffline(this@BoilerMonitorService)
                        val nm = getSystemService(NotificationManager::class.java)
                        nm.notify(
                            NOTIF_ID_STATUS,
                            buildStatusNotification("Нет связи с сервером", "Повтор через 15 сек")
                        )
                    }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun updateOngoingNotification(s: BoilerStatus) {
        val tempText = s.lastTemp?.let { String.format("%.1f °C", it) } ?: "-- °C"
        val stateText = if (s.boilerOn) "ВКЛ" else "ВЫКЛ"
        val connText = if (s.online) "Онлайн" else "ESP32 оффлайн"
        val reasonMap = mapOf(
            "hysteresis" to "Гистерезис",
            "hourly_5m" to "Почасовой 5м",
            "manual_on" to "Ручной ВКЛ",
            "manual_off" to "Ручной ВЫКЛ",
            "overheat" to "Перегрев!"
        )
        val reason = reasonMap[s.activeReason] ?: s.activeReason
        val title = "$tempText • Котёл $stateText ($connText)"
        val body = "Режим: $reason • Гистерезис ${s.tempMin}–${s.tempMax} °C"
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID_STATUS, buildStatusNotification(title, body))
    }

    private fun buildStatusNotification(title: String, body: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .build()
    }

    private fun evaluateAlerts(s: BoilerStatus) {
        if (!s.alertsEnabled) return
        val temp = s.lastTemp ?: return

        if (s.overheatActive || temp >= s.overheatLimit) {
            fireAlert("overheat", 2001, "АВАРИЯ: Перегрев котла!", "Температура ${String.format("%.1f", temp)} °C (лимит ${s.overheatLimit} °C)")
        }
        if (temp <= 1.0) {
            fireAlert("freeze", 2002, "АВАРИЯ: Угроза замерзания!", "Температура упала до ${String.format("%.1f", temp)} °C")
        } else if (temp >= 75.0 && !s.overheatActive) {
            fireAlert("high_temp", 2003, "Критически высокая температура!", "Температура ${String.format("%.1f", temp)} °C")
        }

        if (s.manualOverride == "force_on" || s.manualOverride == "force_off") {
            val mode = if (s.manualOverride == "force_on") "принудительно ВКЛЮЧЁН" else "принудительно ВЫКЛЮЧЕН"
            if (temp < 3.0) {
                fireAlert("man_low_${s.manualOverride}", 2004, "Внимание: низкая температура", "Котёл $mode, температура ${String.format("%.1f", temp)} °C (< 3 °C)")
            } else if (temp > 50.0) {
                fireAlert("man_high_${s.manualOverride}", 2005, "Внимание: высокая температура", "Котёл $mode, температура ${String.format("%.1f", temp)} °C (> 50 °C)")
            }
        }

        if (!s.online) {
            fireAlert("offline", 2006, "ESP32 не в сети", "Контроллер не выходит на связь (работает автономно)")
        } else {
            lastAlertSent.remove("offline")
        }
    }

    private fun fireAlert(key: String, notifId: Int, title: String, body: String) {
        val now = System.currentTimeMillis()
        val prev = lastAlertSent[key] ?: 0L
        if (now - prev < ALERT_COOLDOWN_MS) return
        lastAlertSent[key] = now

        val pi = PendingIntent.getActivity(
            this, notifId, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        getSystemService(NotificationManager::class.java).notify(notifId, n)
    }
}
