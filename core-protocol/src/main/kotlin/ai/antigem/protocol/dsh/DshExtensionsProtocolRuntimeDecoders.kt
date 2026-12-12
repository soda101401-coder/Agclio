package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// ── Providers, Runtime State, Connectors, Schedules & Notifications Decoders ──

internal fun decodeProviderListInternal(element: JsonElement): List<DshProviderInfo> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        DshProviderInfo(id = id, name = obj.str("name")?.takeIf { it.isNotBlank() } ?: id)
    }
}

internal fun decodeConfigurableProvidersInternal(element: JsonElement): List<DshConfigurableProvider> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val provider = obj.str("provider")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val path = (obj["settingsPath"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val baseURLEnv = (obj["baseURLEnv"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val nativeAuthObj = obj["nativeAuth"] as? JsonObject
        val nativeAuth = nativeAuthObj?.let { na ->
            DshNativeAuth(
                env = (na["env"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                oauth = na.bool("oauth") == true
            )
        }
        DshConfigurableProvider(
            provider = provider,
            displayName = obj.str("displayName")?.takeIf { it.isNotBlank() } ?: provider,
            settingsNs = obj.str("settingsNs").orEmpty(),
            settingsPath = path,
            declared = obj.bool("declared") == true,
            defaultBaseURL = obj.str("defaultBaseURL")?.takeIf { it.isNotBlank() },
            baseURLEnv = baseURLEnv,
            nativeAuth = nativeAuth,
            error = obj.str("error")?.takeIf { it.isNotBlank() }
        )
    }
}

internal fun decodeDiscoveredModelsInternal(element: JsonElement): List<DshDiscoveredModel> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val modalities = (obj["inputModalities"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        DshDiscoveredModel(
            id = id,
            name = obj.str("name")?.takeIf { it.isNotBlank() },
            contextWindow = obj.int("contextWindow"),
            maxTokens = obj.int("maxTokens"),
            inputModalities = modalities
        )
    }
}

internal fun decodeCredentialMapInternal(element: JsonElement): Map<String, DshCredentialInfo> {
    val obj = element as? JsonObject ?: return emptyMap()
    val out = LinkedHashMap<String, DshCredentialInfo>()
    for ((ref, v) in obj) {
        val info = v as? JsonObject ?: continue
        out[ref] = DshCredentialInfo(
            configured = info.bool("configured") == true,
            source = info.str("source")?.takeIf { it.isNotBlank() },
            writable = info.bool("writable") != false,
            masked = info.str("masked")?.takeIf { it.isNotBlank() }
        )
    }
    return out
}

internal fun decodeGoalStateInternal(element: JsonElement?): DshGoalState? {
    val root = element as? JsonObject ?: return null
    val obj = (root["goal"] as? JsonObject) ?: root
    val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
    val objective = obj.str("objective").orEmpty()
    return DshGoalState(
        id = id,
        revision = obj.int("revision") ?: 0,
        objective = objective,
        phase = obj.str("phase") ?: "active",
        activation = obj.str("activation") ?: root.str("activation")
    )
}

internal fun decodeAgentTeamStateInternal(element: JsonElement?): DshAgentTeamState? {
    val obj = element as? JsonObject ?: return null
    val tasks = (obj["tasks"] as? JsonArray).orEmpty().mapNotNull { el ->
        val t = el as? JsonObject ?: return@mapNotNull null
        val id = t.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val status = t.str("status") ?: "pending"
        if (status == "deleted") return@mapNotNull null
        DshTeamTask(
            id = id,
            subject = t.str("subject") ?: t.str("title") ?: id,
            description = t.str("description").orEmpty(),
            status = status,
            owner = t.str("owner")?.takeIf { it.isNotBlank() },
            ready = t.bool("ready") != false
        )
    }
    val enabled = obj.bool("enabled") ?: tasks.isNotEmpty()
    return DshAgentTeamState(enabled = enabled, tasks = tasks)
}

internal fun decodeBackgroundJobInternal(element: JsonElement?): DshBackgroundJob? {
    val obj = element as? JsonObject ?: return null
    val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
    val outputObj = obj["output"] as? JsonObject
    val retained = (outputObj?.get("retained") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?: (outputObj?.get("total") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?: (obj["retainedBytes"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?: 0L
    return DshBackgroundJob(
        id = id,
        kind = obj.str("kind") ?: "shell",
        label = obj.str("label")?.takeIf { it.isNotBlank() } ?: id,
        status = obj.str("status") ?: "running",
        progress = obj.str("progress")?.takeIf { it.isNotBlank() },
        startedAtMs = (obj["startedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
        finishedAtMs = (obj["finishedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
        retainedBytes = retained,
        exitCode = obj.int("exitCode"),
        summary = obj.str("summary")?.takeIf { it.isNotBlank() }
    )
}

internal fun decodeJobListFrameInternal(element: JsonElement?): List<DshBackgroundJob>? {
    val obj = element as? JsonObject ?: return null
    val arr = (obj["jobs"] as? JsonArray) ?: return null
    return arr.mapNotNull { decodeBackgroundJobInternal(it) }
}

internal fun decodeJobOutputFrameInternal(element: JsonElement?): DshJobOutputFrame? {
    val obj = element as? JsonObject ?: return null
    val type = obj.str("type") ?: return null
    val chunks = (obj["chunks"] as? JsonArray).orEmpty().mapNotNull { el ->
        val c = el as? JsonObject ?: return@mapNotNull (el as? JsonPrimitive)?.contentOrNull
        c.str("text") ?: c.str("data")
    }.joinToString("")
    val text = chunks.ifEmpty { obj.str("text") ?: obj.str("data").orEmpty() }
    val nextOffset = (obj["next"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    val job = decodeBackgroundJobInternal(obj["job"])
    val gap = obj.bool("gap") == true || obj.bool("dropped") == true
    return DshJobOutputFrame(
        type = type,
        text = text,
        nextOffset = nextOffset,
        job = job,
        droppedGap = gap
    )
}

internal fun decodeConnectorAccountsInternal(element: JsonElement?): List<DshConnectorAccount> {
    val arr = when (element) {
        is JsonArray -> element
        is JsonObject -> element["accounts"] as? JsonArray ?: return emptyList()
        else -> return emptyList()
    }
    return arr.mapNotNull { item ->
        val acc = item as? JsonObject ?: return@mapNotNull null
        val key = acc.str("key")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val pkg = acc.str("packageName")?.takeIf { it.isNotBlank() } ?: key
        val display = (acc["display"] as? JsonObject) ?: acc
        val buttons = (display["buttons"] as? JsonArray).orEmpty().mapNotNull { bEl ->
            val b = bEl as? JsonObject ?: return@mapNotNull null
            val cmd = b["command"] as? JsonObject ?: return@mapNotNull null
            val kind = cmd.str("kind") ?: return@mapNotNull null
            val confirm = b["confirm"] as? JsonObject
            DshConnectorButton(
                label = localizedText(b["label"]) ?: kind,
                commandKind = kind,
                operation = cmd.str("operation"),
                primary = b.str("variant") == "primary",
                confirmTitle = localizedText(confirm?.get("title")),
                confirmBody = localizedText(confirm?.get("body")),
                confirmLabel = localizedText(confirm?.get("label"))
            )
        }
        val opObj = acc["operation"] as? JsonObject
        val op = opObj?.str("id")?.let { opId ->
            DshConnectorOperation(
                id = opId,
                kind = opObj.str("kind"),
                phase = opObj.str("phase"),
                authorizationUrl = opObj.str("authorizationUrl")?.takeIf { it.isNotBlank() },
                cancellable = opObj.bool("cancellable") == true
            )
        }
        val failObj = (display["failure"] as? JsonObject) ?: (acc["failure"] as? JsonObject)
        val failText = localizedText(failObj?.get("text"))
            ?: (acc["result"] as? JsonObject)?.takeIf { it.str("outcome") == "failed" }?.str("message")
        DshConnectorAccount(
            key = key,
            packageName = pkg,
            phase = display.str("phase") ?: "disconnected",
            statusText = localizedText(display["status"]).orEmpty(),
            badge = localizedText(display["badge"]),
            detail = localizedText(display["detail"]),
            buttons = buttons,
            operation = op,
            failureText = failText,
            noticeText = localizedText(acc["notice"])
        )
    }
}

internal fun decodeSessionRefCandidatesInternal(element: JsonElement?): List<DshSessionRefCandidate> {
    val arr = element as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val sid = obj.str("sessionId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val mention = obj.str("mention")?.takeIf { it.isNotBlank() } ?: "@session:$sid"
        DshSessionRefCandidate(
            sessionId = sid,
            title = obj.str("title")?.takeIf { it.isNotBlank() } ?: sid.take(8),
            mention = mention,
            cwd = obj.str("cwd")?.takeIf { it.isNotBlank() },
            sameWorkspace = obj.bool("sameWorkspace") == true
        )
    }
}

internal fun decodeScheduleCatalogInternal(element: JsonElement?): List<DshScheduleEntry> {
    val arr = when (element) {
        is JsonArray -> element
        is JsonObject -> (element["items"] as? JsonArray) ?: (element["tasks"] as? JsonArray)
        else -> null
    } ?: return emptyList()
    return arr.mapNotNull { decodeScheduleEntryInternal(it) }
}

internal fun decodeScheduleEntryInternal(element: JsonElement?): DshScheduleEntry? {
    val obj = element as? JsonObject ?: return null
    val id = obj.str("id") ?: return null
    val kind = obj.str("kind") ?: "every"
    val targetObj = obj["target"] as? JsonObject
    val lastDelivery = obj["lastDelivery"] as? JsonObject
    val summary = when (kind) {
        "daily" -> "每天 ${obj.str("time").orEmpty()}".trim()
        "every" -> {
            val sec = obj.int("everySeconds") ?: obj.int("every_seconds") ?: 0
            when {
                sec >= 3600 && sec % 3600 == 0 -> "每 ${sec / 3600} 小时"
                sec >= 60 && sec % 60 == 0 -> "每 ${sec / 60} 分钟"
                sec > 0 -> "每 ${sec} 秒"
                else -> "周期任务"
            }
        }
        "after" -> {
            val sec = obj.int("afterSeconds") ?: obj.int("after_seconds") ?: 0
            if (sec >= 60) "${sec / 60} 分钟后（单次）" else "${sec} 秒后（单次）"
        }
        "at" -> "定时：${obj.str("scheduledAt") ?: obj.str("at").orEmpty()}"
        "cron" -> "Cron: ${obj.str("expression").orEmpty()}"
        "rrule" -> "RRule: ${obj.str("rrule").orEmpty()}"
        else -> kind
    }
    return DshScheduleEntry(
        id = id,
        kind = kind,
        title = obj.str("title")?.takeIf { it.isNotBlank() } ?: "未命名定时任务",
        prompt = obj.str("prompt").orEmpty(),
        status = obj.str("status") ?: "active",
        summary = summary,
        scheduledAt = obj.str("scheduledAt"),
        targetKind = targetObj?.str("kind") ?: "new",
        targetSessionId = targetObj?.str("sessionId"),
        executionActive = obj.bool("executionActive") == true,
        lastDeliveredAt = lastDelivery?.str("deliveredAt"),
        updatedAt = obj.str("updatedAt")
    )
}

internal fun decodeScheduleCleanupCountInternal(element: JsonElement?): Int? {
    val obj = element as? JsonObject ?: return null
    return listOf("deleted", "deletedCount", "count").firstNotNullOfOrNull { field ->
        (obj[field] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
    }
}

internal fun decodeScheduleHistoryInternal(element: JsonElement?): List<DshScheduleDelivery> {
    val obj = element as? JsonObject ?: return emptyList()
    val items = (obj["items"] as? JsonArray) ?: (obj["deliveries"] as? JsonArray) ?: return emptyList()
    return items.mapNotNull { el ->
        val row = el as? JsonObject ?: return@mapNotNull null
        DshScheduleDelivery(
            scheduledAt = row.str("scheduledAt").orEmpty(),
            deliveredAt = row.str("deliveredAt").orEmpty(),
            messageId = row.str("messageId").orEmpty(),
            targetSessionId = row.str("targetSessionId").orEmpty()
        )
    }
}

internal fun decodeAccountNotificationsInternal(element: JsonElement?): List<DshAccountNotification> {
    val obj = element as? JsonObject ?: return emptyList()
    val arr = obj["notifications"] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val n = el as? JsonObject ?: return@mapNotNull null
        val id = n.str("id") ?: return@mapNotNull null
        val actions = (n["actions"] as? JsonArray).orEmpty().mapNotNull { aEl ->
            val a = aEl as? JsonObject ?: return@mapNotNull null
            val label = a.str("label") ?: return@mapNotNull null
            val target = a["target"] as? JsonObject
            DshAccountNotificationAction(
                label = label,
                isPrimary = a.str("style") == "primary",
                targetType = target?.str("type") ?: "dismiss",
                targetUrl = target?.str("url")
            )
        }
        DshAccountNotification(
            id = id,
            title = n.str("title").orEmpty(),
            body = n.str("body").orEmpty(),
            createdAt = n.str("createdAt").orEmpty(),
            displayUntil = n.str("displayUntil"),
            actions = actions
        )
    }
}

internal fun decodeSessionReadFrameInternal(element: JsonElement?): DshSessionReadFrame? {
    val obj = element as? JsonObject ?: return null
    fun parseState(s: JsonObject): DshSessionReadState? {
        val sid = s.str("sessionId") ?: return null
        return DshSessionReadState(
            sessionId = sid,
            completedTurn = s.int("completedTurn") ?: 0,
            failed = s.bool("failed") == true,
            readTurn = s.int("readTurn") ?: 0,
            manualUnread = s.bool("manualUnread") == true
        )
    }
    return when (obj.str("type")) {
        "baseline" -> {
            val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseState) }
            DshSessionReadFrame.Baseline(items)
        }
        "changed" -> {
            val st = (obj["state"] as? JsonObject)?.let(::parseState) ?: return null
            DshSessionReadFrame.Changed(st)
        }
        else -> null
    }
}
