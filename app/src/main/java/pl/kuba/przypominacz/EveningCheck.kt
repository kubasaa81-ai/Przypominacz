package pl.kuba.przypominacz

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Sprawdzenie następnego dnia: o wybranej godzinie rano (domyślnie 8:00) każdy nieodhaczony wpis
 * z poprzednich dni dostaje powiadomienie „Czy wykonano?” z przyciskami Wykonane / Na dziś / Nie.
 */
object EveningCheck {
    const val ACTION_CHECK = "pl.kuba.przypominacz.EVENING_CHECK"
    const val ACTION_YES = "pl.kuba.przypominacz.EVENING_YES"
    const val ACTION_TOMORROW = "pl.kuba.przypominacz.EVENING_TOMORROW"
    const val ACTION_NO = "pl.kuba.przypominacz.EVENING_NO"

    private const val PREFS = "evening"
    private const val KEY_MIN = "minutes"          // minuty od północy, -1 = wyłączone
    private const val NOTIF_BASE = 300_000
    private const val SUMMARY_ID = 299_999
    private const val GROUP = "sprawdzenie_nastepnego_dnia"
    private const val MAX_NOTIFS = 10

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun minutes(ctx: Context): Int = prefs(ctx).getInt(KEY_MIN, 8 * 60)

    fun label(ctx: Context): String = minutes(ctx).let { if (it < 0) "wyłączone" else Fmt.time(it) }

    fun setMinutes(ctx: Context, m: Int) {
        prefs(ctx).edit().putInt(KEY_MIN, m).apply()
        schedule(ctx)
    }

    private fun checkIntent(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 888,
            Intent(ctx, EveningReceiver::class.java).setAction(ACTION_CHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Ustawia najbliższe sprawdzenie (dziś, a jeśli godzina minęła – jutro). */
    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = checkIntent(ctx)
        val m = minutes(ctx)
        if (m < 0) {
            am.cancel(pi)
            return
        }
        var at = LocalDate.now().atTime(m / 60, m % 60)
        if (!at.isAfter(LocalDateTime.now())) at = at.plusDays(1)
        val ms = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms, pi)
        }
    }

    /** Nieodhaczone wpisy z poprzednich dni (bez całodniowych świąt z Google). */
    fun pendingToday(ctx: Context): List<Task> {
        val today = Fmt.today()
        return Db.get(ctx).todayView(today)
            .filter { it.day < today && !it.done && !(it.fromGoogle && it.minutes < 0) }
    }

    private fun action(ctx: Context, act: String, id: Long, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, code,
            Intent(ctx, EveningReceiver::class.java).setAction(act).putExtra("id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun notifId(id: Long) = NOTIF_BASE + (id % 100_000).toInt()

    /** Pokazuje pytania „Czy wykonano?”. Zwraca liczbę wpisów, o które zapytano. */
    fun showQuestions(ctx: Context): Int {
        val list = pendingToday(ctx)
        if (list.isEmpty()) return 0
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return 0
        Reminders.createChannel(ctx)
        val nm = NotificationManagerCompat.from(ctx)
        val today = Fmt.today()

        list.take(MAX_NOTIFS).forEach { t ->
            val n = notifId(t.id)
            val open = PendingIntent.getActivity(
                ctx, n,
                Intent(ctx, EditActivity::class.java)
                    .putExtra("id", t.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val whenTxt = (if (t.day == today - 1) "Wczoraj" else "Zaległe z " + Fmt.shortDate(t.day)) +
                ", " + Fmt.time(t.minutes) + if (t.place.isNotBlank()) " · " + t.place else ""
            val notif = NotificationCompat.Builder(ctx, Reminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(Fmt.typeColor(t.type))
                .setContentTitle("❓ Czy wykonano: " + t.title + "?")
                .setContentText(whenTxt)
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    Fmt.typeEmoji(t.type) + " " + t.title + "\n" + whenTxt
                ))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setGroup(GROUP)
                .setContentIntent(open)
                .setAutoCancel(true)
                .addAction(0, "✓ Wykonane", action(ctx, ACTION_YES, t.id, n))
                .addAction(0, "➡ Na dziś", action(ctx, ACTION_TOMORROW, t.id, n + 100_000))
                .addAction(0, "✗ Nie", action(ctx, ACTION_NO, t.id, n + 200_000))
                .build()
            try { nm.notify(n, notif) } catch (e: SecurityException) { }
        }

        // Zbiorcze powiadomienie (grupa) – jedno dźwiękowe, reszta po cichu w grupie
        val summary = NotificationCompat.Builder(ctx, Reminders.CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setColor(0xFFEF6C00.toInt())
            .setContentTitle("☀️ Nieodhaczone z wcześniej: " + list.size)
            .setContentText("Czy to zostało wykonane?")
            .setStyle(NotificationCompat.InboxStyle().also { s ->
                list.take(6).forEach { s.addLine(Fmt.time(it.minutes) + "  " + it.title) }
                if (list.size > 6) s.setSummaryText("i jeszcze " + (list.size - 6))
            })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .setContentIntent(
                PendingIntent.getActivity(
                    ctx, SUMMARY_ID,
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setAutoCancel(true)
            .build()
        try { nm.notify(SUMMARY_ID, summary) } catch (e: SecurityException) { }
        return list.size
    }

    /** Gdy wszystkie pytania obsłużone – zdejmij też powiadomienie zbiorcze. */
    fun clearSummaryIfDone(ctx: Context) {
        if (pendingToday(ctx).isEmpty()) NotificationManagerCompat.from(ctx).cancel(SUMMARY_ID)
    }

    /** Przenosi wpis na dziś (także w Kalendarzu Google, jeśli się da). */
    fun moveToToday(ctx: Context, id: Long) {
        val db = Db.get(ctx)
        val t = db.get(id) ?: return
        t.day = Fmt.today()
        if (t.fromGoogle) CalendarImport.pushUpdate(ctx, t)
        db.save(t)
        Reminders.schedule(ctx, t)
        TasksWidget.refresh(ctx)
    }
}

class EveningReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("id", -1L)
        val nm = NotificationManagerCompat.from(ctx)
        when (intent.action) {
            EveningCheck.ACTION_CHECK -> {
                EveningCheck.showQuestions(ctx)
                EveningCheck.schedule(ctx)              // następny dzień
            }
            EveningCheck.ACTION_YES -> if (id > 0) {
                Reminders.setDone(ctx, id, true)
                nm.cancel(EveningCheck.notifId(id))
                EveningCheck.clearSummaryIfDone(ctx)
            }
            EveningCheck.ACTION_TOMORROW -> if (id > 0) {
                val pr = goAsync()
                Thread {
                    try {
                        EveningCheck.moveToToday(ctx, id)
                        nm.cancel(EveningCheck.notifId(id))
                        EveningCheck.clearSummaryIfDone(ctx)
                    } finally {
                        pr.finish()
                    }
                }.start()
            }
            EveningCheck.ACTION_NO -> if (id > 0) {
                // zostaje nieodhaczone – dalej widać je w „Zaległe”
                nm.cancel(EveningCheck.notifId(id))
            }
        }
    }
}
