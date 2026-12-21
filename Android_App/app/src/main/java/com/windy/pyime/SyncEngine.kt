package com.windy.pyime

import org.json.JSONArray
import org.json.JSONObject

/**
 * 增量双向同步的核心逻辑(不含网络/UI)。
 *
 * 比较规则完全按「名字」,不使用 uuid:
 *  - 文件夹:按文件夹名匹配;同名即视为同一个文件夹。
 *  - 常用语:按「所在文件夹名 + 描述 + 文本内容」匹配。
 *  - 仅一端有  -> 差异项,归有数据的那一端(补齐到另一端)
 *  - 两端都有  -> 视为一致
 *  - 同一端里有多行身份相同(重复)-> 合并显示为一条;删除时按身份把所有重复行一并删掉。
 *
 * 删除的传播由比较面板里长按「删除该端数据」显式完成(本地直接删行、云端发删除请求),
 * 而非靠时间戳自动覆盖。
 *
 * 执行同步时,对每个差异项:
 *  - winner 来自云端 -> 按名字写入本地
 *  - winner 来自本地 -> 加入待上传列表
 * 剪贴板不参与比较/同步。
 */
class SyncEngine(private val ds: DataStore) {

    enum class Kind { CLIP, FOLDER, PHRASE }
    enum class Origin { LOCAL, REMOTE }

    /** 一条待确认的差异。 */
    class Diff(
        val kind: Kind,
        val key: String,      // 身份 key:文件夹名 / 常用语(folder_name + description + content)
        val label: String,    // 列表主文本
        val detail: String,   // 来源说明:仅本地/仅云端
        val winner: JSONObject,
        val origin: Origin,
    )

    /** 计算差异项(仅文件夹与常用语;剪贴板不参与比较/同步)。 */
    fun computeDiffs(remote: SyncClient.RemoteData): List<Diff> {
        val out = ArrayList<Diff>()
        out += diffFoldersByName(ds.exportFolders(), remote.folders)
        out += diffPhrasesByPath(ds.exportPhrases(), remote.phrases)
        return out
    }

    /** 文件夹按「名字」比较:同名即视为同一个文件夹;仅一端有 -> 补到另一端。 */
    private fun diffFoldersByName(localArr: JSONArray, remoteArr: JSONArray): List<Diff> {
        fun index(arr: JSONArray): LinkedHashMap<String, JSONObject> {
            val m = LinkedHashMap<String, JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val n = o.optString("name")
                if (n.isNotEmpty()) m.putIfAbsent(n, o)
            }
            return m
        }
        val local = index(localArr); val remote = index(remoteArr)
        val out = ArrayList<Diff>()
        val allNames = LinkedHashSet<String>().apply { addAll(local.keys); addAll(remote.keys) }
        for (n in allNames) {
            val l = local[n]; val r = remote[n]
            when {
                l != null && r == null ->
                    out.add(Diff(Kind.FOLDER, n, "文件夹:$n", "仅本地", l, Origin.LOCAL))
                r != null && l == null ->
                    out.add(Diff(Kind.FOLDER, n, "文件夹:$n", "仅云端", r, Origin.REMOTE))
                // 同名 -> 视为同一文件夹,无差异
            }
        }
        return out
    }

    /** 常用语的文件夹名(空/缺失统一成 "")。 */
    private fun folderNameOf(o: JSONObject): String =
        if (o.isNull("folder_name")) "" else o.optString("folder_name")

    /**
     * 常用语按「文件夹名 + 描述 + 文本内容」比较(均不看 uuid)。
     * 仅一端有 -> 补到另一端;同一端的重复条目合并为一条差异。
     */
    private fun diffPhrasesByPath(localArr: JSONArray, remoteArr: JSONArray): List<Diff> {
        fun keyOf(o: JSONObject): String =
            folderNameOf(o) + "\t" + o.optString("description") + "\t" + o.optString("content")
        fun index(arr: JSONArray): LinkedHashMap<String, JSONObject> {
            val m = LinkedHashMap<String, JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                m.putIfAbsent(keyOf(o), o)
            }
            return m
        }
        val local = index(localArr)
        val remote = index(remoteArr)
        val out = ArrayList<Diff>()
        val allKeys = LinkedHashSet<String>().apply { addAll(local.keys); addAll(remote.keys) }
        for (k in allKeys) {
            val l = local[k]; val r = remote[k]
            when {
                l != null && r == null ->
                    out.add(Diff(Kind.PHRASE, k, "常用语:" + phraseLabel(l), "仅本地", l, Origin.LOCAL))
                r != null && l == null ->
                    out.add(Diff(Kind.PHRASE, k, "常用语:" + phraseLabel(r), "仅云端", r, Origin.REMOTE))
                // 两端同路径同内容 -> 一致,无差异
            }
        }
        return out
    }

    /** 常用语展示文本:描述在前(为空则省略)+ 实际内容,与面板列表的显示顺序一致。 */
    private fun phraseLabel(o: JSONObject): String {
        val desc = o.optString("description")
        val content = o.optString("content")
        return if (desc.isBlank()) content else "[$desc] $content"
    }

    /** 应用结果:需要上传到云端的数据(仅文件夹/常用语)。 */
    class Result(
        val pushFolder: JSONArray,
        val pushPhrase: JSONArray,
    )

    /**
     * 执行同步:云端 winner 按名字写本地,本地 winner 收集待上传(仅文件夹/常用语,剪贴板不参与)。
     * 文件夹先于常用语写入(保证归属文件夹已存在)。
     */
    fun apply(diffs: List<Diff>): Result {
        val pushFolder = JSONArray()
        val pushPhrase = JSONArray()

        // 先写文件夹,再写常用语
        for (d in diffs) {
            if (d.kind != Kind.FOLDER) continue
            if (d.origin == Origin.REMOTE) ds.applyFolderRow(d.winner)
            else pushFolder.put(d.winner)
        }
        for (d in diffs) {
            if (d.kind != Kind.PHRASE) continue
            if (d.origin == Origin.REMOTE) ds.applyPhraseRow(d.winner)
            else pushPhrase.put(d.winner)
        }

        return Result(pushFolder, pushPhrase)
    }
}
