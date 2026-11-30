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
        suspend fun run(mode: String): List<String> {
            val result = runtime.executeArgv(listOf(sh, "-c", READ, "agy-child-history", runtime.homePath,
                root, selected.orEmpty(), mode), timeoutSeconds = 20)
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
        val records = linkedMapOf<String, JsonObject>()
        val inbox = mutableMapOf<String, MutableList<JsonObject>>()
        for (row in rows.dropLast(1)) {
            val fields = row.split(':', limit = 3)
            check(fields.size == 3 && nativeIdPattern.matches(fields[1])) { "无效的原生记录" }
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
        val log = run("log")
        if (log == listOf("MISSING")) return AgyNativeChildSnapshot(children, 0)
        check(log.size == 2 && log.last() == "END") { "原生历史读取不完整" }
        val fields = log.first().split(':', limit = 3)
        check(fields.size == 3 && fields[0] == "LOG" && fields[1] in setOf("0", "1"))
        val truncated = fields[1] == "1"
        val raw = decode(fields[2])
        val history = (if (truncated) raw.substringAfter('\n', "") else raw).lineSequence()
            .filter { it.isNotBlank() }.mapNotNull { line ->
                runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
            }.toList()
        return AgyNativeChildSnapshot(children, 0, history, truncated)
    }

    // No model request, no write, no arbitrary path supplied by the transcript.
    // Limit the scan, refuse ambiguous profile roots and symlinked components.
    private val READ = """
set -eu
cd -P "${'1"
root="§2"
selected="§3"
mode="§4"
safe_dir() { [ -d "§1" ] && [ ! -L "§1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1"
root="${'2"
selected="§3"
mode="§4"
safe_dir() { [ -d "§1" ] && [ ! -L "§1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}2"
selected="${'3"
mode="§4"
safe_dir() { [ -d "§1" ] && [ ! -L "§1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}3"
mode="${'4"
safe_dir() { [ -d "§1" ] && [ ! -L "§1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}4"
safe_dir() { [ -d "${'1" ] && [ ! -L "§1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1" ] && [ ! -L "${'1" ]; }
safe_file() { [ -f "§1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1" ]; }
safe_file() { [ -f "${'1" ] && [ ! -L "§1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1" ] && [ ! -L "${'1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/§app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1" ]; }
safe_dir .gemini || exit 41
base=""
for app in antigravity-cli antigravity-acp; do
  p=".gemini/${'app"
  safe_dir "§p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}app"
  safe_dir "${'p" && safe_dir "§p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}p" && safe_dir "${'p/brain" && safe_dir "§p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}p/brain" && safe_dir "${'p/brain/§root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}p/brain/${'root" || continue
  [ -z "§base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}root" || continue
  [ -z "${'base" ] || exit 42
  base="§p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}base" ] || exit 42
  base="${'p/brain"
done
[ -n "§base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}p/brain"
done
[ -n "${'base" ] || exit 43
parent="§base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}base" ] || exit 43
parent="${'base/§root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}base/${'root/.system_generated"
safe_dir "§parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}root/.system_generated"
safe_dir "${'parent" || exit 41
if [ ! -e "§parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent" || exit 41
if [ ! -e "${'parent/subagents" ] && [ ! -L "§parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent/subagents" ] && [ ! -L "${'parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "§parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent/subagents" ]; then
  printf 'END\n'
  exit 0
fi
safe_dir "${'parent/subagents" || exit 41
if [ "§mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent/subagents" || exit 41
if [ "${'mode" = log ]; then
  safe_file "§parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}mode" = log ]; then
  safe_file "${'parent/subagents/§selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent/subagents/${'selected.json" || exit 41
  child="§base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}selected.json" || exit 41
  child="${'base/§selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}base/${'selected"
  safe_dir "§child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}selected"
  safe_dir "${'child" && safe_dir "§child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child" && safe_dir "${'child/.system_generated" && safe_dir "§child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child/.system_generated" && safe_dir "${'child/.system_generated/logs" || exit 41
  file="§child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child/.system_generated/logs" || exit 41
  file="${'child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child/.system_generated/logs/transcript.jsonl"
  if [ ! -e "${'file" ] && [ ! -L "§file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ] && [ ! -L "${'file" ]; then
    file="§child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ]; then
    file="${'child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "§file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child/.system_generated/logs/transcript_full.jsonl"
  fi
  if [ ! -e "${'file" ] && [ ! -L "§file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ] && [ ! -L "${'file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "§file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ]; then
    printf 'MISSING\n'
    exit 0
  fi
  safe_file "${'file" || exit 41
  size=§(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" || exit 41
  size=${'(wc -c < "§file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}(wc -c < "${'file")
  truncated=0
  [ "§size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file")
  truncated=0
  [ "${'size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "§truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}size" -le 65536 ] || truncated=1
  printf 'LOG:%s:' "${'truncated"
  tail -c 65536 "§file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}truncated"
  tail -c 65536 "${'file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="§1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" | base64 | tr -d '\n'
  printf '\nEND\n'
  exit 0
fi
total=0
emit() {
  tag="${'1"; id="§2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}1"; id="${'2"; f="§3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}2"; f="${'3"
  safe_file "§f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}3"
  safe_file "${'f" || exit 41
  size=§(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}f" || exit 41
  size=${'(wc -c < "§f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}(wc -c < "${'f")
  [ "§size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}f")
  [ "${'size" -le 32768 ] || exit 44
  total=§((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}size" -le 32768 ] || exit 44
  total=${'((total+size))
  [ "§total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}((total+size))
  [ "${'total" -le 262144 ] || exit 44
  printf '%s:%s:' "§tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}total" -le 262144 ] || exit 44
  printf '%s:%s:' "${'tag" "§id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}tag" "${'id"
  base64 < "§f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}id"
  base64 < "${'f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "§parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}f" | tr -d '\n'
  printf '\n'
}
n=0
for file in "${'parent/subagents/"*.json; do
  [ -e "§file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}parent/subagents/"*.json; do
  [ -e "${'file" ] || [ -L "§file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ] || [ -L "${'file" ] || continue
  safe_file "§file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" ] || continue
  safe_file "${'file" || exit 41
  name="§{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file" || exit 41
  name="${'{file##*/}"
  child="§{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}{file##*/}"
  child="${'{name%.json}"
  case "§child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}{name%.json}"
  case "${'child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "§child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child" in ''|*[!0-9a-fA-F-]*) continue ;; esac
  [ "${'child" != "§root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child" != "${'root" ] || continue
  [ -z "§selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}root" ] || continue
  [ -z "${'selected" ] || [ "§child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}selected" ] || [ "${'child" = "§selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child" = "${'selected" ] || continue
  n=§((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}selected" ] || continue
  n=${'((n+1))
  [ "§n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}((n+1))
  [ "${'n" -le 64 ] || exit 44
  emit RECORD "§child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}n" -le 64 ] || exit 44
  emit RECORD "${'child" "§file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child" "${'file"
  dir="§base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}file"
  dir="${'base/§child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}base/${'child"
  safe_dir "§dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}child"
  safe_dir "${'dir" && safe_dir "§dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}dir" && safe_dir "${'dir/.system_generated" && safe_dir "§dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}dir/.system_generated" && safe_dir "${'dir/.system_generated/messages" || continue
  m=0
  for msg in "§dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}dir/.system_generated/messages" || continue
  m=0
  for msg in "${'dir/.system_generated/messages/"*.json; do
    [ -e "§msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}dir/.system_generated/messages/"*.json; do
    [ -e "${'msg" ] || [ -L "§msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}msg" ] || [ -L "${'msg" ] || continue
    [ "§{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}msg" ] || continue
    [ "${'{msg##*/}" != read.json ] || continue
    m=§((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}{msg##*/}" != read.json ] || continue
    m=${'((m+1))
    [ "§m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}((m+1))
    [ "${'m" -le 256 ] || exit 44
    emit MESSAGE "§child" "§msg"
  done
done
printf 'END\n'}m" -le 256 ] || exit 44
    emit MESSAGE "${'child" "§msg"
  done
done
printf 'END\n'}child" "${'msg"
  done
done
printf 'END\n'}msg"
  done
done
printf 'END\n'
    """.trimIndent()
}
