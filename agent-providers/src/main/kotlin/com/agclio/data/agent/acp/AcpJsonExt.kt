package com.agclio.data.agent.acp

import com.agclio.data.json.obj as jsonObj
import com.agclio.data.json.str as jsonStr
import com.agclio.data.json.strictString
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.obj(key: String): JsonObject? = jsonObj(key)
internal fun JsonObject.text(key: String): String? = jsonStr(key)
internal fun JsonObject.string(key: String): String? = strictString(key)
