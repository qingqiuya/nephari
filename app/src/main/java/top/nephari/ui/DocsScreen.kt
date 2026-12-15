package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/**
 * ★★ 2026-12-06 推倒重写：【使用文档】—— 抽屉「使用文档」一栏。
 *
 * 口径：
 *   · 内容**内置**（✗ 不联网也能看；本文件即唯一出处，✗ 不放空壳）
 *   · 排版：五大章节 ⇒ [NephFoldCard] 折叠卡片（第一章默认展开），间距全量走 [Neph] 的 spacing / type / colors token
 *   · 人话：✗ 「一键点火」「真·整机 root」「权限（四档）」这类刷机黑话一律清退
 *   · 无障碍接 `ui/A11y.kt`（装饰元素=读屏跳过；整页一次遍历）
 */

/** 章内小节标题 */
@Composable
private fun DocH(t: String) {
    Text(t, style = Neph.type.bodyStrong, color = Neph.colors.primary)
}

/** 正文一段（宽度有界 + 可换行；✗ 不 maxLines 截断正文） */
@Composable
private fun DocP(t: String) {
    Text(t, style = Neph.type.body, color = Neph.colors.muted)
}

/** 编号步骤：圆形序号 ＋ 一句标题 ＋ 详细说明 */
@Composable
private fun DocStep(n: String, title: String, body: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(Neph.colors.primaryContainer).a11yDecorative(),
            contentAlignment = Alignment.Center,
        ) {
            Text(n, style = Neph.type.labelStrong, color = Neph.colors.primary)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
            Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
            Text(body, style = Neph.type.body, color = Neph.colors.muted)
        }
    }
}

/** 要点：小圆点 ＋ 加重标题 ＋ 说明 */
@Composable
private fun DocBullet(title: String, body: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.padding(top = Neph.spacing.space2).size(5.dp).clip(CircleShape)
                .background(Neph.colors.primary).a11yDecorative(),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
            Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
            Text(body, style = Neph.type.body, color = Neph.colors.muted)
        }
    }
}

/** 问答一行 */
@Composable
private fun DocQA(q: String, a: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
        Text(q, style = Neph.type.bodyStrong, color = Neph.colors.text)
        Text(a, style = Neph.type.body, color = Neph.colors.muted)
    }
}

/** 补充说明（弱化一档的脚注） */
@Composable
private fun DocNote(t: String) {
    Text(t, style = Neph.type.footnote, color = Neph.colors.faint)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocsScreen(onBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = { NephTopBar("使用文档", onBack) },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4)
                .verticalScroll(rememberScrollState())
                .a11yTraversalGroup(),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ================= 卷首 =================
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text("Nephari 使用指南", style = Neph.type.h1, color = Neph.colors.text)
                    DocP("从开箱到进阶，五章读完即可上手：先把模型接上、把助手的脾气调顺，剩下的玩法按兴趣慢慢翻。")
                    DocNote("本页内容内置于 App，断网也能查看。")
                }
            }

            // ================= ① 快速上手 =================
            NephFoldCard(
                title = "① 快速上手 · 三步开箱",
                subtitle = "接入模型 · 定制助手 · 开第一句话",
                initiallyOpen = true,
            ) {
                DocStep(
                    "1", "添加模型服务",
                    "前往「设置 → 模型服务」，添加你的 API 服务商（填地址与密钥，点「拉取模型」就能列出可用模型）；" +
                        "再到「设置 → 模型分工与调度」，把日常对话指派给主模型。没有配置模型之前，助手不会回复任何内容。",
                )
                DocStep(
                    "2", "打造专属助手",
                    "在「设置 → 助手人格」定制头像、称呼与系统提示词，让它说话像你期待的样子；" +
                        "再打开「设置 → 长期记忆」，把称谓、习惯、忌讳这些长期有效的事记进去 —— 从此越聊越懂你。",
                )
                DocStep(
                    "3", "开启沉浸对话",
                    "回到开始页新建会话就能开聊。长对话会自动压缩历史、控制开销；" +
                        "会话标题按极客笔记的风格自动命名，不满意也可以随手改。",
                )
                HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space1))
                DocNote("三步走完就可用。后面四章讲的是玩法、权限与调优，不必一次读完。")
            }

            // ================= ② 核心系统与进阶玩法 =================
            NephFoldCard(
                title = "② 核心系统与进阶玩法",
                subtitle = "模型分工 · 世界设定集 · MCP · 酒馆桌面",
            ) {
                DocBullet(
                    "模型分工架构",
                    "主模型负责深度对话，轻量快模型处理小活（标题、摘要、整理），视觉模型负责看图，压缩模型精简历史。" +
                        "四类各司其职：便宜又快的地方不必动旗舰模型，既省额度也更跟手。",
                )
                DocBullet(
                    "知识与世界设定集",
                    "世界设定集支持把整本设定深度注入对话，按关键词触发，不必每次手动贴设定。" +
                        "编辑页自带实时测试沙盒：敲一句话，立刻看到哪几条设定会被命中。",
                )
                DocBullet(
                    "扩展协议（MCP）",
                    "在「设置 → MCP 服务协议」接入外部 MCP 服务器，把第三方能力接成助手的手。" +
                        "连上之后，这些工具会自动进入可用列表，用自然语言就能差遣。",
                )
                DocBullet(
                    "酒馆跑团桌面",
                    "一张纯自由的桌面：多位真人玩家与多个 AI 角色同席发言，可按座位私下密谈。" +
                        "只有座位、说话、密谈与存档，没有胜负判定，也没有技能表。",
                )
            }

            // ================= ③ 系统特权与安全沙盒 =================
            NephFoldCard(
                title = "③ 系统特权与安全沙盒",
                subtitle = "通道怎么选 · 无线 ADB 配对 · 数据留在本机",
            ) {
                DocBullet(
                    "特权通道体系",
                    "Root 特权通道：设备已 root 时可用，能完成深度系统操作；" +
                        "ADB 通道：无需 root，以 shell 身份执行系统命令；" +
                        "标准安全沙盒：默认状态，只用应用自身权限。哪几档可用由你决定，关掉的通道永不使用。",
                )
                DocBullet(
                    "优雅的无线 ADB 配对",
                    "在系统「开发者选项 → 无线调试 → 使用配对码配对设备」点开，随后直接下拉通知栏，" +
                        "在 Nephari 的通知里填入 6 位配对码即可 —— 不用数据线，也不用电脑。",
                )
                DocNote("部分系统的通知样式会挡住输入框，此时长按复制那 6 位码，点通知上的「从剪贴板配对」同样能一次成功。")
                DocBullet(
                    "本地数据隐私",
                    "模型密钥、会话、记忆与知识 100% 存放在本机，不上传任何服务器；" +
                        "需要带走或备份时，也由你自己导出。",
                )
            }

            // ================= ④ 外观与质感 =================
            NephFoldCard(
                title = "④ 外观与质感个性化",
                subtitle = "四套签名主题 · 毛玻璃 · 圆角",
            ) {
                DocH("出厂内置四大签名主题")
                DocBullet("纯白极客", "常亮冷白微蓝，配微透柔光玻璃与极细描边，干净利落。")
                DocBullet("星夜紫罗兰", "常暗深邃的紫墨底色，蓝紫微光在夜里最舒服。")
                DocBullet("深空石墨", "常暗 OLED 纯黑底配极客青，极简又省电。")
                DocBullet("温暖纸质", "常亮暖木米白配茶褐，长读世界设定集不刺眼。")
                DocNote("入口：「设置 → 界面主题与外观 → 内置签名方案」，点一下整套载入（明暗、背景、玻璃、圆角一起设好）。")
                DocH("毛玻璃与圆角")
                DocP(
                    "同一页可调玻璃的厚度与色调浓度，也能选全局的圆角风格。" +
                        "气泡、输入框与卡片共用一套形状，一处定样、全 App 一致，改动实时生效。",
                )
            }

            // ================= ⑤ 常见问题与数据迁移 =================
            NephFoldCard(
                title = "⑤ 常见问题与数据迁移",
                subtitle = "接口连不上 · 备份与换机",
            ) {
                DocQA(
                    "Q：API 连接失败怎么办？",
                    "A：按顺序核对四件事 —— 地址是否写全（多数服务商的接口以 /v1 结尾）、" +
                        "密钥是否过期或额度用尽、手机网络能否直连该域名（部分服务商需要代理）、" +
                        "模型名是否与「拉取模型」得到的列表一致。" +
                        "仍然失败时，去「设置 → 系统诊断与崩溃日志」查看最近一次请求的错误原文，比猜快得多。",
                )
                HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space1))
                DocQA(
                    "Q：怎么备份、怎么换机？",
                    "A：「设置 → 数据备份与还原」可导出全量数据（设置、助手人格、记忆、世界设定集、会话记录）。" +
                        "新机装好 App 后在同一页导入还原，配置、密钥与会话一并回来。",
                )
            }

            Spacer(Modifier.height(Neph.spacing.space4))
        }
    }
}
