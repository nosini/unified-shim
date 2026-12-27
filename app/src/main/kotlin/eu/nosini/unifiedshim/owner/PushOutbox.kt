package eu.nosini.unifiedshim.owner

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import androidx.core.database.sqlite.transaction
import eu.nosini.unifiedshim.common.Logx
import eu.nosini.unifiedshim.owner.OwnerStore.PendingPush
import eu.nosini.unifiedshim.transport.protocol.Protocol
import org.json.JSONArray
import org.json.JSONException

/** Access serialized by OwnerStore. Unidentified profiles share a separate quota
 *  until the first snapshot binds their tokens. */
internal class PushOutbox(
    context: Context,
    private val prefs: SharedPreferences,
    private val profiles: Map<String, String>,
) : SQLiteOpenHelper(context, "pushes.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE pushes (
            seq INTEGER PRIMARY KEY, msgId INTEGER UNIQUE NOT NULL,
            profile TEXT NOT NULL, token TEXT NOT NULL, payload BLOB NOT NULL)""")
        db.execSQL("CREATE INDEX profile_queue ON pushes(profile, seq)")
        db.execSQL("CREATE TABLE stats (dropped INTEGER NOT NULL)")
        db.execSQL("INSERT INTO stats VALUES (0)")

        // SQLiteOpenHelper commits creation and import together. A restart
        // before onOpen clears the old preference cannot import it twice.
        val raw = prefs.getString("pending", null) ?: return
        val queue = try {
            JSONArray(raw)
        } catch (_: JSONException) {
            Logx.w("store", "cannot read legacy outbox")
            recordDrop(db, 1)
            return
        }
        for (i in 0 until queue.length()) {
            val push = try {
                val entry = queue.getJSONObject(i)
                PendingPush(
                    entry.getLong("msgId"), entry.getString("token"),
                    Base64.decode(entry.getString("payload"), Base64.NO_WRAP),
                )
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (push == null) recordDrop(db, 1) else insert(db, push)
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        if (prefs.contains("pending")) prefs.edit().remove("pending").apply()
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
        error("Unsupported outbox schema $oldVersion")

    fun enqueue(push: PendingPush) = writableDatabase.transaction { insert(this, push) }

    private fun insert(db: SQLiteDatabase, push: PendingPush): Boolean {
        if (push.payload.size > Protocol.MAX_PAYLOAD_BYTES) {
            recordDrop(db, 1)
            return false
        }
        val profile = profiles[push.token].orEmpty()
        db.execSQL(
            "INSERT INTO pushes(msgId, profile, token, payload) VALUES (?, ?, ?, ?)",
            arrayOf(push.msgId, profile, push.token, push.payload),
        )
        trim(db, profile)
        return true
    }

    fun bind(token: String, profile: String) = writableDatabase.transaction {
        execSQL("UPDATE pushes SET profile=? WHERE token=?", arrayOf(profile, token))
        trim(this, profile)
    }

    private fun trim(db: SQLiteDatabase, profile: String) {
        val removed = db.delete(
            "pushes",
            "seq IN (SELECT seq FROM pushes WHERE profile=? ORDER BY seq DESC LIMIT -1 OFFSET 256)",
            arrayOf(profile),
        )
        if (removed > 0) recordDrop(db, removed)
    }

    private fun recordDrop(db: SQLiteDatabase, count: Int) {
        db.execSQL("UPDATE stats SET dropped=dropped+?", arrayOf(count))
        Logx.w("store", "discarded $count pushes due to queue limits or invalid data")
    }

    fun droppedCount() = readableDatabase.rawQuery("SELECT dropped FROM stats", null).use {
        it.moveToFirst()
        it.getLong(0)
    }

    // Snapshot IDs only. Read one payload at a time, outside the network wait.
    fun ids(tokens: Set<String>?) = readableDatabase.rawQuery(
        "SELECT msgId, token FROM pushes ORDER BY seq", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                if (tokens == null || cursor.getString(1) in tokens) add(cursor.getLong(0))
            }
        }
    }

    fun get(id: Long): PendingPush? = readableDatabase.rawQuery(
        "SELECT token, payload FROM pushes WHERE msgId=?", arrayOf(id.toString()),
    ).use {
        if (it.moveToFirst()) PendingPush(id, it.getString(0), it.getBlob(1)) else null
    }

    fun remove(id: Long) = writableDatabase.delete("pushes", "msgId=?", arrayOf(id.toString()))
    fun forget(token: String) = writableDatabase.delete("pushes", "token=?", arrayOf(token))
}
