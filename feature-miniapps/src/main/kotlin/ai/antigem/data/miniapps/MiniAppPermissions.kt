package ai.antigem.data.miniapps

import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The mini app permission system (a small Android): an app can only ask for what its manifest declares, the user
 * grants or denies each one, and every native module checks here before doing anything.
 *
 * A grant is tied to the exact declaration it was given for: if the manifest later widens it (more hosts, more
 * folders), the permission goes back to "prompt".
 */
object MiniAppPermissions {
    enum class State(val js: String) { GRANTED("granted"), DENIED("denied"), PROMPT("prompt"), UNDECLARED("undeclared") }

    /** AntiGem's own local servers: never reachable from a mini app, even with the localhost permission. */
    val BLOCKED_PORTS: Set<Int> get() = setOf(
        ai.antigem.data.preferences.AppBuildConfig.bridgePort, ai.antigem.data.preferences.AppBuildConfig.hubPort, ai.antigem.data.preferences.AppBuildConfig.browserMcpPort, ai.antigem.data.preferences.AppBuildConfig.browserMcpPort + 100,
        // the Ubuntu chroot's bridge and hub
        ai.antigem.data.preferences.AppBuildConfig.bridgePort + AuthPreferences.CHROOT_PORT_OFFSET, ai.antigem.data.preferences.AppBuildConfig.hubPort + AuthPreferences.CHROOT_PORT_OFFSET,
    )

    private fun prefs(context: Context) = context.getSharedPreferences("mini_app_permissions", Context.MODE_PRIVATE)
    private fun stored(context: Context, app: MiniApp): JSONObject =
        runCatching { JSONObject(prefs(context).getString(app.id, "{}") ?: "{}") }.getOrDefault(JSONObject())

    fun state(context: Context, app: MiniApp, name: String): State {
        // "storage" on its own: all storage entries together (any prompt → prompt, all granted → granted)
        if (name == "storage" && name !in app.permissions) {
            val parts = app.permissions.keys.filter { it.startsWith("storage:") }.map { state(context, app, it) }
            return when {
                parts.isEmpty() -> if (pickedFolders(context, app).isNotEmpty()) State.GRANTED else State.UNDECLARED
                State.PROMPT in parts -> State.PROMPT
                // only when every folder is allowed: with some denied the app can't count on "storage" (it can ask per folder)
                parts.all { it == State.GRANTED } -> State.GRANTED
                else -> State.DENIED
            }
        }
        val spec = app.permissions[name] ?: return State.UNDECLARED
        val entry = stored(context, app).optJSONObject(name) ?: return State.PROMPT
        val f = entry.optString("f")
        if (f != spec.toString()) {
            // the manifest changed: the choice still holds if the permission now asks for the same or less
            val then = runCatching { JSONObject(f) }.getOrNull() ?: return State.PROMPT
            if (!covers(name, then, spec)) return State.PROMPT
        }
        return if (entry.optString("s") == "granted") State.GRANTED else State.DENIED
    }

    /**
     * Does a choice made for the spec [then] cover the spec [now]? Narrowing (fewer hosts, ports or access) and
     * reordering keep it; anything wider asks the user again.
     */
    private fun covers(name: String, then: JSONObject, now: JSONObject): Boolean {
        fun strs(o: JSONObject, k: String): Set<String>? = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it).trim().lowercase() }.toSet() }
        fun ints(o: JSONObject, k: String): Set<Int>? = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() }
        // a ⊆ b for "read" | "write" | "readwrite"
        fun accessWithin(a: String, b: String) = a == b || b == "readwrite"
        return when {
            name == "network" -> {
                val was = strs(then, "hosts"); val isNow = strs(now, "hosts")
                when {
                    was == null || "*" in was -> true // any host was allowed
                    isNow == null || "*" in isNow -> false
                    else -> isNow.all { h -> h in was || was.any { p -> p.startsWith("*.") && h.endsWith(p.substring(1)) } }
                }
            }
            name == "localhost" -> {
                val was = ints(then, "ports"); val isNow = ints(now, "ports")
                was == null || (isNow != null && was.containsAll(isNow))
            }
            // a whole server covers its read-only part
            name.startsWith("mcp:") && '/' !in name -> !then.optBoolean("readOnly") || now.optBoolean("readOnly")
            name.startsWith("storage:") -> then.optString("path") == now.optString("path") && then.optBoolean("full") == now.optBoolean("full") &&
                accessWithin(MiniApps.normalizeAccess(now.optString("access")), MiniApps.normalizeAccess(then.optString("access")))
            else -> canonical(then) == canonical(now)
        }
    }

    /** JSON with sorted keys and sorted arrays: two specs that only differ in order compare equal. */
    private fun canonical(v: Any?): String = when (v) {
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(v.opt(it)) }
        is org.json.JSONArray -> (0 until v.length()).map { canonical(v.opt(it)) }.sorted().joinToString(",", "[", "]")
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    fun isGranted(context: Context, app: MiniApp, name: String) = state(context, app, name) == State.GRANTED

    fun set(context: Context, app: MiniApp, name: String, granted: Boolean) {
        val spec = app.permissions[name] ?: return
        val all = stored(context, app)
        all.put(name, JSONObject().put("s", if (granted) "granted" else "denied").put("f", spec.toString()))
        prefs(context).edit().putString(app.id, all.toString()).apply()
    }

    fun reset(context: Context, app: MiniApp) {
        prefs(context).edit().remove(app.id).apply()
        MiniAppMcpAccess.reset(context, app.id)
        grantPrefs(context).edit().remove(app.id).apply()
        removePickedFolder(context, app, null)
    }

    fun all(context: Context, app: MiniApp): Map<String, State> = app.permissions.keys.associateWith { state(context, app, it) }

    fun pending(context: Context, app: MiniApp): List<String> = app.permissions.keys.filter { state(context, app, it) == State.PROMPT }

    /** Required permissions not granted yet: the app must not run until they are. */
    fun missingRequired(context: Context, app: MiniApp): List<String> = app.required.filter { state(context, app, it) != State.GRANTED }

    /** The phrase the user types to give an app broad file access. */
    const val DANGER_PHRASE = "iknowiamstupid"

    /**
     * Needs the typed confirmation: all files, or a folder that is (or contains) the home folder or the root of shared
     * storage, e.g. "~/" or "/sdcard". Granting those exposes everything below them.
     */
    fun needsTypedConfirm(context: Context, app: MiniApp, name: String): Boolean {
        if (name == "storage:all") return true
        // tools that run commands, drive the phone or read the browser
        if (name.startsWith("mcp:")) return MiniAppMcpAccess.isSensitive(name.removePrefix("mcp:").substringBefore('/'))
        val path = app.permissions[name]?.optString("path")?.takeIf { name.startsWith("storage:") } ?: return false
        val f = runCatching { toFile(context, app, path) }.getOrNull() ?: return true
        // a hidden folder in home (keys, logins): the typed confirmation, except for the official apps
        if (isHomeDotPath(context, f) && !MiniAppStore.isOfficial(app)) return true
        return isBroadFolder(context, f)
    }

    fun isBroadFolder(context: Context, f: File): Boolean {
        val home = MiniApps.home(context).canonicalFile
        return listOf(home, sharedRoot).any { root -> f.path == root.path || within(root, f) } || f.path == "/storage" || f.path == "/"
    }

    fun require(context: Context, app: MiniApp, name: String) {
        if (!isGranted(context, app, name)) throw MiniAppError("NotAllowedError", "权限「$name」的状态是 ${state(context, app, name).js}")
    }

    // ---------- descriptions for the prompts and App info ----------

    class Info(val title: String, val detail: String, val dangerous: Boolean)

    fun describe(app: MiniApp, name: String): Info {
        val spec = app.permissions[name] ?: JSONObject()
        return when {
            name == "network" -> {
                // no list: any host; an empty list: none (the same rule as checkNetwork)
                val hosts = spec.optJSONArray("hosts")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                when {
                    hosts == null || "*" in hosts -> Info("网络", "连接任意网站或服务器", true)
                    hosts.isEmpty() -> Info("网络", "不连接任何网站（应用的网站列表为空）", false)
                    else -> Info("网络", "仅限：" + hosts.joinToString(", "), false)
                }
            }
            name == "localhost" -> {
                val ports = spec.optJSONArray("ports")?.let { a -> (0 until a.length()).map { a.optInt(it) } }
                Info("本地服务器", when {
                    ports == null -> "连接这台手机上运行的服务（localhost）"
                    ports.isEmpty() -> "不连接本地服务（应用的端口列表为空）"
                    else -> "localhost 端口：" + ports.joinToString(", ")
                }, false)
            }
            name == "storage:all" -> Info("所有文件", "${accessText(spec.optString("access"))}：共享存储和主目录中的全部内容", true)
            name.startsWith("storage:") -> {
                val path = spec.optString("path")
                // a hidden folder in home (~/.gemini, ~/.ssh…): always flagged, even read only
                val hidden = path.trim().let { it.startsWith("~/.") || it.contains("/home/.") }
                if (hidden) Info("隐藏文件夹 $path", accessText(spec.optString("access")) + "（其中可能有登录信息或密钥）", true)
                else Info("文件夹 $path", accessText(spec.optString("access")), spec.optString("access") != "read")
            }
            name == "notifications" -> Info("通知", "显示通知和提醒", false)
            name == "background" -> Info("后台运行", "关闭后也能执行任务，每天最多 ${MiniAppScheduler.MAX_RUNS_PER_DAY} 次", false)
            name == "clipboard" -> Info("剪贴板", "读取你复制的内容", false)
            name == "camera" -> Info("相机", "拍照和录像", true)
            name == "microphone" -> Info("麦克风", "录制音频", true)
            name.startsWith("mcp:") -> {
                val server = name.removePrefix("mcp:").substringBefore('/')
                val tool = name.substringAfter('/', "")
                val sensitive = MiniAppMcpAccess.isSensitive(server)
                when {
                    tool.isNotEmpty() -> Info("$server：$tool", if (sensitive) "使用 $tool 工具（可在你的手机上操作）" else "使用 $tool 工具", sensitive)
                    spec.optBoolean("readOnly") -> Info("AntiGem 工具：$server", "仅限它的只读工具", sensitive)
                    else -> Info("AntiGem 工具：$server", if (sensitive) "$server 的全部工具：可以控制你手机的部分功能" else "$server 的全部工具", sensitive)
                }
            }
            else -> Info(name, "", false)
        }
    }

    fun accessText(access: String?) = when (MiniApps.normalizeAccess(access)) { "write" -> "可写（不可读）"; "readwrite" -> "可读可改"; else -> "只读" }

    // ---------- network ----------

    fun isLoopbackHost(host: String): Boolean {
        val h = host.trim('[', ']').lowercase()
        return h == "localhost" || h.endsWith(".localhost") || h == "::1" || h == "0.0.0.0" || h.startsWith("127.")
    }

    /** Null when the app may connect to host:port, else why not. */
    fun checkNetwork(context: Context, app: MiniApp, host: String, port: Int): String? {
        if (isLoopbackHost(host)) return checkLoopback(context, app, port)
        if (!isGranted(context, app, "network")) return "the app has no \"network\" permission"
        // no "hosts" list: any host; a list (even an empty one): only those
        val hosts = app.permissions["network"]?.optJSONArray("hosts")?.let { a -> (0 until a.length()).map { a.optString(it).lowercase().trim() } } ?: return null
        if ("*" in hosts) return null
        if (hosts.isEmpty()) return "the manifest's network hosts list is empty"
        val h = host.lowercase()
        val ok = hosts.any { p -> if (p.startsWith("*.")) h.endsWith(p.substring(1)) else h == p }
        return if (ok) null else "$host is not in the manifest's network hosts"
    }

    fun checkLoopback(context: Context, app: MiniApp, port: Int): String? {
        if (!isGranted(context, app, "localhost")) return "the app has no \"localhost\" permission"
        if (port in BLOCKED_PORTS) return "port $port belongs to AntiGem"
        // no "ports" list: any port (but AntiGem's own); a list (even an empty one): only those
        val ports = app.permissions["localhost"]?.optJSONArray("ports")?.let { a -> (0 until a.length()).map { a.optInt(it) } } ?: return null
        return if (port in ports) null else if (ports.isEmpty()) "the manifest's localhost ports list is empty" else "localhost port $port is not in the manifest"
    }

    // ---------- storage ----------

    private val sharedRoot: File by lazy { runCatching { File("/storage/emulated/0").canonicalFile }.getOrDefault(File("/storage/emulated/0")) }

    private fun within(f: File, root: File) = f.path == root.path || f.path.startsWith(root.path + File.separator)

    /** What a file operation needs from the folder it touches. META (exists / stat) is fine with either. */
    enum class Need { READ, WRITE, META }

    private fun allows(access: String, need: Need) = when (need) {
        Need.READ -> access == "read" || access == "readwrite"
        Need.WRITE -> access == "write" || access == "readwrite"
        Need.META -> true
    }

    /** A path from JS as a real file: "data/…" (own folder), "~/…" (home), "/sdcard/…" or another absolute path. Symlinks resolved. */
    fun toFile(context: Context, app: MiniApp, raw: String): File {
        val p = raw.trim()
        val f = when {
            p == "data" || p.startsWith("data/") -> File(MiniApps.filesDir(context, app.id), p.removePrefix("data").trimStart('/'))
            // app:<id>/…: the data/ folder of an app with the same shared_id (checked in resolve, like any other path)
            p.startsWith("app:") -> {
                val id = p.removePrefix("app:").substringBefore('/')
                if (!APP_ID.matches(id)) throw MiniAppError("TypeError", "app:<id>/… 需要应用 id（收到「$id」）")
                val rest = p.removePrefix("app:$id").trimStart('/')
                if (id == app.id) File(MiniApps.filesDir(context, app.id), rest) else File(File(MiniApps.dataDir(context, id), "files"), rest)
            }
            p == "~" || p.startsWith("~/") -> File(MiniApps.home(context), p.removePrefix("~").trimStart('/'))
            p.startsWith("/") -> File(p)
            else -> throw MiniAppError("TypeError", "路径要以 data/（小程序自己的文件夹）、app:<id>/（与其共享数据的小程序）、~/ 或 / 开头")
        }
        // canonical: "..", and every symlink on the way, resolved to where the path really points
        return f.canonicalFile
    }

    /** In a hidden folder directly in home (~/.gemini, ~/.ssh…), or that folder itself. */
    fun isHomeDotPath(context: Context, f: File): Boolean {
        val home = MiniApps.home(context).canonicalFile
        if (!within(f, home) || f.path == home.path) return false
        return f.path.removePrefix(home.path + File.separator).substringBefore(File.separator).startsWith(".")
    }

    /**
     * Never reachable, whatever was granted: AntiGem's own folder ~/.antigem (every app's data, the browser profile,
     * uploads), every app's code, and anything outside home and shared storage. The other dot folders in home (keys,
     * logins) too, unless [allowDot]: [resolve] lets those through only for a manifest folder declared inside them.
     */
    fun isProtected(context: Context, f: File, allowDot: Boolean = false): Boolean {
        val home = MiniApps.home(context).canonicalFile
        if (within(f, MiniApps.dataRoot(context).canonicalFile)) return true
        if (within(f, File(home, ".antigem").canonicalFile)) return true
        if (within(f, MiniApps.appsDir(context).canonicalFile)) return true
        if (!allowDot && isHomeDotPath(context, f)) return true
        return !within(f, home) && !within(f, sharedRoot)
    }

    /** A folder declared in the manifest (not "all files", not picked) that lies in a hidden home folder: it may open that part of it. */
    private fun opensHidden(context: Context, g: Grant) = g.source == "manifest" && g.name != "storage:all" && isHomeDotPath(context, g.root)

    class Grant(val root: File, val access: String, val source: String, val name: String)

    /** Every folder the app may use outside its own: granted manifest folders, all files, and folders the user picked. */
    fun grants(context: Context, app: MiniApp): List<Grant> {
        val out = ArrayList<Grant>()
        for ((name, spec) in app.permissions) {
            if (!name.startsWith("storage:") || state(context, app, name) != State.GRANTED) continue
            val access = MiniApps.normalizeAccess(spec.optString("access"))
            if (name == "storage:all") {
                out += Grant(MiniApps.home(context).canonicalFile, access, "manifest", name)
                out += Grant(sharedRoot, access, "manifest", name)
            } else runCatching { toFile(context, app, spec.optString("path")) }.getOrNull()?.let { out += Grant(it, access, "manifest", name) }
        }
        pickedFolders(context, app).forEach { out += Grant(File(it.optString("path")), it.optString("access"), "picked", "picked:" + it.optString("path")) }
        return out
    }

    // ---------- one-file grants (a file another app shared with this one, like a content URI grant) ----------

    private fun grantPrefs(context: Context) = context.getSharedPreferences("mini_app_file_grants", Context.MODE_PRIVATE)

    /** [app] may read exactly [f] for a day (the user sent it there). */
    fun grantFile(context: Context, app: MiniApp, f: File) {
        val now = System.currentTimeMillis()
        val a = runCatching { JSONArray(grantPrefs(context).getString(app.id, "[]")) }.getOrDefault(JSONArray())
        val out = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optLong("until") > now && it.optString("path") != f.path }?.let { out.put(it) }
        out.put(JSONObject().put("path", f.path).put("until", now + 86_400_000L))
        grantPrefs(context).edit().putString(app.id, out.toString()).apply()
    }

    private fun hasFileGrant(context: Context, app: MiniApp, f: File): Boolean {
        val a = runCatching { JSONArray(grantPrefs(context).getString(app.id, "[]")) }.getOrDefault(JSONArray())
        val now = System.currentTimeMillis()
        return (0 until a.length()).any { a.optJSONObject(it)?.let { g -> g.optString("path") == f.path && g.optLong("until") > now } == true }
    }

    /** Checks a file access; returns the real file (symlinks resolved) or throws NotAllowedError. */
    fun resolve(context: Context, app: MiniApp, raw: String, need: Need): File {
        val f = toFile(context, app, raw)
        val own = MiniApps.filesDir(context, app.id).canonicalFile
        if (within(f, own)) return f
        // the data/ folder of an app in the same shared group: like its own (same developer, same trust)
        if (sharedOwner(context, app, f) != null) return f
        if (need != Need.WRITE && hasFileGrant(context, app, f)) return f
        if (isProtected(context, f, allowDot = true)) throw MiniAppError("NotAllowedError", "$raw 是受保护的路径")
        // a hidden home folder: only a manifest folder declared inside it counts (not "all files", not a picked folder)
        val hidden = isHomeDotPath(context, f)
        if (hidden && app.permissions.none { (name, spec) ->
                name.startsWith("storage:") && name != "storage:all" &&
                    runCatching { toFile(context, app, spec.optString("path")) }.getOrNull()?.let { within(f, it) && isHomeDotPath(context, it) } == true
            }) throw MiniAppError("NotAllowedError", "$raw 受保护（在 manifest.json 的 storage folders 里声明这个隐藏文件夹）")
        val inside = grants(context, app).filter { within(f, it.root) && (!hidden || opensHidden(context, it)) }
        if (inside.any { allows(it.access, need) }) return f
        throw MiniAppError("NotAllowedError", when {
            inside.isNotEmpty() -> "$raw：这个小程序在那里只能${if (need == Need.WRITE) "读" else "写"}"
            app.permissions.keys.none { it.startsWith("storage:") } && app.storagePick == null -> "读写 $raw 需要 manifest.json 里的「storage」文件夹"
            else -> "$raw 不在你允许这个小程序访问的文件夹里"
        })
    }

    private val APP_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")

    /** What both [a] and [b] allow ("read" | "write" | "readwrite"), or null when they have nothing in common. */
    private fun intersectAccess(a: String, b: String): String? = when {
        a == b -> a
        a == "readwrite" -> b
        b == "readwrite" -> a
        else -> null
    }

    /** The other app is still really there with this shared_id (the app list can be older than the disk). */
    private fun stillShares(context: Context, other: MiniApp): Boolean =
        if (other.signed) MiniAppInstaller.record(context, other.id) != null
        else runCatching {
            val m = JSONObject(File(other.folder, "manifest.json").readText())
            m.optString("id") == other.id && m.optString("shared_id").trim() == other.sharedId
        }.getOrDefault(false)

    /** The app of [app]'s shared group whose data/ folder holds [f] (canonical), or null. */
    fun sharedOwner(context: Context, app: MiniApp, f: File): MiniApp? {
        if (app.sharedId == null) return null
        val root = MiniApps.dataRoot(context).canonicalFile
        if (!within(f, root) || f.path == root.path) return null
        val parts = f.path.removePrefix(root.path + File.separator).split(File.separator)
        if (parts.size < 2 || parts[1] != "files") return null
        val other = MiniApps.find(context, parts[0]) ?: return null
        if (!MiniApps.sharesData(app, other) || !stillShares(context, other)) return null
        return other.takeIf { within(f, File(MiniApps.dataDir(context, other.id), "files").canonicalFile) }
    }

    /** Roots that may never be deleted or moved as a whole. */
    fun isRoot(context: Context, app: MiniApp, f: File): Boolean {
        if (sharedOwner(context, app, f)?.let { f.path == File(MiniApps.dataDir(context, it.id), "files").canonicalPath } == true) return true
        if (f.path == MiniApps.filesDir(context, app.id).canonicalPath || f.path == sharedRoot.path || f.path == MiniApps.home(context).canonicalPath) return true
        return grants(context, app).any { it.root.path == f.path }
    }

    // ---------- folders the user picked at runtime (AntiGem.fs.pickFolder) ----------

    private fun pickPrefs(context: Context) = context.getSharedPreferences("mini_app_picked_folders", Context.MODE_PRIVATE)

    /** [{path, access, at}], absolute real paths. The access is the manifest's "pick" access at the time. */
    fun pickedFolders(context: Context, app: MiniApp): List<JSONObject> {
        val a = runCatching { JSONArray(pickPrefs(context).getString(app.id, "[]")) }.getOrDefault(JSONArray())
        val pick = app.storagePick ?: return emptyList() // the manifest no longer allows picking: none count
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull {
            // the access the folder was picked with, and never more than the manifest allows now: an update that
            // changes "pick" from read to write doesn't make folders picked for reading writable
            val access = intersectAccess(it.optString("access"), pick) ?: return@mapNotNull null
            JSONObject(it.toString()).put("access", access)
        }
    }

    fun addPickedFolder(context: Context, app: MiniApp, folder: File) {
        val a = runCatching { JSONArray(pickPrefs(context).getString(app.id, "[]")) }.getOrDefault(JSONArray())
        val out = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("path") != folder.path }?.let { out.put(it) }
        out.put(JSONObject().put("path", folder.path).put("access", app.storagePick ?: "read").put("at", System.currentTimeMillis()))
        pickPrefs(context).edit().putString(app.id, out.toString()).apply()
    }

    fun removePickedFolder(context: Context, app: MiniApp, path: String?) {
        if (path == null) { pickPrefs(context).edit().remove(app.id).apply(); return }
        val a = runCatching { JSONArray(pickPrefs(context).getString(app.id, "[]")) }.getOrDefault(JSONArray())
        val out = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("path") != path }?.let { out.put(it) }
        pickPrefs(context).edit().putString(app.id, out.toString()).apply()
    }

    /** Is [f] a symbolic link itself (not where it points)? */
    fun isSymlink(f: File): Boolean = runCatching { android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.path).st_mode) }.getOrDefault(false)
}
