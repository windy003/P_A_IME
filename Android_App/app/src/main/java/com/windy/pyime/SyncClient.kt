package com.windy.pyime

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 与 Cloudflare Worker 同步后端通信(账号体系版)。
 *
 * 协议:
 *   POST /register  头 X-Admin-Key   body {username,password}  仅管理员可注册
 *   POST /login                      body {username,password}  -> {token,username}
 *   POST /logout    头 X-Auth-Token                            注销本设备这条 token(其他设备不受影响)
 *   POST /pull      头 X-Auth-Token                            -> {clipboard,folders,phrases}
 *   POST /push      头 X-Auth-Token  body {folders,phrases} 按名字写入/更新;
 *                                    body {del:{folders:[name],phrases:[{folder_name,description,content}]}} 按名字硬删除
 *
 * 同步数据不含 uuid:文件夹用 name 标识,常用语用 folder_name+description+content 标识。
 * pull/push 需要先 login 拿到 token 并用本实例的 token 字段。
 * 所有方法均为阻塞网络调用,必须在后台线程使用。
 */
class SyncClient(baseUrl: String, private val token: String? = null) {
    private val base = baseUrl.trimEnd('/')

    /** 服务器返回非 2xx。code 为 HTTP 状态码;401 表示 token 已失效,需要重新登录。 */
    class HttpException(val code: Int, message: String) : RuntimeException(message) {
        val isTokenExpired: Boolean get() = code == 401
    }

    class RemoteData(
        val clipboard: JSONArray,
        val folders: JSONArray,
        val phrases: JSONArray,
    )

    /** 管理员注册新账号(adminKey = Worker 的 ADMIN_KEY)。成功返回 null,失败返回错误信息。 */
    fun register(adminKey: String, username: String, password: String): String? = try {
        post("/register", JSONObject().apply {
            put("username", username); put("password", password)
        }, headers = mapOf("X-Admin-Key" to adminKey))
        null
    } catch (e: Exception) {
        e.message ?: "注册失败"
    }

    /** 登录,成功返回 token,失败抛异常(异常信息为服务器返回的错误文案)。 */
    fun login(username: String, password: String): String {
        val o = post("/login", JSONObject().apply {
            put("username", username); put("password", password)
        })
        val t = o.optString("token")
        if (t.isEmpty()) throw RuntimeException("服务器未返回 token")
        return t
    }

    fun pull(): RemoteData {
        val o = post("/pull", JSONObject(), authed = true)
        return RemoteData(
            o.optJSONArray("clipboard") ?: JSONArray(),
            o.optJSONArray("folders") ?: JSONArray(),
            o.optJSONArray("phrases") ?: JSONArray(),
        )
    }

    /** 注销本机这条 token(只影响这一台设备);尽力而为,失败也不影响本地退出。 */
    fun logout() {
        try {
            post("/logout", JSONObject(), authed = true)
        } catch (e: Exception) {
            // 网络不通时忽略:本地 token 已经删了,服务器那条到期自然回收
        }
    }

    /** 上传文件夹与常用语(剪贴板不参与同步)。 */
    fun push(folders: JSONArray, phrases: JSONArray) {
        post("/push", JSONObject().apply {
            put("folders", folders)
            put("phrases", phrases)
        }, authed = true)
    }

    /** 删除云端的文件夹/常用语(按名字硬删除):folders 为文件夹名数组,phrases 为身份对象数组。 */
    fun pushDelete(folders: JSONArray, phrases: JSONArray) {
        post("/push", JSONObject().apply {
            put("del", JSONObject().apply {
                put("folders", folders)
                put("phrases", phrases)
            })
        }, authed = true)
    }

    /** 发 POST 请求并返回响应 JSON;非 2xx 时抛出携带服务器 error 文案的异常。 */
    private fun post(
        path: String,
        body: JSONObject,
        authed: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (authed) setRequestProperty("X-Auth-Token", token ?: "")
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(text).optString("error") } catch (e: Exception) { "" }
                throw HttpException(code, if (msg.isNotEmpty()) msg else "HTTP $code")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
