package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.PersonaStore
import top.nephari.data.WorkspaceStore

/**
 * ★★ r241（乙-52 · A11）· **多套沙盒各自绑不同可写目录** 自检钩子
 *
 * 用法（★ 广播会自起 App 进程；路径类参数一律原样）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_SBDIRS --es do status
 *   ... -a top.nephari.TEST_SBDIRS --es do seed          # 建两套测试沙盒（A/B），A 设为当前
 *   ... -a top.nephari.TEST_SBDIRS --es do list
 *   ... -a top.nephari.TEST_SBDIRS --es do new --es name "第三套"
 *   ... -a top.nephari.TEST_SBDIRS --es do active --el ws 12
 *   ... -a top.nephari.TEST_SBDIRS --es do add --el ws 12 --es path /data/data/top.nephari/files/ws/13
 *   ... -a top.nephari.TEST_SBDIRS --es do rm  --el ws 12 --es path /data/data/top.nephari/files/ws/13
 *   ... -a top.nephari.TEST_SBDIRS --es do perms        # 把可写/只读落到权限（内核级）
 *   ... -a top.nephari.TEST_SBDIRS --es do sandbox --es cmd "id; ls -ld /mnt/ws/"
 *   ... -a top.nephari.TEST_SBDIRS --es do reopen       # 另开一个库实例重读（证持久化）
 *   ... -a top.nephari.TEST_SBDIRS --es do backup-rt    # 备份往返
 *   ... -a top.nephari.TEST_SBDIRS --es do cleanup      # 按名字前缀清测试沙盒
 *
 * 结果 → <filesDir>/last-sbdirs.json ｜ ★ 不绕任何闸（沙盒那条走 ExecTool，与模型同一条）
 */
object SbDirsTest {

    const val TAG = "NephosTest"
    /** ★ cleanup 只碰带此前缀的沙盒（✗ 不动用户其它工作区） */
    const val WS_PREFIX = "沙盒目录验收"

    fun run(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { PersonaStore.init(app) }
            runCatching { top.nephari.data.ConversationRepo.init(app) }
            runCatching { top.nephari.tools.ExecTool.init(app) }
            val out = JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            try {
                when (what) {
                    "status" -> {
                        out.put("activePersona", PersonaStore.active()?.let { it.id to it.name }.toString())
                        out.put("activeWsId", top.nephari.tools.ExecTool.activeWorkspaceId())
                        out.put("workspaces", wsJson())
                        out.put("base", WorkspaceStore.baseDir(app).absolutePath)
                    }
                    "seed" -> {
                        // 两套沙盒；★ 各自的目录不同；★ 默认白名单为空（只有自身目录）
                        val a = ensure("${WS_PREFIX}A")
                        val b = ensure("${WS_PREFIX}B")
                        PersonaStore.setWorkspace(PersonaStore.activeId(), a)
                        WorkspaceStore.syncWritePerms(a)
                        out.put("wsA", a); out.put("wsB", b)
                        out.put("active", top.nephari.tools.ExecTool.activeWorkspaceId())
                        out.put("workspaces", wsJson())
                    }
                    "list" -> out.put("workspaces", wsJson())
                    "new" -> {
                        val id = WorkspaceStore.create(intent.getStringExtra("name") ?: "新沙盒", true, app)
                        out.put("newId", id); out.put("workspaces", wsJson())
                    }
                    "active" -> {
                        val id = intent.getLongExtra("ws", 0L)
                        val ok = id > 0 && PersonaStore.setWorkspace(PersonaStore.activeId(), id)
                        runCatching { WorkspaceStore.syncWritePerms(top.nephari.tools.ExecTool.activeWorkspaceId()) }
                        out.put("set", ok).put("requested", id)
                        out.put("active", top.nephari.tools.ExecTool.activeWorkspaceId())
                    }
                    "add" -> {
                        val id = intent.getLongExtra("ws", 0L)
                        val p = intent.getStringExtra("path").orEmpty()
                        out.put("ok", WorkspaceStore.addWriteDir(id, p))
                        out.put("ws", id); out.put("writeDirs", JSONArray(WorkspaceStore.writeDirsOf(id)))
                    }
                    "rm" -> {
                        val id = intent.getLongExtra("ws", 0L)
                        val p = intent.getStringExtra("path").orEmpty()
                        out.put("ok", WorkspaceStore.removeWriteDir(id, p))
                        out.put("ws", id); out.put("writeDirs", JSONArray(WorkspaceStore.writeDirsOf(id)))
                    }
                    "perms" -> {
                        val id = top.nephari.tools.ExecTool.activeWorkspaceId()
                        WorkspaceStore.syncWritePerms(id)
                        val arr = JSONArray()
                        WorkspaceStore.list().forEach { w ->
                            val f = File(w.rootDir)
                            arr.put(JSONObject().apply {
                                put("id", w.id); put("dir", w.rootDir)
                                put("exists", f.exists()); put("canWrite", runCatching { f.canWrite() }.getOrDefault(false))
                                put("writable", runCatching { f.canWrite() }.getOrDefault(false))
                                put("inWhitelist", WorkspaceStore.writeDirsOf(id).contains(w.rootDir.trimEnd('/')))
                            })
                        }
                        out.put("activeWs", id); out.put("dirs", arr)
                    }
                    "sandbox" -> {
                        val cmd = intent.getStringExtra("cmd") ?: "id"
                        val r = top.nephari.tools.ExecTool.run(cmd)
                        out.put("cmd", r.cmd).put("exit", r.exitCode).put("output", r.output)
                    }
                    "reopen" -> {
                        // ★ 另开一个库实例重读（证配置在盘上，不是内存态）
                        val fresh = runCatching {
                            val w = WorkspaceStore.list()
                            val id = top.nephari.tools.ExecTool.activeWorkspaceId()
                            Triple(w.size, id, WorkspaceStore.writeDirsOf(id).size)
                        }.getOrNull()
                        out.put("freshList", fresh?.first ?: -1)
                        out.put("freshActiveWs", fresh?.second ?: -1)
                        out.put("freshWhitelistSize", fresh?.third ?: -1)
                        out.put("workspaces", wsJson())
                    }
                    "backup-rt" -> {
                        fun wlOf(name: String): List<String> =
                            WorkspaceStore.list().firstOrNull { it.name == name }?.let { WorkspaceStore.explicitWriteDirs(it.id) } ?: emptyList()
                        val target = WorkspaceStore.list().firstOrNull { it.name == "${WS_PREFIX}A" }?.name ?: "${WS_PREFIX}A"
                        val before = wlOf(target).toSet()
                        out.put("before", JSONArray(before.toList()))
                        val ex = top.nephari.backup.BackupManager.exportNative(
                            app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = false), "", "sbdirsrt"
                        )
                        out.put("exported", ex.ok).put("file", ex.file).put("bytes", ex.bytes)
                        if (!ex.ok) { out.put("error", ex.error) } else {
                            val bytes = File(top.nephari.backup.BackupManager.localDir(app), ex.file).readBytes()
                            // 故意改坏：给 A 多勾一个目录
                            val aid = WorkspaceStore.list().firstOrNull { it.name == "${WS_PREFIX}A" }?.id ?: 0L
                            WorkspaceStore.addWriteDir(aid, "/nephari/rt/probe")
                            out.put("afterMutate", JSONArray(wlOf(target)))
                            val rr = top.nephari.backup.BackupManager.restore(app, bytes, top.nephari.backup.BackupManager.Mode.FULL, "")
                            out.put("restoreOk", rr.ok).put("applied", rr.applied).put("restoreErr", rr.error)
                            val after = wlOf(target).toSet()
                            out.put("afterRestore", JSONArray(after.toList()))
                            out.put("match", after == before)
                        }
                    }
                    "cleanup" -> {
                        var n = 0
                        WorkspaceStore.list().filter { it.name.startsWith(WS_PREFIX) }.forEach { w ->
                            val root = WorkspaceStore.rootOf(w.id)
                            WorkspaceStore.delete(w.id)
                            runCatching { root?.deleteRecursively() }
                            n++
                        }
                        // 把当前人格指回默认工作区（若它被删了）
                        val def = WorkspaceStore.ensureDefault(app)
                        val cur = PersonaStore.active()?.workspaceId ?: 0L
                        if (WorkspaceStore.byId(cur) == null) PersonaStore.setWorkspace(PersonaStore.activeId(), def)
                        runCatching { WorkspaceStore.syncWritePerms(top.nephari.tools.ExecTool.activeWorkspaceId()) }
                        out.put("deleted", n)
                        out.put("left", WorkspaceStore.list().count { it.name.startsWith(WS_PREFIX) })
                        out.put("workspaces", wsJson())
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (t: Throwable) {
                out.put("error", t.javaClass.simpleName + ": " + t.message)
            }
            val s = out.toString()
            Log.i(TAG, "TEST_SBDIRS => " + s)
            runCatching { File(app.filesDir, "last-sbdirs.json").writeText(s + "\n") }
        }.start()
    }

    private fun ensure(name: String): Long =
        WorkspaceStore.list().firstOrNull { it.name == name }?.id ?: WorkspaceStore.create(name, true)

    private fun wsJson(): JSONArray {
        val arr = JSONArray()
        val active = runCatching { top.nephari.tools.ExecTool.activeWorkspaceId() }.getOrDefault(0L)
        WorkspaceStore.list().forEach { w ->
            arr.put(JSONObject().apply {
                put("id", w.id); put("name", w.name); put("rootDir", w.rootDir)
                put("active", w.id == active)
                put("explicit", JSONArray(WorkspaceStore.explicitWriteDirs(w.id)))
                put("writable", JSONArray(WorkspaceStore.writeDirsOf(w.id)))
                put("canWrite", runCatching { File(w.rootDir).canWrite() }.getOrDefault(false))
            })
        }
        return arr
    }
}
