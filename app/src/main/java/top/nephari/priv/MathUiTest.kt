package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import top.nephari.data.ConversationRepo
import top.nephari.engine.ChatMsg
import java.io.File

/**
 * ★★ beta 0.3.0（公式渲染）—— 真机看图用的注入钩子。
 *
 * 为什么需要它：公式渲染对不对，**只能靠眼睛**（基线有没有对齐、行高会不会串、长公式折不折行）。
 * 但这台机器上不一定有能用的模型 key，靠"发一句让模型写公式"经常卡在 401 上。
 * 所以直接往库里塞一条**assistant 消息**（内容固定），打开会话就能看渲染结果 —— 与模型无关。
 *
 * 用法（adb；结果写 files/last-mathui.json）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MATHUI --es do seed
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MATHUI --es do cleanup
 *
 * 纪律：只碰标题以 [TITLE_PREFIX] 开头的会话（清理时按标题找，不误删真会话）。
 */
object MathUiTest {

    private const val TAG = "NephosTest"
    const val TITLE_PREFIX = "测试 · 公式"
    private const val TITLE_PREFIX_IMG = "测试 · 图片"
    private const val TITLE_PREFIX_CODE = "测试 · 代码"

    /** 覆盖：行内、独立、分式/根号/求和/积分/矩阵/化学式，外加一个表格和一个图表（看块间距） */
    private val SAMPLE = """
行内公式先来一条：质能方程 ${'$'}E = mc^2${'$'} ，二次方程求根 ${'$'}x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}${'$'} ，夹在中文里也要对得齐。

独立成行的：

${'$'}${'$'}
\int_0^\infty e^{-x^2}\,dx = \frac{\sqrt{\pi}}{2}
${'$'}${'$'}

多行推导（`aligned`）：

${'$'}${'$'}
\begin{aligned}
(a+b)^2 &= a^2 + 2ab + b^2 \\
(a-b)^2 &= a^2 - 2ab + b^2
\end{aligned}
${'$'}${'$'}

矩阵与化学式：

${'$'}${'$'}
A = \begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}, \qquad \ce{2H2 + O2 -> 2H2O}
${'$'}${'$'}

长行内公式（要能在运算符后折行，不许撑出气泡）：
${'$'}\sum_{k=1}^{n} k^3 = \left(\frac{n(n+1)}{2}\right)^2 = \frac{n^2(n+1)^2}{4}${'$'} 后面接着中文，看行高会不会把上下两行挤开。

表格里也来一条（单元格内公式）：

| 量 | 公式 | 值 |
|---|---|---|
| 动能 | ${'$'}\frac{1}{2}mv^2${'$'} | 待算 |
| 引力 | ${'$'}G\frac{m_1 m_2}{r^2}${'$'} | 待算 |

```mermaid
graph LR
  A[输入] --> B[公式] --> C[渲染]
```

最后一句普通文字，看换行间距有没有被上面那些高公式撑歪。
""".trimIndent()

    fun run(app: Context, intent: Intent): String {
        runCatching { top.nephari.Prefs.init(app) }
        runCatching { ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "seed" }
        return try {
            when (what) {
                "seed" -> seed(app)
                "images" -> seedImages(app, intent)
                "code" -> seedCode(app)
                "cleanup" -> cleanup(app)
                else -> "未知 do=$what"
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_MATHUI 异常", e)
            write(app, JSONObject().apply { put("do", what); put("error", e.toString()) })
            "公式自检异常：${e.message}"
        }
    }

    private fun seed(app: Context): String {
        cleanup(app)                     // 先清旧的，保证每次只有一条
        val convId = ConversationRepo.newConversation("${TITLE_PREFIX}渲染")
        ConversationRepo.append(convId, ChatMsg(role = "user", content = "（公式渲染自检：下面这条是脚本塞的）"))
        ConversationRepo.append(convId, ChatMsg(role = "assistant", content = SAMPLE))
        val j = JSONObject().apply {
            put("do", "seed"); put("convId", convId); put("chars", SAMPLE.length)
            put("result", "已插入会话 $convId")
        }
        write(app, j)
        Log.i(TAG, "TEST_MATHUI seed → conv $convId")
        return "已插入会话 $convId（标题「${TITLE_PREFIX}渲染」）"
    }

    /**
     * ★★ beta 0.5.0：图片块自检 —— 把 `filesDir/imgtest/` 下的五种图 ＋ 三种「不该画」的情形各来一条。
     * 文件由 adb 推进去（`run-as ... cp`），这里只负责把它们引用出来。
     */
    private fun seedImages(app: Context, intent: Intent): String {
        val dir = java.io.File(app.filesDir, "imgtest")
        val files = listOf("t.png", "t.jpg", "t.webp", "t.heic", "t.svg")
        val have = files.filter { java.io.File(dir, it).isFile }
        if (have.isEmpty()) return "先把图推进 files/imgtest/（t.png/t.jpg/t.webp/t.heic/t.svg）"
        val base = dir.absolutePath
        val md = buildString {
            append("图片块自检（应有 ${have.size} 张图 ＋ 三条如实报错）：\n\n")
            if (java.io.File(dir, "t.png").isFile) append("![PNG · 640×360]($base/t.png)\n\n")
            if (java.io.File(dir, "t.jpg").isFile) append("![JPG]($base/t.jpg)\n\n")
            if (java.io.File(dir, "t.webp").isFile) append("![WEBP]($base/t.webp)\n\n")
            if (java.io.File(dir, "t.heic").isFile) append("![HEIF（Android 9+ 才解得了）]($base/t.heic)\n\n")
            if (java.io.File(dir, "t.svg").isFile) append("![SVG · 走 WebView 离线渲染]($base/t.svg)\n\n")
            append("网络图（不自动联网，点一下才加载）：\n\n")
            append("![网络图](https://example.com/not-a-real-image.png)\n\n")
            append("越界路径（必须被拒）：\n\n")
            append("![偷看的](file:///data/system/packages.xml)\n\n")
            // ★ 动图（gif / 动 webp / apng）—— 文件在就各来一条
            listOf("t.gif" to "GIF 动图", "t.anim.webp" to "动 WebP", "t.apng" to "APNG").forEach { (f, label) ->
                if (java.io.File(dir, f).isFile) append("![$label]($base/$f)\n\n")
            }
            // ★ 音频块（有文件就各来一条）—— TTS 出来的 wav / 常见容器都该能放
            listOf("t.mp3" to "MP3 · 4 秒", "t.m4a" to "M4A · 3 秒", "t.ogg" to "OGG · 3 秒", "t.wav" to "WAV · 2 秒").forEach { (f, label) ->
                if (java.io.File(dir, f).isFile) append("![$label]($base/$f)\n\n")
            }
            // ★ content:// 那条由广播参数给（--es contentUri content://media/external/images/media/123）
            val cu = intent.getStringExtra("contentUri")?.trim().orEmpty()
            if (cu.isNotEmpty()) append("来自相册（content 协议）：\n\n![相册图]($cu)\n\n")
            append("夹在句子中间的图 **不**算图片块：这是 ![](x.png) 行内文字。")
        }
        cleanup(app)
        val convId = ConversationRepo.newConversation("测试 · 图片块")
        ConversationRepo.append(convId, ChatMsg(role = "user", content = "（图片块自检：下面是脚本塞的）"))
        ConversationRepo.append(convId, ChatMsg(role = "assistant", content = md))
        val j = JSONObject().apply {
            put("do", "images"); put("convId", convId); put("found", have.joinToString(","))
            put("result", "已插入会话 $convId（可用图 ${have.size} 种）")
        }
        write(app, j)
        return "已插入会话 $convId"
    }

    /** ★★ beta 0.5.3：代码块折叠自检 —— 短块（不折）＋ 长块（折起来）各一条 */
    private fun seedCode(app: Context): String {
        cleanup(app)
        val long = buildString {
            append("def fib(n):\n")
            for (i in 2..40) append("    step$i = ${i - 1} + step${i - 1}  # 第 $i 行\n")
            append("    return step40\n")
        }
        val md = buildString {
            append("短代码块（5 行，不该折）：\n\n")
            append("```python\n")
            append("def add(a, b):\n")
            append("    return a + b\n")
            append("\n")
            append("print(add(1, 2))\n")
            append("```\n\n")
            append("长代码块（42 行，应该折起来，显示「还有 26 行」）：\n\n")
            append("```python\n")
            append(long)
            append("```\n\n")
            append("后面还有一句正文，看折叠有没有把后面的东西顶掉。")
        }
        val convId = ConversationRepo.newConversation("测试 · 代码块")
        ConversationRepo.append(convId, ChatMsg(role = "user", content = "（代码块折叠自检：下面是脚本塞的）"))
        ConversationRepo.append(convId, ChatMsg(role = "assistant", content = md))
        val j = JSONObject().apply {
            put("do", "code"); put("convId", convId); put("lines", long.split('\n').size)
            put("result", "已插入会话 $convId")
        }
        write(app, j)
        return "已插入会话 $convId"
    }

    private fun cleanup(app: Context): String {
        val hit = ConversationRepo.listAll().filter {
            it.title.startsWith(TITLE_PREFIX) || it.title.startsWith(TITLE_PREFIX_IMG) || it.title.startsWith(TITLE_PREFIX_CODE)
        }
        hit.forEach { ConversationRepo.delete(it.id) }
        val j = JSONObject().apply {
            put("do", "cleanup"); put("deleted", hit.size)
            put("result", "清掉 ${hit.size} 条测试会话")
        }
        write(app, j)
        return "清掉 ${hit.size} 条测试会话"
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-mathui.json").writeText(j.toString(2)) }
    }
}
