package top.nephari.data

/**
 * ★★ 2026-10-17（A6 返工）：连接列表的 JSON 编解码 —— **单独拿出来，纯函数、单测能直接测**。
 *
 * 为什么要有这个文件（真事）：
 *   A6 加 `keyCount` 时多打了一个引号，写出来是
 *     `"keyCount":1","proxy":"…"`   ← 中间多一个 `"`
 *   而读的时候是 `org.json.JSONArray(raw)`（严格解析）＋ `runCatching{}.getOrDefault(emptyList())`
 *   ⇒ **整串解析失败被静默吞掉 ⇒ 连接列表变成空**（真机 `models.xml` 里就是这么一串，
 *   2026-10-17 20:1x 亲眼看到；再存一次就是永久丢掉连接配置）。这是"静默清空配置"级别的问题。
 *
 * 现在：
 *   · 编码搬进这里，用单测钉死「编出来的一定能被 org.json 严格解析」，并且字段能读回
 *   · 读之前先跑 [repair]，把 A6 那版写坏的形态修回来（老数据能救，不用人重填）
 *   · 只依赖模型数据类，不碰 SharedPreferences / 保险柜（副作用留在 ModelStore 里）
 */
object ConnJson {

    /** A6 那版写坏的形态：`"keyCount":<数字>"` 后面多一个引号 */
    private val BROKEN_KEY_COUNT = Regex("\"keyCount\":(\\d+)\"")

    /**
     * 转义进 JSON 字符串。
     * ★ 反斜杠必须**先**转（否则会把它自己插进去的转义再转一遍）；
     * ★ 换行/回车/制表符也得转 —— B12 的「自定义请求头」就是**一行一个** `Key: Value`，
     *   里面天然带换行；不转 ⇒ 整串 JSON 不合法 ⇒ 又回到"静默清空连接"（单测当场抓到过）。
     */
    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")

    /**
     * 编成 `models.xml` 里那串 JSON。
     * ★ `apiKey` 永远写空串 —— 真值在密钥保险柜（Q9 定的口径，别改回去）。
     */
    fun encode(list: List<Connection>): String {
        val sb = StringBuilder("[")
        list.forEachIndexed { i, c ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(esc(c.id)).append("\",\"name\":\"").append(esc(c.name))
                .append("\",\"vendor\":\"").append(esc(c.vendor))
                .append("\",\"vendorApi\":\"").append(esc(c.vendorApi))
                .append("\",\"vendorSources\":[")
            c.vendorApiSources.forEachIndexed { j, src ->
                if (j > 0) sb.append(',')
                sb.append('"').append(esc(src)).append('"')
            }
            sb.append("]")
                .append(",\"baseUrl\":\"").append(esc(c.baseUrl)).append("\",\"apiKey\":\"\"")
                .append(",\"path\":\"").append(esc(c.apiPath))
                // ★★ 2026-12-05：视频接口规范 / 媒体附加参数（旧版读不到就按空处理，语义不变）
                .append("\",\"videoApi\":\"").append(esc(c.videoApi))
                .append("\",\"mediaParams\":\"").append(esc(c.mediaParams))
                .append("\",\"enabled\":").append(c.enabled)
                .append(",\"sendReasoning\":").append(c.sendReasoning)
                .append(",\"fetchBalance\":").append(c.fetchBalance)
                .append(",\"balancePath\":\"").append(esc(c.balancePath))
                .append("\",\"balanceJsonPath\":\"").append(esc(c.balanceJsonPath))
                .append("\",\"authKind\":\"").append(esc(c.authKind))
                .append("\",\"authAccount\":\"").append(esc(c.authAccount))
                // ★★ A6：备用密钥把数。
                //   ★ 这里开头的 `\"` 是**闭合上一段 authAccount 的字符串值**，不能省；
                //     而后面数字**不需要**再补引号（上一版就是多补了一个 ⇒ 整串不合法）。
                .append("\",\"keyCount\":").append(c.keyCount.coerceAtLeast(1))
                .append(",\"proxy\":\"").append(esc(c.proxy))
                .append("\",\"headers\":\"").append(esc(c.headers))
                .append("\",\"models\":[")
            c.models.forEachIndexed { j, m ->
                if (j > 0) sb.append(',')
                sb.append("{\"modelId\":\"").append(esc(m.modelId)).append("\",\"favorite\":").append(m.favorite)
                    .append(",\"enabled\":").append(m.enabled).append('}')
            }
            sb.append("]}")
        }
        sb.append(']')
        return sb.toString()
    }

    /** 把已知的坏形态修回合法 JSON（幂等；合法串原样返回） */
    fun repair(raw: String): String = BROKEN_KEY_COUNT.replace(raw) { m -> "\"keyCount\":" + m.groupValues[1] }
}
