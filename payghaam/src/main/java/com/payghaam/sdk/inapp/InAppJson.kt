package com.payghaam.sdk.inapp

import org.json.JSONArray
import org.json.JSONObject

/** org.json to plain Kotlin values, which is what the engine compares. */
internal object InAppJson {
    fun toMap(obj: JSONObject): Map<String, Any?> =
        obj.keys().asSequence().associateWith { convert(obj.opt(it)) }

    fun toList(arr: JSONArray): List<Any?> = (0 until arr.length()).map { convert(arr.opt(it)) }

    private fun convert(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> toMap(v)
        is JSONArray -> toList(v)
        else -> v
    }
}
