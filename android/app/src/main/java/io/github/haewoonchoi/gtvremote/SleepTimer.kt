package io.github.haewoonchoi.gtvremote

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.haewoonchoi.gtvremote.tv.CertStore
import io.github.haewoonchoi.gtvremote.tv.RemoteListener
import io.github.haewoonchoi.gtvremote.tv.RemoteSession

/**
 * 취침 타이머: 정해진 시간이 지나면 TV를 끕니다.
 * 휴대폰 알람(AlarmManager)으로 예약하므로 앱을 닫거나 화면이 꺼져 있어도 동작합니다.
 */
object SleepTimer {
    private const val PREFS = "sleep"
    private const val KEY_AT = "at"

    /** 화면 갱신용 (앱이 열려 있을 때만). */
    @Volatile var onChanged: (() -> Unit)? = null

    /** 꺼질 예정 시각 (epoch ms). 예약이 없으면 0. */
    fun endAt(ctx: Context): Long {
        val at = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_AT, 0L)
        return if (at > System.currentTimeMillis()) at else 0L
    }

    fun start(ctx: Context, minutes: Int): Long {
        val at = System.currentTimeMillis() + minutes * 60_000L
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_AT, at).commit()
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(ctx)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (canExact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        onChanged?.invoke()
        return at
    }

    fun cancel(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_AT).commit()
        (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pendingIntent(ctx))
        onChanged?.invoke()
    }

    private fun pendingIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 1, Intent(ctx, SleepReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** TV에 연결해서 켜져 있으면 전원 키를 보냅니다 (이미 꺼져 있으면 아무것도 안 함). */
    fun turnOffTv(ctx: Context): Boolean {
        val host = ctx.getSharedPreferences("tv", Context.MODE_PRIVATE).getString("host", null) ?: return false
        val certs = CertStore(ctx.filesDir)
        repeat(2) {
            val s = RemoteSession(host, certs, object : RemoteListener {
                override fun onStateChanged() {}
                override fun onDisconnected(error: Throwable?) {}
            })
            try {
                s.connect() // TV가 보내는 remote_start로 켜짐/꺼짐 상태를 알 수 있음
                if (s.isOn != false) {
                    s.sendKey("POWER")
                    Thread.sleep(800) // 키가 전송될 시간을 줌
                }
                return true
            } catch (_: Exception) {
                Thread.sleep(2000)
            } finally {
                s.close()
            }
        }
        return false
    }
}

class SleepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        app.getSharedPreferences("sleep", Context.MODE_PRIVATE).edit().remove("at").commit()
        val pending = goAsync()
        Thread {
            try {
                SleepTimer.turnOffTv(app)
            } finally {
                SleepTimer.onChanged?.invoke()
                pending.finish()
            }
        }.start()
    }
}
