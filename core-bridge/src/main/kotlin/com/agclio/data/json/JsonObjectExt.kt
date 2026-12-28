package com.agclio.data.json

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

fun JsonObject.nonBlankStr(key: String): String? = str(key)?.takeIf { it.isNotBlank() }

fun JsonObject.strictString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonObject.strictNonBlankStr(key: String): String? =
    strictString(key)?.trim()?.takeIf { it.isNotEmpty() }

fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject

fun JsonObject.array(key: String): JsonArray? = get(key) as? JsonArray

fun JsonObject.bool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull

fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

fun JsonObject.stringList(key: String): List<String> =
    array(key)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
        .orEmpty()
