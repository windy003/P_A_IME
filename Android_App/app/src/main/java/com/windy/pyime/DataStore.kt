package com.windy.pyime

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 剪贴板历史 + 常用语(含文件夹)的本地 SQLite 存储。
 *
 * 剪贴板历史仅本机保存,不参与同步。文件夹/常用语两张表带 uuid(稳定主键)、
 * updated_at(毫秒),用于与 Cloudflare D1 的时间戳增量双向同步。
 * 删除一律为硬删除(直接从表中删行,不留软删除墓碑)。
 */
class DataStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    // ---- 数据模型 ----
    data class Clip(val uuid: String, val content: String, val updatedAt: Long)
    data class Folder(val uuid: String, val name: String, val updatedAt: Long)
    data class Phrase(
        val uuid: String,          // 仅本机使用的行标识,不参与同步
        val folderName: String?,   // 所属文件夹名;同步按文件夹名关联,不用 uuid
        val description: String,
        val content: String,
        val lastUsedAt: Long,
        val updatedAt: Long,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE clipboard (" +
                "uuid TEXT PRIMARY KEY, content TEXT NOT NULL, " +
                "updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE phrase_folder (" +
                "uuid TEXT PRIMARY KEY, name TEXT NOT NULL, " +
                "sort_order INTEGER NOT NULL DEFAULT 0, " +
                "updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE phrase (" +
                "uuid TEXT PRIMARY KEY, folder_name TEXT, " +
                "description TEXT NOT NULL DEFAULT '', content TEXT NOT NULL, " +
                "last_used_at INTEGER NOT NULL DEFAULT 0, " +
                "sort_order INTEGER NOT NULL DEFAULT 0, " +
                "updated_at INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v2:常用语条目支持拖动排序,新增 sort_order 列
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE phrase ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
        }
        // v3:文件夹也支持拖动排序
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE phrase_folder ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
        }
        // v4:去除 deleted 列(改用硬删除)。重建三张表并顺手清掉历史软删除行(deleted=1)。
        // 用建新表→拷数据→删旧表→改名的方式,兼容所有 Android 自带的 SQLite 版本。
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE clipboard_new (" +
                "uuid TEXT PRIMARY KEY, content TEXT NOT NULL, updated_at INTEGER NOT NULL)")
            db.execSQL("INSERT INTO clipboard_new (uuid, content, updated_at) " +
                "SELECT uuid, content, updated_at FROM clipboard WHERE deleted = 0")
            db.execSQL("DROP TABLE clipboard")
            db.execSQL("ALTER TABLE clipboard_new RENAME TO clipboard")

            db.execSQL("CREATE TABLE phrase_folder_new (" +
                "uuid TEXT PRIMARY KEY, name TEXT NOT NULL, " +
                "sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)")
            db.execSQL("INSERT INTO phrase_folder_new (uuid, name, sort_order, updated_at) " +
                "SELECT uuid, name, sort_order, updated_at FROM phrase_folder WHERE deleted = 0")
            db.execSQL("DROP TABLE phrase_folder")
            db.execSQL("ALTER TABLE phrase_folder_new RENAME TO phrase_folder")

            db.execSQL("CREATE TABLE phrase_new (" +
                "uuid TEXT PRIMARY KEY, folder_uuid TEXT, content TEXT NOT NULL, " +
                "last_used_at INTEGER NOT NULL DEFAULT 0, " +
                "sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)")
            db.execSQL("INSERT INTO phrase_new " +
                "(uuid, folder_uuid, content, last_used_at, sort_order, updated_at) " +
                "SELECT uuid, folder_uuid, content, last_used_at, sort_order, updated_at " +
                "FROM phrase WHERE deleted = 0")
            db.execSQL("DROP TABLE phrase")
            db.execSQL("ALTER TABLE phrase_new RENAME TO phrase")
        }
        // v5:常用语条目拆分为「描述」+「实际内容」两部分,描述仅用于展示,发送时只发实际内容
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE phrase ADD COLUMN description TEXT NOT NULL DEFAULT ''")
        }
        // v6:同步不再使用 uuid 关联文件夹,常用语直接存「文件夹名」(folder_uuid -> folder_name)。
        // 重建 phrase 表并把旧 folder_uuid 翻译成对应的文件夹名;找不到文件夹的置为 NULL(未分类)。
        if (oldVersion < 6) {
            db.execSQL("CREATE TABLE phrase_new (" +
                "uuid TEXT PRIMARY KEY, folder_name TEXT, " +
                "description TEXT NOT NULL DEFAULT '', content TEXT NOT NULL, " +
                "last_used_at INTEGER NOT NULL DEFAULT 0, " +
                "sort_order INTEGER NOT NULL DEFAULT 0, " +
                "updated_at INTEGER NOT NULL)")
            db.execSQL("INSERT INTO phrase_new " +
                "(uuid, folder_name, description, content, last_used_at, sort_order, updated_at) " +
                "SELECT p.uuid, f.name, p.description, p.content, p.last_used_at, p.sort_order, p.updated_at " +
                "FROM phrase p LEFT JOIN phrase_folder f ON p.folder_uuid = f.uuid")
            db.execSQL("DROP TABLE phrase")
            db.execSQL("ALTER TABLE phrase_new RENAME TO phrase")
        }
    }

    private fun now() = System.currentTimeMillis()
    private fun newUuid() = UUID.randomUUID().toString()

    // ---------------------------------------------------------------- 剪贴板
    /** 最近的剪贴板条目,按更新时间倒序。 */
    fun recentClips(limit: Int = 50): List<Clip> {
        val out = ArrayList<Clip>()
        readableDatabase.rawQuery(
            "SELECT uuid, content, updated_at FROM clipboard " +
                "ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(Clip(c.getString(0), c.getString(1), c.getLong(2)))
        }
        return out
    }

    /**
     * 把内容存入剪贴板历史并置顶:
     * 若已存在相同内容,只刷新它的 updated_at;否则新插入一条。
     */
    fun upsertClipTop(content: String) {
        val db = writableDatabase
        val ts = now()
        db.rawQuery(
            "SELECT uuid FROM clipboard WHERE content = ? LIMIT 1",
            arrayOf(content)
        ).use { c ->
            if (c.moveToNext()) {
                val uuid = c.getString(0)
                db.update("clipboard", ContentValues().apply {
                    put("updated_at", ts)
                }, "uuid = ?", arrayOf(uuid))
                return
            }
        }
        db.insert("clipboard", null, ContentValues().apply {
            put("uuid", newUuid())
            put("content", content)
            put("updated_at", ts)
        })
    }

    /** 点击某条后置顶。 */
    fun touchClip(uuid: String) {
        writableDatabase.update("clipboard", ContentValues().apply {
            put("updated_at", now())
        }, "uuid = ?", arrayOf(uuid))
    }

    /** 硬删除:剪贴板不参与同步,直接从表中删除即可(无需墓碑)。 */
    fun deleteClip(uuid: String) {
        writableDatabase.delete("clipboard", "uuid = ?", arrayOf(uuid))
    }

    /**
     * 关键词搜索剪贴板历史。[terms] 为关键词列表,任一命中即算匹配,
     * 按最近更新时间倒序返回。
     */
    fun searchClips(terms: List<String>, limit: Int = SEARCH_LIMIT): List<Clip> {
        if (terms.isEmpty()) return emptyList()
        val where = terms.joinToString(" OR ") { "content LIKE ? ESCAPE '\\'" }
        val args = terms.map { likePattern(it) }.toTypedArray()
        val out = ArrayList<Clip>()
        readableDatabase.rawQuery(
            "SELECT uuid, content, updated_at FROM clipboard WHERE $where " +
                "ORDER BY updated_at DESC LIMIT $limit",
            args
        ).use { c ->
            while (c.moveToNext()) out.add(Clip(c.getString(0), c.getString(1), c.getLong(2)))
        }
        return out
    }

    // ---------------------------------------------------------------- 文件夹
    fun folders(): List<Folder> {
        val out = ArrayList<Folder>()
        readableDatabase.rawQuery(
            "SELECT uuid, name, updated_at FROM phrase_folder " +
                "ORDER BY sort_order ASC, updated_at ASC",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(Folder(c.getString(0), c.getString(1), c.getLong(2)))
        }
        return out
    }

    fun addFolder(name: String): String {
        val db = writableDatabase
        val uuid = newUuid()
        db.insert("phrase_folder", null, ContentValues().apply {
            put("uuid", uuid)
            put("name", name)
            put("sort_order", nextFolderSortOrder(db))   // 排到末尾
            put("updated_at", now())
        })
        return uuid
    }

    /** 当前最大文件夹 sort_order + 1。 */
    private fun nextFolderSortOrder(db: SQLiteDatabase): Long {
        db.rawQuery(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM phrase_folder", null
        ).use { c -> if (c.moveToNext()) return c.getLong(0) }
        return 0
    }

    /** 按给定 uuid 顺序重写文件夹 sort_order(拖动排序后调用)。不改 updated_at,排序不参与同步。 */
    fun reorderFolders(orderedUuids: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedUuids.forEachIndexed { i, uuid ->
                db.update("phrase_folder", ContentValues().apply { put("sort_order", i) },
                    "uuid = ?", arrayOf(uuid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 重命名文件夹,并同步改掉其下常用语记录的文件夹名。 */
    fun renameFolder(uuid: String, name: String) {
        val db = writableDatabase
        val oldName = folderNameOfUuid(db, uuid) ?: return
        val ts = now()
        db.update("phrase_folder", ContentValues().apply {
            put("name", name)
            put("updated_at", ts)
        }, "uuid = ?", arrayOf(uuid))
        db.update("phrase", ContentValues().apply {
            put("folder_name", name)
            put("updated_at", ts)
        }, "folder_name = ?", arrayOf(oldName))
    }

    /** 硬删除文件夹,并连带硬删除其下所有常用语条目。 */
    fun deleteFolder(uuid: String) {
        val db = writableDatabase
        val name = folderNameOfUuid(db, uuid)
        db.delete("phrase_folder", "uuid = ?", arrayOf(uuid))
        if (name != null) db.delete("phrase", "folder_name = ?", arrayOf(name))
    }

    /** 按名字删除本机所有同名文件夹及其下常用语(同步时按名字删除用)。 */
    fun deleteFolderByName(name: String) {
        val db = writableDatabase
        db.delete("phrase_folder", "name = ?", arrayOf(name))
        db.delete("phrase", "folder_name = ?", arrayOf(name))
    }

    private fun folderNameOfUuid(db: SQLiteDatabase, uuid: String): String? {
        db.rawQuery("SELECT name FROM phrase_folder WHERE uuid = ? LIMIT 1", arrayOf(uuid)).use { c ->
            if (c.moveToNext()) return c.getString(0)
        }
        return null
    }

    // ---------------------------------------------------------------- 常用语
    private fun readPhrases(sql: String, args: Array<String>?): List<Phrase> {
        val out = ArrayList<Phrase>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Phrase(
                        uuid = c.getString(0),
                        folderName = if (c.isNull(1)) null else c.getString(1),
                        description = c.getString(2),
                        content = c.getString(3),
                        lastUsedAt = c.getLong(4),
                        updatedAt = c.getLong(5),
                    )
                )
            }
        }
        return out
    }

    fun phrasesIn(folderName: String?): List<Phrase> {
        val base = "SELECT uuid, folder_name, description, content, last_used_at, updated_at " +
            "FROM phrase WHERE "
        // sort_order 为手动拖动排序;相同时(如旧数据)再按 updated_at 保持原顺序
        val order = "ORDER BY sort_order ASC, updated_at ASC"
        return if (folderName == null) {
            readPhrases("$base folder_name IS NULL $order", null)
        } else {
            readPhrases("$base folder_name = ? $order", arrayOf(folderName))
        }
    }

    /** 「最近」面板:点选过(last_used_at>0)的常用语,按点选时间倒序。 */
    fun recentPhrases(limit: Int = 30): List<Phrase> {
        return readPhrases(
            "SELECT uuid, folder_name, description, content, last_used_at, updated_at FROM phrase " +
                "WHERE last_used_at > 0 ORDER BY last_used_at DESC LIMIT $limit",
            null
        )
    }

    fun addPhrase(folderName: String?, description: String, content: String): String {
        val db = writableDatabase
        val uuid = newUuid()
        db.insert("phrase", null, ContentValues().apply {
            put("uuid", uuid)
            if (folderName == null) putNull("folder_name") else put("folder_name", folderName)
            put("description", description)
            put("content", content)
            put("last_used_at", 0)
            put("sort_order", nextSortOrder(db, folderName))   // 排到本文件夹末尾
            put("updated_at", now())
        })
        return uuid
    }

    /** 取某文件夹内当前最大 sort_order + 1,作为新条目的排序值。 */
    private fun nextSortOrder(db: SQLiteDatabase, folderName: String?): Long {
        val sql = "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM phrase " +
            "WHERE " +
            if (folderName == null) "folder_name IS NULL" else "folder_name = ?"
        val args = if (folderName == null) null else arrayOf(folderName)
        db.rawQuery(sql, args).use { c -> if (c.moveToNext()) return c.getLong(0) }
        return 0
    }

    /** 按给定 uuid 顺序重写 sort_order(拖动排序后调用)。不改 updated_at。 */
    fun reorderPhrases(orderedUuids: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedUuids.forEachIndexed { i, uuid ->
                db.update("phrase", ContentValues().apply { put("sort_order", i) },
                    "uuid = ?", arrayOf(uuid))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 点选常用语后更新最近使用时间。 */
    fun touchPhrase(uuid: String) {
        writableDatabase.update("phrase", ContentValues().apply {
            put("last_used_at", now())
        }, "uuid = ?", arrayOf(uuid))
    }

    /** 修改常用语的描述 + 实际内容。 */
    fun updatePhrase(uuid: String, description: String, content: String) {
        writableDatabase.update("phrase", ContentValues().apply {
            put("description", description)
            put("content", content)
            put("updated_at", now())
        }, "uuid = ?", arrayOf(uuid))
    }

    /** 硬删除:常用语不留软删除墓碑,直接从表中删除。 */
    fun deletePhrase(uuid: String) {
        writableDatabase.delete("phrase", "uuid = ?", arrayOf(uuid))
    }

    /** 按身份(文件夹名+描述+内容)删除本机所有匹配的常用语(同步时按名字删除用,一并清掉重复行)。 */
    fun deletePhraseByIdentity(folderName: String?, description: String, content: String) {
        val db = writableDatabase
        if (folderName == null) {
            db.delete("phrase", "folder_name IS NULL AND description = ? AND content = ?",
                arrayOf(description, content))
        } else {
            db.delete("phrase", "folder_name = ? AND description = ? AND content = ?",
                arrayOf(folderName, description, content))
        }
    }

    /**
     * 关键词搜索常用语。[terms] 为关键词列表,内容、描述或所属文件夹名
     * 任一命中即算匹配;最近点选过的排在前面。
     */
    fun searchPhrases(terms: List<String>, limit: Int = SEARCH_LIMIT): List<Phrase> {
        if (terms.isEmpty()) return emptyList()
        val cond = terms.joinToString(" OR ") {
            "(content LIKE ? ESCAPE '\\' OR description LIKE ? ESCAPE '\\' " +
                "OR folder_name LIKE ? ESCAPE '\\')"
        }
        val args = ArrayList<String>(terms.size * 3)
        for (t in terms) {
            val p = likePattern(t)
            args.add(p); args.add(p); args.add(p)
        }
        return readPhrases(
            "SELECT uuid, folder_name, description, content, last_used_at, updated_at " +
                "FROM phrase WHERE $cond " +
                "ORDER BY last_used_at DESC, updated_at DESC LIMIT $limit",
            args.toTypedArray()
        )
    }

    /** 把用户输入转成 LIKE 的「包含」模式,并转义 SQL 通配符(% _ \)。 */
    private fun likePattern(s: String): String =
        "%" + s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    // ---------------------------------------------------------------- 同步导出/导入
    /** 导出全部行,供与云端比较/上传。同步只带名字类字段,不带本机 uuid。 */
    fun exportFolders(): JSONArray =
        queryToJson("SELECT name, sort_order, updated_at FROM phrase_folder")

    fun exportPhrases(): JSONArray =
        queryToJson(
            "SELECT folder_name, description, content, last_used_at, sort_order, updated_at " +
                "FROM phrase"
        )

    private fun queryToJson(sql: String): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(sql, null).use { c ->
            val cols = c.columnNames
            while (c.moveToNext()) {
                val o = JSONObject()
                for (i in cols.indices) {
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> o.put(cols[i], JSONObject.NULL)
                        Cursor.FIELD_TYPE_INTEGER -> o.put(cols[i], c.getLong(i))
                        else -> o.put(cols[i], c.getString(i))
                    }
                }
                arr.put(o)
            }
        }
        return arr
    }

    /** 排序不参与同步:按文件夹「名字」匹配,已存在的保留本地 uuid/sort_order,不存在则新建并排到本地末尾。 */
    fun applyFolderRow(o: JSONObject) {
        val db = writableDatabase
        val name = o.getString("name")
        val cv = ContentValues().apply {
            put("updated_at", o.optLong("updated_at"))
        }
        val rows = db.update("phrase_folder", cv, "name = ?", arrayOf(name))
        if (rows == 0) {
            cv.put("uuid", newUuid())
            cv.put("name", name)
            cv.put("sort_order", nextFolderSortOrder(db))
            db.insert("phrase_folder", null, cv)
        }
    }

    /** 同上:按身份(文件夹名+描述+内容)匹配,已存在的只更新时间、保留本地 uuid/sort_order;新行排到对应文件夹末尾。 */
    fun applyPhraseRow(o: JSONObject) {
        val db = writableDatabase
        val rawFolder = if (o.isNull("folder_name")) "" else o.optString("folder_name")
        val folderName = rawFolder.ifEmpty { null }
        val description = o.optString("description")
        val content = o.getString("content")
        val where: String
        val args: Array<String>
        if (folderName == null) {
            where = "folder_name IS NULL AND description = ? AND content = ?"
            args = arrayOf(description, content)
        } else {
            where = "folder_name = ? AND description = ? AND content = ?"
            args = arrayOf(folderName, description, content)
        }
        val existing = db.rawQuery("SELECT uuid FROM phrase WHERE $where LIMIT 1", args).use { c ->
            if (c.moveToNext()) c.getString(0) else null
        }
        if (existing != null) {
            db.update("phrase", ContentValues().apply {
                put("last_used_at", o.optLong("last_used_at"))
                put("updated_at", o.optLong("updated_at"))
            }, "uuid = ?", arrayOf(existing))
            return
        }
        db.insert("phrase", null, ContentValues().apply {
            put("uuid", newUuid())
            if (folderName == null) putNull("folder_name") else put("folder_name", folderName)
            put("description", description)
            put("content", content)
            put("last_used_at", o.optLong("last_used_at"))
            put("sort_order", nextSortOrder(db, folderName))
            put("updated_at", o.optLong("updated_at"))
        })
    }

    /** 切换账号登录时清空本机同步数据(三张表整表删除),改用新账号的云端数据。 */
    fun clearSyncTables() {
        val db = writableDatabase
        db.execSQL("DELETE FROM clipboard")
        db.execSQL("DELETE FROM phrase_folder")
        db.execSQL("DELETE FROM phrase")
    }

    companion object {
        const val DB_NAME = "pyime_data.db"
        const val DB_VERSION = 6
        const val SEARCH_LIMIT = 30   // 搜索面板每类(剪贴板/常用语)最多展示的条数
    }
}
