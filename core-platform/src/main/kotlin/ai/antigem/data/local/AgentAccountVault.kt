package ai.antigem.data.local

import android.content.Context
import android.system.Os
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Local-only credential snapshot vault for CLI agents (Codex, Claude Code, DSH, OpenCode)
 * plus cold-Hub read/restore helpers for AGY (`~/.gemini/antigem-accounts`).
 *
 * Design follows 2026 community best practices (ccswap / aswap / agy-switch):
 * - Zero SQLite: atomic temp-file + rename JSON snapshots under `<profile>/.account-vault/<provider>/`
 *   with strict POSIX permissions (`0700` dir, `0600` files).
 * - Single-flight per-provider [Mutex] to prevent concurrent token refresh / swap corruption.
 * - Automatic write-back when a signed-in CLI rotates its OAuth refresh token on disk.
 * - Never invokes `/logout` when switching accounts so saved refresh tokens stay valid.
 * - For Claude Code, merges only the `oauthAccount` block into `.claude.json` so user settings
 *   and MCP configs are never clobbered during account switches.
 */
object AgentAccountVault {

    enum class VaultProvider(val id: String, val displayName: String) {
        CODEX("codex", "Codex"),
        CLAUDE("claude", "Claude Code"),
        DSH("dsh", "DSH"),
        OPENCODE("opencode", "OpenCode"),
    }

    data class SavedSlot(
        val id: String,
        val provider: VaultProvider,
        val label: String,
        val email: String,
        val plan: String,
        val savedAt: Long,
        val usedAt: Long,
        val fingerprint: String,
        val active: Boolean,
        val avatarUrl: String = "",
    )

    data class VaultState(
        val provider: VaultProvider,
        val hasLiveCredentials: Boolean,
        val liveFingerprint: String?,
        val currentSaved: Boolean,
        val slots: List<SavedSlot>,
    ) {
        /** True when live credentials are missing/dropped but at least one cached snapshot can restore access. */
        val canRecover: Boolean get() = !hasLiveCredentials && slots.isNotEmpty()
    }

    data class AgyColdAccount(
        val name: String,
        val email: String,
        val authMethod: String,
        val savedAt: Long,
        val usedAt: Long,
        val active: Boolean,
        val avatarUrl: String? = null,
    )

    data class AgyColdState(
        val hasLiveToken: Boolean,
        val liveEmail: String,
        val currentSaved: Boolean,
        val accounts: List<AgyColdAccount>,
    )

    private const val VAULT_DIR_NAME = ".account-vault"
    private const val MAX_CREDENTIAL_BYTES = 2 * 1024 * 1024L
    private const val MAX_SLOTS_PER_PROVIDER = 32
    private const val CLAUDE_OAUTH_ACCOUNT_KEY = "__claude_oauth_account"

    private val providerLocks = ConcurrentHashMap<VaultProvider, Mutex>()
    private val agyColdLock = Mutex()

    private fun lockFor(provider: VaultProvider): Mutex =
        providerLocks.computeIfAbsent(provider) { Mutex() }

    private fun vaultDir(context: Context, provider: VaultProvider): File {
        val root = AgentPersistentStorage.hostProfileRoot(context)
        val vaultRoot = ensureDir0700(File(root, VAULT_DIR_NAME))
        return ensureDir0700(File(vaultRoot, provider.id))
    }

    private fun ensureDir0700(dir: File): File {
        if (!dir.exists()) dir.mkdirs()
        chmodQuiet(dir, 0b111_000_000) // 0700
        return dir
    }

    private fun chmodQuiet(file: File, mode: Int) {
        runCatching { Os.chmod(file.absolutePath, mode) }
    }

    private fun atomicWriteBytes(target: File, bytes: ByteArray) {
        target.parentFile?.let { ensureDir0700(it) }
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            tmp.writeBytes(bytes)
            chmodQuiet(tmp, 0b110_000_000) // 0600
            if (!tmp.renameTo(target)) {
                // Fallback when cross-rename is rejected on unusual filesystems
                target.writeBytes(bytes)
                chmodQuiet(target, 0b110_000_000)
                tmp.delete()
            } else {
                chmodQuiet(target, 0b110_000_000)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun hasLiveCredentials(context: Context, provider: VaultProvider): Boolean =
        runCatching { primaryLiveFile(context, provider).let { it.isFile && it.length() > 0L } }.getOrDefault(false)

    private fun primaryLiveFile(context: Context, provider: VaultProvider): File = when (provider) {
        VaultProvider.CODEX -> File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CODEX), "auth.json")
        VaultProvider.CLAUDE -> File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CLAUDE), ".credentials.json")
        VaultProvider.DSH -> File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.DSH), ".credentials.yaml")
        VaultProvider.OPENCODE -> File(File(AgentPersistentStorage.hostXdgDataDir(context), "opencode"), "auth.json")
    }

    private fun secondaryLiveFiles(context: Context, provider: VaultProvider): List<Pair<String, File>> = when (provider) {
        VaultProvider.CODEX -> listOf(
            "credentials.json" to File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CODEX), "credentials.json")
        )
        VaultProvider.CLAUDE -> listOf(
            "credentials.json" to File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CLAUDE), "credentials.json")
        )
        VaultProvider.DSH -> listOf(
            "auth.json" to File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.DSH), "auth.json")
        )
        VaultProvider.OPENCODE -> emptyList()
    }

    private fun claudeMetadataFile(context: Context): File =
        File(AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.CLAUDE), ".claude.json")

    private fun readRegularFile(file: File): ByteArray? {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > MAX_CREDENTIAL_BYTES) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    private fun sha256Hex(vararg chunks: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (c in chunks) {
            md.update(c)
            md.update(0.toByte())
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun extractAvatarUrlFromJwt(jwt: String?): String? {
        val raw = jwt?.trim().orEmpty()
        val parts = raw.split('.')
        if (parts.size < 2) return null
        val payloadBytes = runCatching {
            Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(String(payloadBytes, Charsets.UTF_8)) }.getOrNull() ?: return null
        return listOf("picture", "avatar_url", "avatarUrl", "photo_url")
            .firstNotNullOfOrNull { key -> obj.optString(key).trim().takeIf { it.startsWith("http") } }
    }

    private fun extractAvatarUrlFromJson(obj: JSONObject?): String? {
        if (obj == null) return null
        val direct = listOf("picture", "avatar_url", "avatarUrl", "photo_url", "photoUrl", "profilePictureUrl")
            .firstNotNullOfOrNull { key -> obj.optString(key).trim().takeIf { it.startsWith("http") } }
        if (direct != null) return direct
        extractAvatarUrlFromJwt(obj.optString("id_token"))?.let { return it }
        extractAvatarUrlFromJwt(obj.optString("idToken"))?.let { return it }
        for (nestedKey in listOf("tokens", "user", "account", "oauthAccount", "profile")) {
            val nested = obj.optJSONObject(nestedKey) ?: continue
            extractAvatarUrlFromJson(nested)?.let { return it }
        }
        return null
    }

    private fun extractAvatarUrlFromSnapshot(snapshot: LiveSnapshot): String {
        val primaryObj = runCatching { JSONObject(String(snapshot.primaryBytes, Charsets.UTF_8)) }.getOrNull()
        extractAvatarUrlFromJson(primaryObj)?.let { return it }
        snapshot.claudeOauthAccountJson?.let { raw ->
            val oauthObj = runCatching { JSONObject(raw) }.getOrNull()
            extractAvatarUrlFromJson(oauthObj)?.let { return it }
        }
        for ((_, bytes) in snapshot.extraFiles) {
            val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
            extractAvatarUrlFromJson(obj)?.let { return it }
        }
        return ""
    }

    /**
     * Reads any locally cached OAuth / JWT avatar URL (`picture`, `avatar_url`, `id_token.picture`)
     * from [provider]'s local credential files without making any network requests.
     */
    suspend fun extractAvatarUrlFromCredentials(context: Context, provider: VaultProvider): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val snap = captureLiveSnapshot(context, provider) ?: return@runCatching null
                extractAvatarUrlFromSnapshot(snap).takeIf { it.isNotBlank() }
            }.getOrNull()
        }

    private data class LiveSnapshot(
        val primaryBytes: ByteArray,
        val extraFiles: Map<String, ByteArray>,
        val claudeOauthAccountJson: String?,
        val fingerprint: String,
    )

    private fun captureLiveSnapshot(context: Context, provider: VaultProvider): LiveSnapshot? {
        val primary = readRegularFile(primaryLiveFile(context, provider)) ?: return null
        val extras = linkedMapOf<String, ByteArray>()
        for ((name, file) in secondaryLiveFiles(context, provider)) {
            readRegularFile(file)?.let { extras[name] = it }
        }
        var oauthAccountJson: String? = null
        if (provider == VaultProvider.CLAUDE) {
            val metaBytes = readRegularFile(claudeMetadataFile(context))
            if (metaBytes != null) {
                runCatching {
                    val obj = JSONObject(String(metaBytes, Charsets.UTF_8))
                    val oauth = obj.optJSONObject("oauthAccount")
                    if (oauth != null) oauthAccountJson = oauth.toString()
                }
            }
        }
        val digestChunks = mutableListOf(primary)
        extras.toSortedMap().forEach { (k, v) ->
            digestChunks += k.toByteArray(Charsets.UTF_8)
            digestChunks += v
        }
        oauthAccountJson?.let { digestChunks += it.toByteArray(Charsets.UTF_8) }
        return LiveSnapshot(
            primaryBytes = primary,
            extraFiles = extras,
            claudeOauthAccountJson = oauthAccountJson,
            fingerprint = sha256Hex(*digestChunks.toTypedArray()),
        )
    }

    private fun restoreLiveSnapshot(context: Context, provider: VaultProvider, payload: JSONObject) {
        val primaryB64 = payload.optString("primaryBase64")
        require(primaryB64.isNotBlank()) { "已保存的凭证快照损坏或为空" }
        val primaryBytes = Base64.decode(primaryB64, Base64.NO_WRAP)
        require(primaryBytes.isNotEmpty()) { "已保存的凭证内容为空" }
        atomicWriteBytes(primaryLiveFile(context, provider), primaryBytes)

        val extrasObj = payload.optJSONObject("extraFiles")
        if (extrasObj != null) {
            for ((name, file) in secondaryLiveFiles(context, provider)) {
                val b64 = extrasObj.optString(name)
                if (b64.isNotBlank()) {
                    atomicWriteBytes(file, Base64.decode(b64, Base64.NO_WRAP))
                }
            }
        }

        if (provider == VaultProvider.CLAUDE) {
            val oauthStr = payload.optString(CLAUDE_OAUTH_ACCOUNT_KEY)
            if (oauthStr.isNotBlank()) {
                runCatching {
                    val oauthObj = JSONObject(oauthStr)
                    val metaFile = claudeMetadataFile(context)
                    val rootObj = readRegularFile(metaFile)
                        ?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }
                        ?: JSONObject()
                    rootObj.put("oauthAccount", oauthObj)
                    atomicWriteBytes(metaFile, rootObj.toString(2).toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    private fun readAllRawSlots(context: Context, provider: VaultProvider): List<Pair<File, JSONObject>> {
        val dir = vaultDir(context, provider)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }
            ?: return emptyList()
        return files.mapNotNull { file ->
            val bytes = readRegularFile(file) ?: return@mapNotNull null
            val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
            if (obj.optString("id").isBlank() || obj.optString("primaryBase64").isBlank()) return@mapNotNull null
            file to obj
        }
    }

    private fun buildStateLocked(context: Context, provider: VaultProvider): VaultState {
        val live = captureLiveSnapshot(context, provider)
        val raw = readAllRawSlots(context, provider)
        val slots = raw.map { (_, obj) ->
            val fp = obj.optString("fingerprint")
            SavedSlot(
                id = obj.optString("id"),
                provider = provider,
                label = obj.optString("label").ifBlank { obj.optString("email").ifBlank { provider.displayName } },
                email = obj.optString("email"),
                plan = obj.optString("plan"),
                savedAt = obj.optLong("savedAt"),
                usedAt = obj.optLong("usedAt"),
                fingerprint = fp,
                active = live != null && fp.isNotBlank() && fp == live.fingerprint,
                avatarUrl = obj.optString("avatarUrl"),
            )
        }.sortedWith(compareByDescending<SavedSlot> { it.active }.thenByDescending { it.usedAt.coerceAtLeast(it.savedAt) })

        return VaultState(
            provider = provider,
            hasLiveCredentials = live != null,
            liveFingerprint = live?.fingerprint,
            currentSaved = slots.any { it.active },
            slots = slots,
        )
    }

    private fun deriveSlotId(email: String, label: String, fingerprint: String): String {
        val key = email.trim().lowercase().ifBlank { label.trim().lowercase() }.ifBlank { fingerprint }
        return sha256Hex(key.toByteArray(Charsets.UTF_8)).take(16)
    }

    private fun writeSlotLocked(
        context: Context,
        provider: VaultProvider,
        slotId: String,
        label: String,
        email: String,
        plan: String,
        snapshot: LiveSnapshot,
        existingSavedAt: Long? = null,
    ) {
        val now = System.currentTimeMillis()
        val obj = JSONObject().apply {
            put("id", slotId)
            put("provider", provider.id)
            put("label", label.trim().ifBlank { email.trim().ifBlank { provider.displayName } })
            put("email", email.trim())
            put("plan", plan.trim())
            put("savedAt", existingSavedAt ?: now)
            put("usedAt", now)
            put("fingerprint", snapshot.fingerprint)
            val avatar = extractAvatarUrlFromSnapshot(snapshot)
            if (avatar.isNotBlank()) put("avatarUrl", avatar)
            put("primaryBase64", Base64.encodeToString(snapshot.primaryBytes, Base64.NO_WRAP))
            if (snapshot.extraFiles.isNotEmpty()) {
                val extras = JSONObject()
                snapshot.extraFiles.forEach { (k, v) ->
                    extras.put(k, Base64.encodeToString(v, Base64.NO_WRAP))
                }
                put("extraFiles", extras)
            }
            snapshot.claudeOauthAccountJson?.let { put(CLAUDE_OAUTH_ACCOUNT_KEY, it) }
        }
        val target = File(vaultDir(context, provider), "$slotId.json")
        atomicWriteBytes(target, obj.toString().toByteArray(Charsets.UTF_8))
    }

    suspend fun loadState(context: Context, provider: VaultProvider): VaultState =
        withContext(Dispatchers.IO) {
            lockFor(provider).withLock {
                buildStateLocked(context, provider)
            }
        }

    /**
     * Saves the currently active live credential snapshot for [provider], or updates the matching
     * slot in place (e.g. when OAuth refresh tokens rotate).
     */
    suspend fun saveCurrent(
        context: Context,
        provider: VaultProvider,
        label: String = "",
        email: String = "",
        plan: String = "",
    ): Result<VaultState> = withContext(Dispatchers.IO) {
        lockFor(provider).withLock {
            runCatching {
                val live = captureLiveSnapshot(context, provider)
                    ?: error("未检测到 ${provider.displayName} 的本地登录凭证")
                val existing = readAllRawSlots(context, provider)
                val normalizedEmail = email.trim().lowercase()
                val normalizedLabel = label.trim().lowercase()
                val matched = existing.firstOrNull { (_, obj) ->
                    val objEmail = obj.optString("email").trim().lowercase()
                    val objLabel = obj.optString("label").trim().lowercase()
                    (normalizedEmail.isNotBlank() && objEmail == normalizedEmail) ||
                        (obj.optString("fingerprint") == live.fingerprint) ||
                        (normalizedEmail.isBlank() && normalizedLabel.isNotBlank() && objLabel == normalizedLabel)
                }
                if (matched == null && existing.size >= MAX_SLOTS_PER_PROVIDER) {
                    error("已保存账号数量已达上限（$MAX_SLOTS_PER_PROVIDER）")
                }
                val slotId = matched?.second?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: deriveSlotId(email, label, live.fingerprint)
                val resolvedLabel = label.trim()
                    .ifBlank { email.trim() }
                    .ifBlank { matched?.second?.optString("label").orEmpty() }
                    .ifBlank { "${provider.displayName} 账号" }
                val resolvedEmail = email.trim().ifBlank { matched?.second?.optString("email").orEmpty() }
                val resolvedPlan = plan.trim().ifBlank { matched?.second?.optString("plan").orEmpty() }
                val savedAt = matched?.second?.optLong("savedAt")?.takeIf { it > 0L }
                writeSlotLocked(context, provider, slotId, resolvedLabel, resolvedEmail, resolvedPlan, live, savedAt)
                buildStateLocked(context, provider)
            }
        }
    }

    /**
     * Automatic write-back & auto-cache for signed-in sessions:
     * - If live credentials exist and match an existing slot by email/label but have a newer fingerprint
     *   (OAuth refresh token rotation), writes the rotated token back to the vault.
     * - If live credentials exist and are not yet saved in any slot, auto-caches them so a later
     *   credential drop can be recovered with one tap.
     */
    suspend fun autoSyncCurrentIfSignedIn(
        context: Context,
        provider: VaultProvider,
        label: String = "",
        email: String = "",
        plan: String = "",
    ): VaultState = withContext(Dispatchers.IO) {
        lockFor(provider).withLock {
            val live = captureLiveSnapshot(context, provider)
            if (live != null) {
                val existing = readAllRawSlots(context, provider)
                val alreadyExact = existing.any { (_, obj) -> obj.optString("fingerprint") == live.fingerprint }
                if (!alreadyExact && existing.size < MAX_SLOTS_PER_PROVIDER) {
                    val normalizedEmail = email.trim().lowercase()
                    val matched = existing.firstOrNull { (_, obj) ->
                        val objEmail = obj.optString("email").trim().lowercase()
                        normalizedEmail.isNotBlank() && objEmail == normalizedEmail
                    }
                    val slotId = matched?.second?.optString("id")?.takeIf { it.isNotBlank() }
                        ?: deriveSlotId(email, label, live.fingerprint)
                    val resolvedLabel = label.trim()
                        .ifBlank { email.trim() }
                        .ifBlank { matched?.second?.optString("label").orEmpty() }
                        .ifBlank { "${provider.displayName} 账号" }
                    val resolvedEmail = email.trim().ifBlank { matched?.second?.optString("email").orEmpty() }
                    val resolvedPlan = plan.trim().ifBlank { matched?.second?.optString("plan").orEmpty() }
                    val savedAt = matched?.second?.optLong("savedAt")?.takeIf { it > 0L }
                    runCatching {
                        writeSlotLocked(context, provider, slotId, resolvedLabel, resolvedEmail, resolvedPlan, live, savedAt)
                    }
                }
            }
            buildStateLocked(context, provider)
        }
    }

    /**
     * Switches to [slotId] atomically:
     * 1. Writes back any unsaved/rotated live credentials first so the current account is never lost.
     * 2. Atomically writes the target slot's credentials (`0600`) onto the live path without calling `/logout`.
     */
    suspend fun switchTo(
        context: Context,
        provider: VaultProvider,
        slotId: String,
        currentLabel: String = "",
        currentEmail: String = "",
        currentPlan: String = "",
    ): Result<VaultState> = withContext(Dispatchers.IO) {
        lockFor(provider).withLock {
            runCatching {
                val all = readAllRawSlots(context, provider)
                val targetPair = all.firstOrNull { (_, obj) -> obj.optString("id") == slotId }
                    ?: error("未找到该已保存账号")

                // Preserve current live token (including any rotated refresh token) before swapping.
                val live = captureLiveSnapshot(context, provider)
                if (live != null && live.fingerprint != targetPair.second.optString("fingerprint")) {
                    val normalizedEmail = currentEmail.trim().lowercase()
                    val currentMatch = all.firstOrNull { (_, obj) ->
                        obj.optString("fingerprint") == live.fingerprint ||
                            (normalizedEmail.isNotBlank() && obj.optString("email").trim().lowercase() == normalizedEmail)
                    }
                    if (currentMatch != null) {
                        val curObj = currentMatch.second
                        writeSlotLocked(
                            context = context,
                            provider = provider,
                            slotId = curObj.optString("id"),
                            label = currentLabel.ifBlank { curObj.optString("label") },
                            email = currentEmail.ifBlank { curObj.optString("email") },
                            plan = currentPlan.ifBlank { curObj.optString("plan") },
                            snapshot = live,
                            existingSavedAt = curObj.optLong("savedAt").takeIf { it > 0L },
                        )
                    } else if (all.size < MAX_SLOTS_PER_PROVIDER) {
                        val backupId = deriveSlotId(currentEmail, currentLabel, live.fingerprint)
                        writeSlotLocked(
                            context = context,
                            provider = provider,
                            slotId = backupId,
                            label = currentLabel.ifBlank { currentEmail }.ifBlank { "${provider.displayName} 账号" },
                            email = currentEmail,
                            plan = currentPlan,
                            snapshot = live,
                        )
                    }
                }

                // Atomically restore target slot to live path
                restoreLiveSnapshot(context, provider, targetPair.second)
                // Update usedAt on target slot
                targetPair.second.put("usedAt", System.currentTimeMillis())
                atomicWriteBytes(targetPair.first, targetPair.second.toString().toByteArray(Charsets.UTF_8))

                buildStateLocked(context, provider)
            }
        }
    }

    /** Restores the most recently used saved slot for one-tap recovery after a credential drop. */
    suspend fun restoreLatest(context: Context, provider: VaultProvider): Result<VaultState> =
        withContext(Dispatchers.IO) {
            val state = loadState(context, provider)
            val latest = state.slots.firstOrNull()
                ?: return@withContext Result.failure(IllegalStateException("没有可恢复的已保存账号"))
            switchTo(context, provider, latest.id)
        }

    suspend fun deleteSlot(context: Context, provider: VaultProvider, slotId: String): Result<VaultState> =
        withContext(Dispatchers.IO) {
            lockFor(provider).withLock {
                runCatching {
                    val file = File(vaultDir(context, provider), "$slotId.json")
                    if (file.exists()) file.delete()
                    buildStateLocked(context, provider)
                }
            }
        }

    // ---- AGY cold-Hub helpers (direct read/restore of ~/.gemini/antigem-accounts) ----

    private fun extractAgyTokenEmail(tokenObj: JSONObject?): String {
        if (tokenObj == null) return ""
        return tokenObj.optString("email")
            .ifBlank { tokenObj.optJSONObject("account")?.optString("email").orEmpty() }
            .ifBlank { tokenObj.optJSONObject("user")?.optString("email").orEmpty() }
            .trim()
    }

    /**
     * Reads AGY saved accounts directly from `<agy-home>/.gemini/antigem-accounts/<id>.json` when
     * AGY Hub is cold/stopped so the UI never hangs on an infinite loading spinner.
     */
    suspend fun listAgySavedAccountsCold(context: Context): AgyColdState = withContext(Dispatchers.IO) {
        agyColdLock.withLock {
            val geminiDir = AgentPersistentStorage.hostAgyGeminiDir(context)
            val liveCandidates = listOf(
                File(geminiDir, "jetski-standalone-oauth-token"),
                File(File(geminiDir, "antigravity-cli"), "antigravity-oauth-token"),
            )
            val liveObj = liveCandidates.firstNotNullOfOrNull { f ->
                readRegularFile(f)?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }
            }
            val liveEmail = extractAgyTokenEmail(liveObj)
            val accountsDir = File(geminiDir, "antigem-accounts")
            val files = accountsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }
                ?: emptyArray()
            val accounts = files.mapNotNull { file ->
                val bytes = readRegularFile(file) ?: return@mapNotNull null
                val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
                val email = obj.optString("email").trim().ifBlank { extractAgyTokenEmail(obj.optJSONObject("token")) }
                if (email.isBlank()) return@mapNotNull null
                val name = obj.optString("name").trim().ifBlank { email }
                val active = liveEmail.isNotBlank() && email.equals(liveEmail, ignoreCase = true)
                val avatar = obj.optString("avatarUrl")
                    .ifBlank { obj.optString("profilePictureUrl") }
                    .takeIf { it.isNotBlank() }
                AgyColdAccount(
                    name = name,
                    email = email,
                    authMethod = obj.optString("authMethod"),
                    savedAt = obj.optLong("savedAt"),
                    usedAt = obj.optLong("usedAt"),
                    active = active,
                    avatarUrl = avatar,
                )
            }.distinctBy { it.email.lowercase() }
                .sortedBy { it.name.lowercase() }

            AgyColdState(
                hasLiveToken = liveObj != null,
                liveEmail = liveEmail,
                currentSaved = liveEmail.isNotBlank() && accounts.any { it.email.equals(liveEmail, ignoreCase = true) },
                accounts = accounts,
            )
        }
    }

    /**
     * Cold-Hub restore for a saved AGY account when AGY Hub is stopped or live token dropped.
     * Atomically writes the saved token (`0600`) back to `jetski-standalone-oauth-token`.
     */
    suspend fun restoreAgySavedAccountCold(context: Context, email: String): Result<AgyColdState> =
        withContext(Dispatchers.IO) {
            agyColdLock.withLock {
                runCatching {
                    val geminiDir = AgentPersistentStorage.hostAgyGeminiDir(context)
                    val accountsDir = File(geminiDir, "antigem-accounts")
                    val files = accountsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }
                        ?: emptyArray()
                    val matched = files.firstNotNullOfOrNull { file ->
                        val bytes = readRegularFile(file) ?: return@firstNotNullOfOrNull null
                        val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return@firstNotNullOfOrNull null
                        val addr = obj.optString("email").trim().ifBlank { extractAgyTokenEmail(obj.optJSONObject("token")) }
                        if (addr.equals(email.trim(), ignoreCase = true)) file to obj else null
                    } ?: error("已保存账户不存在。")
                    val tokenObj = matched.second.optJSONObject("token")
                        ?: error("已保存账户缺少有效的登录凭证。")
                    val liveFile = File(geminiDir, "jetski-standalone-oauth-token")
                    atomicWriteBytes(liveFile, tokenObj.toString().toByteArray(Charsets.UTF_8))
                    matched.second.put("usedAt", System.currentTimeMillis())
                    atomicWriteBytes(matched.first, matched.second.toString().toByteArray(Charsets.UTF_8))
                    // Re-read updated state directly without re-entering mutex
                    val liveEmail = extractAgyTokenEmail(tokenObj)
                    val accounts = files.mapNotNull { file ->
                        val bytes = readRegularFile(file) ?: return@mapNotNull null
                        val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
                        val addr = obj.optString("email").trim().ifBlank { extractAgyTokenEmail(obj.optJSONObject("token")) }
                        if (addr.isBlank()) return@mapNotNull null
                        AgyColdAccount(
                            name = obj.optString("name").trim().ifBlank { addr },
                            email = addr,
                            authMethod = obj.optString("authMethod"),
                            savedAt = obj.optLong("savedAt"),
                            usedAt = obj.optLong("usedAt"),
                            active = addr.equals(liveEmail, ignoreCase = true),
                        )
                    }.distinctBy { it.email.lowercase() }.sortedBy { it.name.lowercase() }
                    AgyColdState(
                        hasLiveToken = true,
                        liveEmail = liveEmail,
                        currentSaved = accounts.any { it.email.equals(liveEmail, ignoreCase = true) },
                        accounts = accounts,
                    )
                }
            }
        }
}
