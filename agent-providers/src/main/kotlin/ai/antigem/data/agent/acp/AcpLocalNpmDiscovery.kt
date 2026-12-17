package ai.antigem.data.agent.acp

import ai.antigem.data.local.RuntimeEnvironment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Read installed npm metadata in the selected guest. No package runner is invoked. */
internal suspend fun RuntimeEnvironment.installedNpmAcpProviders(catalog: List<AcpCatalogEntry>): List<AcpProvider> {
    val packages = catalog.mapNotNull { entry ->
        entry.npx?.let { dist ->
            val versionAt = dist.packageSpec.lastIndexOf('@')
            entry to if (versionAt > 0) dist.packageSpec.substring(0, versionAt) else dist.packageSpec
        }
    }
    if (packages.isEmpty()) return emptyList()
    val tools = resolveExecutables(listOf("npm", "node"), homePath)
    val npm = tools["npm"] ?: return emptyList()
    val node = tools["node"] ?: return emptyList()
    val root = executeArgv(listOf(npm, "root", "--global"), timeoutSeconds = 8)
    val directory = root.output.trim().takeIf { root.exitCode == 0 && it.startsWith('/') && '\n' !in it }
        ?: return emptyList()
    val result = executeArgv(
        listOf(node, "-e", npmAcpBinaryInventory, directory) + packages.map { it.second }.distinct(),
        timeoutSeconds = 8,
    )
    if (result.exitCode != 0) return emptyList()
    val binaries = runCatching { Json.parseToJsonElement(result.output) as? JsonObject }.getOrNull() ?: return emptyList()
    return packages.mapNotNull { (entry, packageName) ->
        val path = (binaries[packageName] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.startsWith('/') } ?: return@mapNotNull null
        val dist = entry.npx ?: return@mapNotNull null
        AcpProvider("", entry.name, listOf(path) + dist.args, registryId = entry.id, iconUrl = entry.iconUrl)
    }
}

private val npmAcpBinaryInventory = """
    const fs = require("node:fs");
    const path = require("node:path");
    const [root, ...packages] = process.argv.slice(1);
    const found = Object.create(null);
    for (const name of packages) {
      if (!/^(@[A-Za-z0-9._-]+\/)?[A-Za-z0-9._-]+$/.test(name)) continue;
      try {
        const dir = fs.realpathSync(path.join(root, name));
        const data = JSON.parse(fs.readFileSync(path.join(dir, "package.json"), "utf8"));
        if (data.name !== name) continue;
        const preferred = name.split("/").pop();
        const entries = typeof data.bin === "string" ? [[preferred, data.bin]] : Object.entries(data.bin ?? {});
        const entry = entries.length === 1 ? entries[0] : entries.find(([key]) => key === preferred);
        if (!entry || typeof entry[1] !== "string") continue;
        const executable = fs.realpathSync(path.resolve(dir, entry[1]));
        if (!executable.startsWith(dir + path.sep) || !fs.statSync(executable).isFile()) continue;
        fs.accessSync(executable, fs.constants.X_OK);
        found[name] = executable;
      } catch {}
    }
    process.stdout.write(JSON.stringify(found));
""".trimIndent()
