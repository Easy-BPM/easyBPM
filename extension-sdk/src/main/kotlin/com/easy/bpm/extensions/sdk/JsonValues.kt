package com.easy.bpm.extensions.sdk

import java.math.BigDecimal
import java.math.BigInteger
import java.util.IdentityHashMap

class JsonValueException(reason: String) : IllegalArgumentException("Invalid JSON value") {
    val code = if (reason == "JSON_DEPTH_LIMIT") reason else "INVALID_JSON_VALUE"
}

/** Validate without copying/coercing numbers. JSON arrays use ordered Lists; binary/JVM arrays are not JSON values. */
object JsonValues {
    @JvmStatic @JvmOverloads fun validate(value: Any?, maxDepth: Int = 16) {
        if (maxDepth !in 0..16) throw JsonValueException("JSON_DEPTH_LIMIT")
        val ancestors = IdentityHashMap<Any, Boolean>()
        fun visit(current: Any?, depth: Int) {
            if (depth > maxDepth) throw JsonValueException("JSON_DEPTH_LIMIT")
            when (current) {
                null, is String, is Boolean, is Byte, is Short, is Int, is Long, is BigDecimal, is BigInteger -> Unit
                is Float -> if (!current.isFinite()) throw JsonValueException("INVALID_JSON_VALUE")
                is Double -> if (!current.isFinite()) throw JsonValueException("INVALID_JSON_VALUE")
                is Map<*, *> -> {
                    if (ancestors.put(current, true) != null) throw JsonValueException("INVALID_JSON_VALUE")
                    for ((key, child) in current) {
                        if (key !is String) throw JsonValueException("INVALID_JSON_VALUE")
                        visit(child, depth + 1)
                    }
                    ancestors.remove(current)
                }
                is List<*> -> {
                    if (ancestors.put(current, true) != null) throw JsonValueException("INVALID_JSON_VALUE")
                    current.forEach { visit(it, depth + 1) }
                    ancestors.remove(current)
                }
                else -> throw JsonValueException("INVALID_JSON_VALUE")
            }
        }
        try { visit(value, 0) }
        catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            if (error is JsonValueException) throw error
            throw JsonValueException("INVALID_JSON_VALUE")
        }
    }
}
