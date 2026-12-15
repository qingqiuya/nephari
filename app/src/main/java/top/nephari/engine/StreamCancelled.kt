package top.nephari.engine

/**
 * ★★ 2026-12-04：**「按了停止」= 真的把这次请求断掉**。
 *
 * 病根（改造前）：`AgentSession.cancelled` 只在**每轮开头**判一次 ——
 *   模型正在吐字时按停止，只能等这一轮流完（最长 120s 读超时）才在**下一轮**开头退出，
 *   ⇒ 界面上「停止」像是没按；而且这一轮的钱**照花**。
 *
 * 现在的链路：
 *   1. `ChatScreen.stopGen()` ⇒ `session.cancel()`（先断请求，再停 UI）
 *   2. 客户端（[OpenAiCompatClient] / [ChatGptClient]）在流循环里**每读一行先问** `isCancelled()`
 *   3. true ⇒ 抛本异常 ⇒ `finally { resp.close() }` 真的掐掉 socket（请求断，不再计费）
 *   3b. ★★ 2026-12-04 补：卡住不吐字时（`readUtf8Line()` 阻塞）由 [ChatApi.abort] 掐 ——
 *      `call.cancel()` ⇒ 读取抛 IOException ⇒ 客户端判 `isCancelled()` 为真 ⇒ 也转成本异常
 *   4. 引擎把本异常**单独**接住 ⇒ `AgentEvent.Cancelled`（2026-12-04 之前是 `Failed("已取消…")`），
 *      ✗ 不发 `AssistantDone`（半截内容不许被当成正常答案）
 *   5. UI 收到 `Cancelled` 只复位界面：✗ 不落库、✗ 不留“已取消”记录、✗ 不弹错误
 *
 * ★ 纪律：
 *   ① **不是网络故障** —— ✗ 不许被「重试」逻辑吞掉（`execute()` 只重试 HttpError / IOException，
 *      本异常是 RuntimeException 且抛在**读流阶段**，天然不会被重试；
 *      ★ 2026-12-04 补：`abort()` 引起的 IOException 在 catch 里**先判取消再决定要不要重试**）
 *   ② **不记账** —— 取消的这一轮没有「完整答案」，✗ 不写 usage / 不落库
 *   ③ 直接抛而不是 `break`：break 会走到「拼出完整回复」那一步 ⇒ 半截内容变成正常答案
 */
class StreamCancelled : RuntimeException("已取消")
