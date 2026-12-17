package pl.kuba.przypominacz

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kopia zapasowa: wszystkie wpisy, rodzaje, słowniki i ustawienia w jednym pliku JSON.
 * Plik leży tam, gdzie wskażesz (najlepiej Dysk Google) – po resecie telefonu można z niego przywrócić.
 * Po każdej zmianie kopia nadpisuje się sama (kilka sekund później).
 */
object Backup {
    private const val PREFS = "backup"
    private const val KEY_URI = "uri"
    private const val KEY_LAST = "last_ok"
    private const val KEY_ERR = "last_error"
    const val FILE_NAME = "Przypominacz-kopia.json"
    const val RELINK = "relink"          // wpis z Google czekający na ponowne połączenie po przywróceniu

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun uri(ctx: Context): Uri? = prefs(ctx).getString(KEY_URI, null)?.let { Uri.parse(it) }

    fun lastOk(ctx: Context): Long = prefs(ctx).getLong(KEY_LAST, 0L)

    fun lastError(ctx: Context): String? = prefs(ctx).getString(KEY_ERR, null)

    fun lastLabel(ctx: Context): String {
        val t = lastOk(ctx)
        return if (t == 0L) "jeszcze nie zapisano"
        else SimpleDateFormat("d.MM.yyyy, HH:mm", Locale.forLanguageTag("pl-PL")).format(Date(t))
    }

    /** Zapamiętuje plik wskazany w systemowym oknie (z trwałym dostępem). */
    fun setTarget(ctx: Context, u: Uri): Boolean {
        return try {
            ctx.contentResolver.takePersistableUriPermission(
                u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            prefs(ctx).edit().putString(KEY_URI, u.toString()).remove(KEY_ERR).apply()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun clearTarget(ctx: Context) {
        uri(ctx)?.let {
            try {
                ctx.contentResolver.releasePersistableUriPermission(
                    it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) { }
        }
        prefs(ctx).edit().remove(KEY_URI).apply()
    }

    // ---------- JSON ----------

    fun toJson(ctx: Context): String {
        val db = Db.get(ctx)
        val root = JSONObject()
        root.put("app", "Przypominacz")
        root.put("format", 1)
        root.put("saved", System.currentTimeMillis())

        root.put("tasks", JSONArray().also { a ->
            db.allTasks().forEach { t ->
                a.put(JSONObject().apply {
                    put("title", t.title); put("type", t.type); put("day", t.day)
                    put("minutes", t.minutes); put("place", t.place); put("notes", t.notes)
                    put("remind", t.remind); put("done", t.done)
                    put("google", t.fromGoogle || t.ext == RELINK)
                    put("series", t.series)
                })
            }
        })
        root.put("categories", JSONArray().also { a ->
            db.categories().forEach { c ->
                a.put(JSONObject().apply {
                    put("id", c.id); put("name", c.name); put("emoji", c.emoji)
                    put("color", c.color); put("sort", c.sort)
                })
            }
        })
        root.put("dict", JSONArray().also { a ->
            db.dictAll().forEach { d ->
                a.put(JSONObject().apply { put("cat", d.cat); put("text", d.text); put("place", d.place) })
            }
        })
        root.put("settings", JSONObject().apply {
            put("googleRemind", CalendarImport.googleRemind(ctx))
            put("checkMinutes", EveningCheck.minutes(ctx))
        })
        return root.toString(1)
    }

    class Info(val tasks: Int, val saved: Long)

    fun peek(json: String): Info? = try {
        val o = JSONObject(json)
        if (o.optString("app") != "Przypominacz") null
        else Info(o.getJSONArray("tasks").length(), o.optLong("saved"))
    } catch (e: Exception) {
        null
    }

    /**
     * Przywraca wszystko z kopii (zastępuje obecne dane).
     * Wpisy powiązane z Google dostają znacznik RELINK – przy najbliższym pobraniu z Kalendarza Google
     * łączą się z tymi samymi wydarzeniami (po tytule, dniu i godzinie), więc nie będzie duplikatów.
     */
    fun restore(ctx: Context, json: String): Int {
        val o = JSONObject(json)
        val cats = ArrayList<Category>()
        o.optJSONArray("categories")?.let { a ->
            for (i in 0 until a.length()) {
                val c = a.getJSONObject(i)
                cats.add(Category(c.getInt("id"), c.getString("name"), c.optString("emoji", "📌"),
                    c.optInt("color", 0xFF3949AB.toInt()), c.optInt("sort", 5)))
            }
        }
        val dict = ArrayList<DictItem>()
        o.optJSONArray("dict")?.let { a ->
            for (i in 0 until a.length()) {
                val d = a.getJSONObject(i)
                dict.add(DictItem(0, d.getInt("cat"), d.getString("text"), d.optString("place")))
            }
        }
        val tasks = ArrayList<Task>()
        o.getJSONArray("tasks").let { a ->
            for (i in 0 until a.length()) {
                val t = a.getJSONObject(i)
                tasks.add(Task(
                    title = t.getString("title"), type = t.optInt("type"), day = t.getLong("day"),
                    minutes = t.optInt("minutes", -1), place = t.optString("place"),
                    notes = t.optString("notes"), remind = t.optInt("remind", -1),
                    done = t.optBoolean("done"),
                    ext = if (t.optBoolean("google")) RELINK else "",
                    series = t.optString("series")
                ))
            }
        }
        Db.get(ctx).replaceAll(tasks, cats, dict)
        o.optJSONObject("settings")?.let { s ->
            if (s.has("googleRemind")) CalendarImport.setGoogleRemind(ctx, s.getInt("googleRemind"))
            if (s.has("checkMinutes")) EveningCheck.setMinutes(ctx, s.getInt("checkMinutes"))
        }
        Cats.reload(ctx)
        Reminders.rescheduleAll(ctx)
        TasksWidget.refresh(ctx)
        return tasks.size
    }

    // ---------- Zapis do pliku ----------

    /** Zapisuje kopię teraz. Zwraca null, gdy się udało, albo opis błędu. */
    fun writeNow(ctx: Context): String? {
        val u = uri(ctx) ?: return "Nie wybrano miejsca na kopię"
        return try {
            val data = toJson(ctx).toByteArray(Charsets.UTF_8)
            val out = ctx.contentResolver.openOutputStream(u, "wt")
                ?: ctx.contentResolver.openOutputStream(u, "w")
                ?: throw IllegalStateException("brak dostępu do pliku")
            out.use { it.write(data) }
            prefs(ctx).edit().putLong(KEY_LAST, System.currentTimeMillis()).remove(KEY_ERR).apply()
            null
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            prefs(ctx).edit().putString(KEY_ERR, msg).apply()
            msg
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null

    /** Wywoływane po każdej zmianie – zapis kilka sekund później (zmiany zbierane razem). */
    fun schedule(ctx: Context) {
        if (uri(ctx) == null) return
        val app = ctx.applicationContext
        pending?.let { handler.removeCallbacks(it) }
        val r = Runnable { Thread { writeNow(app) }.start() }
        pending = r
        handler.postDelayed(r, 4000)
    }
}
