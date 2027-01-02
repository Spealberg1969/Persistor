package com.persistor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.mail.AuthenticationFailedException
import javax.mail.SendFailedException
import javax.mail.internet.AddressException

/** Очередь автоотправки: переживает перезапуск приложения и отсутствие сети. */
object Outbox {
    val status = MutableStateFlow("")
    private val sending = Mutex()

    fun loadStatus(c: Context) {
        status.value = SmtpAccount.prefs(c).getString("status", "").orEmpty()
    }

    private fun read(c: Context): List<JSONObject> {
        val array = JSONArray(SmtpAccount.prefs(c).getString("queue", "[]"))
        return List(array.length()) { array.getJSONObject(it) }
    }

    @Synchronized
    private fun update(c: Context, change: (List<JSONObject>) -> List<JSONObject>) {
        SmtpAccount.prefs(c).edit().putString("queue", JSONArray(change(read(c))).toString()).commit()
    }

    fun enqueue(c: Context, zip: ProcessResult.Success, plan: MailPlan) {
        val item = JSONObject()
            .put("id", zip.createdAt)
            .put("uri", zip.zipUri.toString())
            .put("name", zip.zipName)
            .put("size", zip.zipSize)
            .put("to", JSONArray(plan.to))
            .put("subject", subjectFor(plan.subject, zip.zipName))
        update(c) { it + item }
    }

    private fun report(c: Context, text: String) {
        val line = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date()) + "  " + text
        SmtpAccount.prefs(c).edit().putString("status", line).apply()
        status.value = line
        runCatching {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("persistor_mail", tr(R.string.cat_mail), NotificationManager.IMPORTANCE_DEFAULT),
            )
            nm.notify(
                3,
                NotificationCompat.Builder(c, "persistor_mail")
                    .setSmallIcon(R.drawable.ic_stat_persistor)
                    .setContentTitle(tr(R.string.cat_mail))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    /** Отправляет всё из очереди. true = есть временная ошибка, нужно повторить позже. */
    suspend fun flush(c: Context): Boolean = sending.withLock {
        val store = FolderStore(c)
        var retry = false
        for (item in read(c)) {
            if (ProcessingState.manuallyStopped) break
            val user = SmtpAccount.email(c)
            val pass = SmtpAccount.password(c)
            if (user.isBlank() || pass == null) {
                report(c, tr(R.string.auto_send_no_account))
                break
            }
            if (SmtpAccount.prefs(c).getBoolean("auth_failed", false)) break
            val id = item.getLong("id")
            val name = item.getString("name")
            val uri = Uri.parse(item.getString("uri"))
            val array = item.getJSONArray("to")
            val to = List(array.length()) { array.getString(it) }
            val remove = { update(c) { list -> list.filterNot { it.getLong("id") == id } } }

            if (item.getLong("size") > SmtpSender.MAX_BYTES) {
                remove()
                report(c, tr(R.string.auto_send_too_big, name))
                continue
            }
            if (runCatching { c.contentResolver.openInputStream(uri)!!.close() }.isFailure) {
                remove()
                report(c, tr(R.string.auto_send_failed, name, tr(R.string.auto_send_missing)))
                continue
            }
            val lock = c.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "persistor:mail")
            lock.acquire(10 * 60 * 1000L)
            try {
                SmtpSender.send(c, user, pass, to, item.getString("subject"), uri, name)
                remove()
                report(c, tr(R.string.auto_send_sent, name))
                runCatching { store.markGmailOpened(id, System.currentTimeMillis(), to) }
            } catch (e: AuthenticationFailedException) {
                SmtpAccount.prefs(c).edit().putBoolean("auth_failed", true).apply()
                report(c, tr(R.string.auto_send_auth))
            } catch (e: Exception) {
                val badAddress = e is AddressException ||
                    (e is SendFailedException && !e.invalidAddresses.isNullOrEmpty())
                if (badAddress) remove() else retry = true
                report(c, tr(R.string.auto_send_failed, name, e.message ?: e.javaClass.simpleName))
            } finally {
                if (lock.isHeld) lock.release()
            }
        }
        retry
    }
}
