package ai.antigem.data.agent.agy

import android.content.Context
import android.util.Base64
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class AgyCachedMcpTool(val name: String, val description: String?, val parameters: JsonElement?)
data class AgyCachedMcpDefinitions(val path: String, val instructions: String?,
    val tools: List<AgyCachedMcpTool>, val invalidCount: Int)

/** Default CLI cache only: historical discovery evidence, not connection evidence. */
class AgyNativeMcpCache(context: Context) {
    private val app = context.applicationContext
    suspend fun read(expected: AgyNativeConfigSnapshot, server: String): AgyCachedMcpDefinitions = withContext(Dispatchers.IO) {
        require(expected.kind == AgyNativeConfigKind.MCP && AgyNativeConfigTarget.validName(server))
        val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app))
        fun verify() {
            check(!AuthPreferences.currentRemoteMode && RuntimeEnvironments.current(app).id == expected.runtimeId &&
                runtime.id == expected.runtimeId && runtime.supportsStdio)
        }
        verify()
        val manager = AgyNativeConfigManager(app)
        val before = manager.inspect(expected.target)
        check(before.path == expected.path && before.fingerprint == expected.fingerprint &&
            server in (validateNativeAgyConfig(before.kind, before.text)["mcpServers"] as? JsonObject).orEmpty()) {
            "原生配置已变化，请重新读取。"
        }
        val path = runtime.homePath.trimEnd('/') + "/.gemini/antigravity-cli/mcp/" + server
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        val result = runtime.executeArgv(listOf(sh, "-c", READ_CACHE, "agy-mcp-cache", runtime.homePath, server),
            timeoutSeconds = 15)
        verify()
        val after = manager.inspect(expected.target)
        check(after.path == before.path && after.fingerprint == before.fingerprint)
        check(result.exitCode == 0) { "工具缓存不可读或超限，请在原生终端核对。" }
        var instructions: String? = null
        var invalid = 0
        val tools = mutableListOf<AgyCachedMcpTool>()
        for (line in result.output.lineSequence().filter { it.isNotBlank() }) {
            val parts = line.split(':', limit = 3)
            check(parts.size == 3 && parts[0] == "FILE")
            val filename = Base64.decode(parts[1], Base64.DEFAULT).toString(Charsets.UTF_8)
            val raw = Base64.decode(parts[2], Base64.DEFAULT)
            check(raw.size <= 65536)
            val text = raw.toString(Charsets.UTF_8)
            if (!text.toByteArray(Charsets.UTF_8).contentEquals(raw)) { invalid++; continue }
            if (filename == "instructions.md") { instructions = text; continue }
            val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val name = (obj?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (name.isNullOrBlank() || filename != "$name.json" || tools.any { it.name == name }) {
                invalid++; continue
            }
            tools += AgyCachedMcpTool(name, (obj?.get("description") as? JsonPrimitive)?.takeIf { it.isString }?.content,
                obj?.get("parameters"))
        }
        AgyCachedMcpDefinitions(path, instructions, tools.sortedBy { it.name }, invalid)
    }

    companion object {
        // Bound count/bytes, reject symlinks at cache components; checks are not atomic.
        private val READ_CACHE = """
set -eu
base="${'1"
for part in .gemini antigravity-cli mcp "@2"; do
  base="@base/@part"
  [ ! -L "@base" ] || exit 41
  [ -e "@base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}1"
for part in .gemini antigravity-cli mcp "${'2"; do
  base="@base/@part"
  [ ! -L "@base" ] || exit 41
  [ -e "@base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}2"; do
  base="${'base/@part"
  [ ! -L "@base" ] || exit 41
  [ -e "@base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base/${'part"
  [ ! -L "@base" ] || exit 41
  [ -e "@base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}part"
  [ ! -L "${'base" ] || exit 41
  [ -e "@base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base" ] || exit 41
  [ -e "${'base" ] || exit 0
  [ -d "@base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base" ] || exit 0
  [ -d "${'base" ] || exit 41
done
total=0
n=0
for f in "@base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base" ] || exit 41
done
total=0
n=0
for f in "${'base"/instructions.md "@base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base"/instructions.md "${'base"/*.json; do
  [ ! -L "@f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}base"/*.json; do
  [ ! -L "${'f" ] || exit 41
  [ -e "@f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}f" ] || exit 41
  [ -e "${'f" ] || continue
  [ -f "@f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}f" ] || continue
  [ -f "${'f" ] || exit 41
  size=@(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}f" ] || exit 41
  size=${'(wc -c < "@f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}(wc -c < "${'f")
  n=@((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}f")
  n=${'((n+1))
  total=@((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}((n+1))
  total=${'((total+size))
  [ "@n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}((total+size))
  [ "${'n" -le 128 ] && [ "@size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}n" -le 128 ] && [ "${'size" -le 65536 ] && [ "@total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}size" -le 65536 ] && [ "${'total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "@{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}total" -le 131072 ] || exit 42
  printf 'FILE:'
  printf '%s' "${'{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "@f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}{f##*/}" | base64 | tr -d '\n'
  printf ':'
  base64 < "${'f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
}f" | tr -d '\n'
  printf '\n'
done
""".trimIndent()
    }
}
