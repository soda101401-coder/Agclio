package com.agclio.data.agent.dsh

import com.agclio.data.json.int as jsonInt
import com.agclio.data.json.str as jsonStr
import kotlinx.serialization.json.JsonObject

internal fun JsonObject.str(key: String): String? = jsonStr(key)
internal fun JsonObject.int(key: String): Int? = jsonInt(key)
