package com.yuhuo.shengqiao.data

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class KeywordRules(val excluded: String = "", val titles: String = "", val summaries: String = "") {
    private fun words(value: String) = value.split(',', '，', '、', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    private val deny = words(excluded)
    private val names = words(titles)
    private val phrases = words(summaries)

    fun inclusion(r: Recording): String? {
        names.firstOrNull { r.title.contains(it, true) }?.let { return "标题含「$it」" }
        phrases.firstOrNull { r.summary.contains(it, true) }?.let { return "总结含「$it」" }
        return null
    }
    fun reason(r: Recording): String? {
        deny.firstOrNull { r.title.contains(it, true) }?.let { return "排除标题含「$it」" }
        if (names.isEmpty() && phrases.isEmpty()) return null
        if (inclusion(r) != null) return null
        return if (phrases.isNotEmpty() && r.summary.isBlank()) "等待总结以判断关键词" else "未命中包含关键词"
    }
    fun json() = JSONObject().put("excluded", excluded).put("titles", titles).put("summaries", summaries)
    companion object {
        fun read(o: JSONObject) = KeywordRules(o.optString("excluded"), o.optString("titles"), o.optString("summaries"))
    }
}

data class PriorRules(val before: Long, val rules: KeywordRules)

data class SyncRules(val start: String = "", val keywords: KeywordRules = KeywordRules(),
                     val prior: List<PriorRules> = emptyList()) {
    fun rejection(r: Recording, manual: Boolean = false): String? {
        val millis = if (r.created in 1..9_999_999_999L) r.created * 1000 else r.created
        if (!manual && start.isNotEmpty()) {
            if (millis <= 0) return "缺少录音日期"
            val date = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
            if (date < LocalDate.parse(start)) return "早于同步起始日期"
        }
        keywords.reason(r)?.let { return it }
        if (!manual && prior.any { millis < it.before && it.rules.reason(r) != null })
            return "修改规则前的录音 · 可手动补传"
        return null
    }

    fun edited(date: String, next: KeywordRules, now: Long): SyncRules {
        val history = if (keywords == next) prior else prior + PriorRules(now, keywords)
        return SyncRules(date, next, history)
    }
    fun json() = keywords.json().put("start", start).put("prior", JSONArray().apply {
        prior.forEach { put(it.rules.json().put("before", it.before)) }
    })
    companion object {
        fun read(o: JSONObject?): SyncRules {
            if (o == null) return SyncRules()
            val history = o.optJSONArray("prior") ?: JSONArray()
            return SyncRules(o.optString("start"), KeywordRules.read(o), (0 until history.length()).map {
                val entry = history.getJSONObject(it)
                PriorRules(entry.getLong("before"), KeywordRules.read(entry))
            })
        }
    }
}
