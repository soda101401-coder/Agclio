package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import android.util.Base64
import kotlinx.serialization.json.*

/** Observed, read-only native record. ALIVE is not proof of foreground activity. */
data class AgyNativeChild(
    val sessionId: String,
    val launchToolId: String,
    val launchTool: String,
    val role: String,
    val typeName: String,
    val prompt: String,
    val nativeState: String?,
)

data class AgyNativeChildSnapshot(
    val children: List<AgyNativeChild>,
    val unverifiedCount: Int,
    val history: List<JsonObject>? = null,
    val historyTruncated: Boolean = false,
    val skippedHistoryRecords: Int = 0,
)

private val nativeIdPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.obj(key: String) = get(key) as? JsonObject

/**
 * Compatibility reader for the detached child format observed in AGY 1.5.
 * A child belongs to the root only when its root-owned record and its own
 * launching inbox message agree. A tool's output/title alone is not ownership.
 */
internal fun correlateAgyNativeChild(root: String, child: String, record: JsonObject, inbox: List<JsonObject>): AgyNativeChild? {
    if (!nativeIdPattern.matches(root) || !nativeIdPattern.matches(child) || root == child) return null
    if ("conversationId" in record && record.text("conversationId") != child) return null
    val launches = inbox.mapNotNull { message ->
        if (message.text("sender") != root) return@mapNotNull null
        val tool = message.obj("sourceMetadata")?.obj("tool") ?: return@mapNotNull null
        if ("conversationId" in tool && tool.text("conversationId") != root) return@mapNotNull null
        val call = tool.obj("toolCall") ?: return@mapNotNull null
        val id = call.text("id")?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return@mapNotNull null
        val name = call.text("name") ?: return@mapNotNull null
        if (name !in setOf("invoke_subagent", "swarm")) return@mapNotNull null
        val args = call.text("argumentsJson")?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        if (name == "swarm" && args?.text("action")?.lowercase() != "add") return@mapNotNull null
        Triple(id, name, message.text("content").orEmpty())
    }
    if (launches.map { it.first to it.second }.distinct().size != 1) return null
    val launch = launches.first()
    val descriptor = record.obj("subagentDescriptor")
    return AgyNativeChild(child, launch.first, launch.second,
        descriptor?.text("role").orEmpty(), descriptor?.text("typeName").orEmpty(),
        launch.third, record.text("state"))
}

internal object AgyNativeChildHistory {
    suspend fun inspect(runtime: RuntimeEnvironment, root: String, selected: String? = null): AgyNativeChildSnapshot {
        require(nativeIdPattern.matches(root)) { "无效的 AGY 原生会话 ID" }
        require(selected == null || nativeIdPattern.matches(selected)) { "无效的子会话 ID" }
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        suspend fun run(mode: String, expectedBase: String = ""): List<String> {
            val result = runtime.executeArgv(listOf(sh, "-c", READ, "agy-child-history", runtime.homePath,
                root, selected.orEmpty(), mode, expectedBase), timeoutSeconds = 20)
            check(result.exitCode == 0) { when (result.exitCode) {
                42 -> "多个原生数据目录包含当前会话，无法确认归属。"
                43 -> "未找到当前会话的原生记录。"
                44 -> "原生记录超出安全读取范围，请使用官方终端。"
                else -> "无法安全读取原生子会话记录。"
            } }
            return result.output.lineSequence().filter { it.isNotBlank() }.toList()
        }
        fun decode(encoded: String): String = Base64.decode(encoded, Base64.DEFAULT).toString(Charsets.UTF_8)
        val rows = run("list")
        check(rows.lastOrNull() == "END") { "原生记录读取不完整" }
        val base = rows.firstOrNull()?.removePrefix("BASE:")
        check(base in setOf(".gemini/antigravity-cli/brain", ".gemini/antigravity-acp/brain")) { "无法确认原生数据目录" }
        val records = linkedMapOf<String, JsonObject>()
        val inbox = mutableMapOf<String, MutableList<JsonObject>>()
        for (row in rows.drop(1).dropLast(1)) {
            val fields = row.split(':', limit = 3)
            check(fields.size == 3 && nativeIdPattern.matches(fields[1])) { "无效的原生记录" }
            check(fields[2].length <= 43_692) { "原生记录超出安全读取范围" }
            val value = Json.parseToJsonElement(decode(fields[2])) as? JsonObject ?: error("无效的原生 JSON")
            when (fields[0]) {
                "RECORD" -> {
                    check(fields[1] !in records)
                    records[fields[1]] = value
                }
                "MESSAGE" -> {
                    check(fields[1] in records)
                    inbox.getOrPut(fields[1]) { mutableListOf() }.add(value)
                }
                else -> error("无效的原生记录类型")
            }
        }
        val children = records.mapNotNull { (child, record) -> correlateAgyNativeChild(root, child, record, inbox[child].orEmpty()) }
        if (selected == null) return AgyNativeChildSnapshot(children, records.size - children.size)
        check(children.size == 1 && children.single().sessionId == selected) { "无法确认子会话归属" }
        val log = run("log", checkNotNull(base))
        check(log.firstOrNull() == "BASE:$base") { "原生数据目录已变化" }
        if (log == listOf("BASE:$base", "MISSING")) return AgyNativeChildSnapshot(children, 0)
        check(log.size == 3 && log.last() == "END") { "原生历史读取不完整" }
        val fields = log[1].split(':', limit = 3)
        check(fields.size == 3 && fields[0] == "LOG" && fields[1] in setOf("0", "1"))
        val truncated = fields[1] == "1"
        val raw = decode(fields[2])
        val lines = (if (truncated) raw.substringAfter('\n', "") else raw).lineSequence().filter { it.isNotBlank() }.toList()
        val history = lines.mapNotNull { line ->
            runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
        }
        return AgyNativeChildSnapshot(children, 0, history, truncated, lines.size - history.size)
    }

    /** Reuse the checked root directory; return only projected task identities. */
    suspend fun inspectTasks(runtime: RuntimeEnvironment, root: String): AgyNativeTaskSnapshot {
        require(nativeIdPattern.matches(root))
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        val result = runtime.executeArgv(listOf(sh, "-c", READ, "agy-native-tasks", runtime.homePath,
            root, "", "tasks", ""), timeoutSeconds = 20)
        check(result.exitCode == 0) { "无法安全读取原生任务记录，请使用官方 /tasks。" }
        val rows = result.output.lineSequence().filter { it.isNotBlank() }.toList()
        check(rows.firstOrNull() in setOf("BASE:.gemini/antigravity-cli/brain", "BASE:.gemini/antigravity-acp/brain"))
        if (rows.size == 2 && rows.last() == "MISSING") return AgyNativeTaskSnapshot(emptyList(), false, System.currentTimeMillis())
        check(rows.size == 3 && rows.last() == "END")
        val fields = rows[1].split(':', limit = 3)
        check(fields.size == 3 && fields[0] == "LOG" && fields[1] in setOf("0", "1") && fields[2].length <= 87_384)
        val bytes = Base64.decode(fields[2], Base64.DEFAULT)
        check(bytes.size <= 65_536)
        val truncated = fields[1] == "1"
        val raw = bytes.toString(Charsets.UTF_8)
        val lines = (if (truncated) raw.substringAfter('\n', "") else raw).lineSequence().filter { it.isNotBlank() }.toList()
        val parsed = lines.mapNotNull { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        return AgyNativeTaskSnapshot(projectAgyNativeTasks(root, parsed), truncated || lines.size != parsed.size, System.currentTimeMillis())
    }

    // No model request, no write, no arbitrary path supplied by the transcript.
    // Limit the scan, refuse ambiguous profile roots and symlinked components.
    private val READ = """
set -eu
cd -P "${'$'}1"
root="${'$'}2"
selected="${'$'}3"
mode="${'$'}4"
expected="${'$'}5"
safe_dir() { [ -d "${'$'}1" ] && [ ! -L "${'$'}1" ]; }
safe_file() { [ -f "${'$'}1" ] && [ ! -L "${'$'}1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/${'$'}app"
  safe_dir "${'$'}p" && safe_dir "${'$'}p/brain" && safe_dir "${'$'}p/brain/${'$'}root" || continue
  [ -z "${'$'}base" ] || exit 42
  base="${'$'}p/brain"
done
[ -n "${'$'}base" ] || exit 43
[ -z "${'$'}expected" ] || [ "${'$'}base" = "${'$'}expected" ] || exit 42
printf 'BASE:%s\n' "${'$'}base"
parent="${'$'}base/${'$'}root/.system_generated"
safe_dir "${'$'}parent" || exit 41
if [ "${'mode" = tasks ]; then
  safe_dir "@parent/logs" || exit 41
  file="@parent/logs/transcript_full.jsonl"
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    file="@parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}mode" = tasks ]; then
  safe_dir "${'parent/logs" || exit 41
  file="@parent/logs/transcript_full.jsonl"
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    file="@parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}parent/logs" || exit 41
  file="${'parent/logs/transcript_full.jsonl"
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    file="@parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}parent/logs/transcript_full.jsonl"
  if [ ! -e "${'file" ] && [ ! -L "@file" ]; then
    file="@parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" ] && [ ! -L "${'file" ]; then
    file="@parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" ]; then
    file="${'parent/logs/transcript.jsonl"
  fi
  if [ ! -e "@file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}parent/logs/transcript.jsonl"
  fi
  if [ ! -e "${'file" ] && [ ! -L "@file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" ] && [ ! -L "${'file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "@file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "${'file" || exit 41
  size=@(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" || exit 41
  size=${'(wc -c < "@file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}(wc -c < "${'file")
  truncated=0
  [ "@size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file")
  truncated=0
  [ "${'size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "@truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "${'truncated"
  tail -c 65536 "@file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}truncated"
  tail -c 65536 "${'file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi}file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
if [ ! -e "${'$'}parent/subagents" ] && [ ! -L "${'$'}parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "${'$'}parent/subagents" || exit 41
if [ "${'$'}mode" = log ]; then
  safe_file "${'$'}parent/subagents/${'$'}selected.json" || exit 41
  child="${'$'}base/${'$'}selected"
  safe_dir "${'$'}child" && safe_dir "${'$'}child/.system_generated" && safe_dir "${'$'}child/.system_generated/logs" || exit 41
  file="${'$'}child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "${'$'}file" ] && [ ! -L "${'$'}file" ]; then
    file="${'$'}child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "${'$'}file" ] && [ ! -L "${'$'}file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "${'$'}file" || exit 41
  size=${'$'}(wc -c < "${'$'}file")
  truncated=0
  [ "${'$'}size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "${'$'}truncated"
  tail -c 65536 "${'$'}file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="${'$'}1"; id="${'$'}2"; f="${'$'}3"
  safe_file "${'$'}f" || exit 41
  size=${'$'}(wc -c < "${'$'}f")
  [ "${'$'}size" -le 32768 ] || exit 44
  total=${'$'}((total+size))
  [ "${'$'}total" -le 262144 ] || exit 44
  printf '%s:%s:' "${'$'}tag" "${'$'}id"
  head -c 32769 "${'$'}f" | base64 | tr -d '\n'
  printf '\n'
}
n=0
for file in "${'$'}parent/subagents/"*.json; do
  [ -e "${'$'}file" ] || [ -L "${'$'}file" ] || continue
  safe_file "${'$'}file" || exit 41
  name="${'$'}{file##*/}"
  child="${'$'}{name%.json}"
  case "${'$'}child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "${'$'}child" != "${'$'}root" ] || continue
  [ -z "${'$'}selected" ] || [ "${'$'}child" = "${'$'}selected" ] || continue
  n=${'$'}((n+1))
  [ "${'$'}n" -le 64 ] || exit 44
  emit RECORD "${'$'}child" "${'$'}file"
  dir="${'$'}base/${'$'}child"
  safe_dir "${'$'}dir" && safe_dir "${'$'}dir/.system_generated" && safe_dir "${'$'}dir/.system_generated/messages" || continue
  m=0
  for msg in "${'$'}dir/.system_generated/messages/"*.json; do
    [ -e "${'$'}msg" ] || [ -L "${'$'}msg" ] || continue
    [ "${'$'}{msg##*/}" != read.json ] || continue
    m=${'$'}((m+1))
    [ "${'$'}m" -le 256 ] || exit 44
    emit MESSAGE "${'$'}child" "${'$'}msg"
  done
done
printf 'END\n'
    """.trimIndent()
}
