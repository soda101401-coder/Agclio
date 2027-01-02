package com.agclio.data.local

import android.content.Context
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

/** Fast host-side + PATH discovery for a managed daemon executable inside [runtime]. */
internal fun resolveManagedDaemonBinary(
    context: Context,
    runtime: RuntimeEnvironment,
    cliName: String,
    binaryCache: ConcurrentHashMap<String, String>,
    sanitizedEnv: () -> Map<String, String>,
): String? {
    binaryCache[runtime.id]?.let { cached ->
        val host = RuntimeEnvironments.guestHostFile(context, runtime, cached)
        if (host != null && host.isFile && host.canExecute()) return cached
        binaryCache.remove(runtime.id, cached)
    }
    RuntimeEnvironments.resolveManagedCli(runtime, cliName)?.let {
        binaryCache[runtime.id] = it
        return it
    }
    // Fast host-side check for standard global npm/pnpm/system bin locations to avoid
    // spawning a guest subprocess just to run PATH lookup on every prewarm/probe.
    if (runtime is RuntimeEnvironment.IndependentLinux) {
        val candidates = listOf(
            "${runtime.homePath}/.local/bin/$cliName",
            "${runtime.homePath}/.npm-global/bin/$cliName",
            "/usr/local/bin/$cliName",
            "/usr/bin/$cliName",
        )
        for (guestPath in candidates) {
            val host = RuntimeEnvironments.guestHostFile(context, runtime, guestPath)
            if (host != null && host.isFile && host.canExecute()) {
                binaryCache[runtime.id] = guestPath
                return guestPath
            }
        }
    }
    return try {
        runtime.resolveExecutable(cliName, runtime.homePath, sanitizedEnv())
            .also { binaryCache[runtime.id] = it }
    } catch (_: RuntimeExecutableNotFound) {
        null
    }
}

/**
 * Default pnpm/npm package installer used by [RustManagedDaemon] when a daemon spec
 * does not supply a custom shared-store installer.
 */
internal suspend fun installManagedDaemonNpmPackage(
    context: Context,
    runtime: RuntimeEnvironment,
    spec: RustManagedDaemon.Spec,
    baseEnv: Map<String, String>,
    resolveBinary: (Context, RuntimeEnvironment) -> String?,
    onProgressLine: suspend (String) -> Unit,
): Result<String> = RuntimeEnvironments.withUse(runtime) {
    try {
        val installEnv = baseEnv.toMutableMap().apply {
            if (get("NODE_OPTIONS").isNullOrBlank()) {
                put("NODE_OPTIONS", "--max-old-space-size=2048")
            }
        }
        // The independent Linux resolver uses one guest lookup process for a
        // group of names, keeping the same PATH, cwd and installation lease.
        // Keep optional pnpm fallback separate from the later npm lookup: pnpm
        // may change the environment before we need node/npm.
        val preferredTools = runtime.resolveExecutables(listOf("pnpm", "sh"), runtime.homePath, installEnv)
        val pnpm = preferredTools["pnpm"]
        val sh = preferredTools["sh"]

        val hasExplicitRegistry = installEnv.keys.any { it.equals("npm_config_registry", ignoreCase = true) }
        val registries: List<String?> = if (hasExplicitRegistry) listOf(null) else LinuxImageSources.npmRegistries()

        if (pnpm != null && sh != null) {
            val globalBinDir = "${runtime.homePath}/.local/bin"
            val globalDir = "${runtime.homePath}/.local/share/pnpm/global"
            for ((idx, registry) in registries.withIndex()) {
                val pnpmEnv = installEnv + buildMap {
                    put("PNPM_HOME", globalBinDir)
                    if (registry != null) put("npm_config_registry", registry)
                }
                val sourceLabel = registry ?: "自定义 npm registry"
                onProgressLine("检测到 pnpm，优先从 $sourceLabel 并发安装 ${spec.npmPackage}…")
                val pnpmResult = runtime.executeArgvLive(
                    argv = listOf(
                        sh, "-c",
                        "mkdir -p \"\$1\" \"\$2\" && exec \"\$3\" add -g --global-bin-dir \"\$1\" --global-dir \"\$2\" --reporter=append-only \"\$4\"",
                        "sh", globalBinDir, globalDir, pnpm, spec.npmPackage,
                    ),
                    workingDir = runtime.homePath,
                    environment = pnpmEnv,
                ) { line -> onProgressLine(redactRuntimeDiagnostic(line)) }
                if (pnpmResult.exitCode == 0) {
                    val binary = resolveBinary(context, runtime)
                    if (binary != null) {
                        ProviderInventoryReceipt.sharedActivation(context, spec.id, runtime)
                        return@withUse Result.success(binary)
                    }
                    onProgressLine("pnpm 安装完成但未在 PATH 中找到 ${spec.cliName}，改用 npm 重试…")
                    break
                }
                if (idx + 1 < registries.size) {
                    onProgressLine("pnpm 从 $sourceLabel 安装失败 (exit=${pnpmResult.exitCode})，切换下一个镜像源重试…")
                } else {
                    onProgressLine("pnpm 安装退出 (exit=${pnpmResult.exitCode})，自动回退到 npm…")
                }
            }
        }

        val fallbackTools = runtime.resolveExecutables(listOf("node", "npm"), runtime.homePath, installEnv)
        val node = fallbackTools["node"]
        val npm = fallbackTools["npm"]
        if (node.isNullOrBlank() || npm.isNullOrBlank()) {
            return@withUse Result.failure(IOException("未找到 Node.js 或 npm，请先在「组件与工具」中安装 Node.js 后重试"))
        }
        var lastNpmFailure: String? = null
        var npmInstalled = false
        for ((idx, registry) in registries.withIndex()) {
            val sourceLabel = registry ?: "自定义 npm registry"
            onProgressLine("正在从 $sourceLabel 安装 ${spec.npmPackage}…")
            val argv = buildList {
                add(npm)
                add("install")
                add("-g")
                if (registry != null) {
                    add("--registry")
                    add(registry)
                }
                add("--no-audit")
                add("--no-fund")
                add("--no-update-notifier")
                add("--prefer-offline")
                add("--progress=false")
                add("--loglevel=http")
                add("--fetch-retries=3")
                add("--fetch-retry-mintimeout=2000")
                add("--fetch-retry-maxtimeout=10000")
                add(spec.npmPackage)
            }
            val result = runtime.executeArgvLive(
                argv = argv,
                workingDir = runtime.homePath,
                environment = installEnv,
            ) { line -> onProgressLine(redactRuntimeDiagnostic(line)) }
            if (result.exitCode == 0) {
                npmInstalled = true
                break
            }
            lastNpmFailure = "安装 ${spec.npmPackage} 失败 (exit=${result.exitCode}): ${redactRuntimeDiagnostic(result.output).takeLast(300)}"
            if (idx + 1 < registries.size) {
                onProgressLine("npm 从 $sourceLabel 安装失败 (exit=${result.exitCode})，自动切换下一个镜像源重试…")
            }
        }
        if (!npmInstalled) {
            return@withUse Result.failure(IOException(lastNpmFailure ?: "安装 ${spec.npmPackage} 失败"))
        }
        val binary = resolveBinary(context, runtime) ?: return@withUse Result.failure(
            IOException("安装完成但未找到 ${spec.cliName} 可执行文件，请检查 npm 全局 bin 路径")
        )
        ProviderInventoryReceipt.sharedActivation(context, spec.id, runtime)
        Result.success(binary)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Result.failure(e)
    }
}
