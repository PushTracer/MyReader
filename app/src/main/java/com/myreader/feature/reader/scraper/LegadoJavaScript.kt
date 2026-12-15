package com.myreader.feature.reader.scraper

import android.content.Context as AndroidContext
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeJSON
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined

internal data class LegadoScriptRule(val selector: String, val script: String)

internal object LegadoJavaScript {
    private const val MAX_INPUT = 262_144
    private const val MAX_SCRIPT = 16_384
    private const val MAX_ITEMS = 2_000
    private val marker = Regex("@js:|<js>", RegexOption.IGNORE_CASE)
    @Volatile private var service: LegadoScriptClient? = null

    fun initialize(context: AndroidContext) {
        service = (context.applicationContext as? android.app.Application)?.let(::LegadoScriptClient)
    }

    private val runtime = object : ContextFactory() {
        override fun makeContext(): Context = super.makeContext().apply {
            optimizationLevel = -1
            languageVersion = Context.VERSION_ES6
            maximumInterpreterStackDepth = 64
            instructionObserverThreshold = 10_000
            setClassShutter { false }
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val remaining = (cx.getThreadLocal(this) as Int) - instructionCount
            if (remaining <= 0) throw RuleQuotaExceeded()
            cx.putThreadLocal(this, remaining)
        }
    }

    fun parse(rule: String): LegadoScriptRule? {
        val start = marker.find(rule) ?: return null
        val script = rule.substring(start.range.last + 1).let {
            if (start.value.startsWith("<")) it.replace(Regex("</js>\\s*$", RegexOption.IGNORE_CASE), "") else it
        }
        return LegadoScriptRule(rule.substring(0, start.range.first).trim(), script.trim())
    }

    fun evaluate(rule: LegadoScriptRule, result: String, baseUrl: String, key: String = "", page: Int = 1): List<String> {
        if (rule.script.length !in 1..MAX_SCRIPT || result.length > MAX_INPUT) return emptyList()
        return service?.evaluate(rule.script, result, baseUrl, key, page)
            ?: evaluateIsolated(rule.script, result, baseUrl, key, page)
    }

    internal fun evaluateIsolated(script: String, result: String, baseUrl: String, key: String, page: Int): List<String> {
        if (script.length !in 1..MAX_SCRIPT || result.length > MAX_INPUT) return emptyList()
        return try {
            runtime.call { cx ->
                cx.putThreadLocal(runtime, 200_000)
                val scope = cx.initSafeStandardObjects()
                ScriptableObject.putProperty(scope, "result", result)
                ScriptableObject.putProperty(scope, "baseUrl", baseUrl)
                ScriptableObject.putProperty(scope, "key", key)
                ScriptableObject.putProperty(scope, "page", page)
                val evaluated = cx.evaluateString(scope, script, "legado", 1, null)
                val value = if (Undefined.isUndefined(evaluated)) ScriptableObject.getProperty(scope, "result") else evaluated
                val values = if (value is NativeArray) {
                    (0 until value.length.coerceAtMost(MAX_ITEMS.toLong()).toInt()).map { value.get(it, value) }
                } else listOf(value)
                var remaining = MAX_INPUT
                values.mapNotNull { item ->
                    val output = when {
                        item == null || Undefined.isUndefined(item) -> null
                        item is CharSequence -> item
                        item is Number || item is Boolean -> Context.toString(item)
                        item is NativeObject || item is NativeArray ->
                            NativeJSON.stringify(cx, scope, item, null, null) as? CharSequence
                        else -> null
                    }
                    output?.takeIf { it.length <= remaining }?.let {
                        remaining -= it.length
                        it.toString()
                    }
                }
            }
        } catch (_: RuleQuotaExceeded) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        } catch (_: StackOverflowError) {
            emptyList()
        }
    }

    private class RuleQuotaExceeded : Error()
}
