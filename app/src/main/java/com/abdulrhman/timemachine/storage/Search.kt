package com.abdulrhman.timemachine.storage

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Search (0.1.4) — one box that searches everything the app already
 * knows locally: markers, pins, segments, and the OCR text index.
 *
 * - By app: "واتساب" / "WhatsApp" / "instagram" …
 *   (0.1.5: app names in all 10 launch languages.)
 * - By time: "22:14", "2026-12-10 22:14", "قبل 3 ساعات", "قبل 30 دقيقة",
 *   "أمس" — (0.1.5: "X ago" / yesterday / today in all 10 languages.)
 * - By text on screen: a word OCR read from a frame — Latin script
 *   via ML Kit, Arabic script via on-device Tesseract (0.1.6; see
 *   OcrIndex / ArabicOcr).
 * - By pinned notes and notification titles.
 *
 * Everything runs on-device; there is no network permission in this app
 * at all. Search itself never reads video files — it reads the JSON
 * stores (markers.json / pins.json / ocr_index.json) and the segment
 * list (start times + durations from the MP4 headers).
 */
enum class SearchReason {
    /** The query itself is a time — "go to 22:14". */
    TIME,
    /** A marker about this app (notification / app change / call). */
    APP,
    /** Notification title or detail contains the query. */
    NOTIFICATION_TEXT,
    /** A pinned note contains the query. */
    PIN_NOTE,
    /** OCR read this word from a frame of this segment. */
    OCR_TEXT,
}

data class SearchResult(
    val timeMillis: Long,
    val title: String,
    val snippet: String,
    val reason: SearchReason,
    val appName: String = "",
    /** Segment id, for the thumbnail in the results list. */
    val segmentId: String? = null,
)

object SearchEngine {
    private const val MAX_RESULTS = 50

    /** Well-known apps, Arabic and English spellings, so "واتساب" finds
     * WhatsApp markers even if the device language names it in English. */
    private val APP_ALIASES: Map<String, String> = mapOf(
        "واتساب" to "com.whatsapp",
        "whatsapp" to "com.whatsapp",
        "واتس" to "com.whatsapp",
        "انستغرام" to "com.instagram.android",
        "انستا" to "com.instagram.android",
        "instagram" to "com.instagram.android",
        "تيليجرام" to "org.telegram.messenger",
        "telegram" to "org.telegram.messenger",
        "يوتيوب" to "com.google.android.youtube",
        "youtube" to "com.google.android.youtube",
        "كروم" to "com.android.chrome",
        "chrome" to "com.android.chrome",
        "تويتر" to "com.twitter.android",
        "اكس" to "com.twitter.android",
        "x" to "com.twitter.android",
        "فيسبوك" to "com.facebook.katana",
        "facebook" to "com.facebook.katana",
        "سناب" to "com.snapchat.android",
        "snapchat" to "com.snapchat.android",
        "ماسنجر" to "com.facebook.orca",
        "messenger" to "com.facebook.orca",
        "خرائط" to "com.google.android.apps.maps",
        "maps" to "com.google.android.apps.maps",
        "جيميل" to "com.google.android.gm",
        "gmail" to "com.google.android.gm",
        // 0.1.5: the same apps in the other launch languages.
        "вотсап" to "com.whatsapp",
        "ватсап" to "com.whatsapp",
        "инстаграм" to "com.instagram.android",
        "телеграм" to "org.telegram.messenger",
        "телеграмм" to "org.telegram.messenger",
        "ютуб" to "com.google.android.youtube",
        "यूट्यूब" to "com.google.android.youtube",
        "油管" to "com.google.android.youtube",
        "хром" to "com.android.chrome",
        "क्रोम" to "com.android.chrome",
        "谷歌浏览器" to "com.android.chrome",
        "твиттер" to "com.twitter.android",
        "фейсбук" to "com.facebook.katana",
        "फेसबुक" to "com.facebook.katana",
        "снапчат" to "com.snapchat.android",
        "мессенджер" to "com.facebook.orca",
        "карты" to "com.google.android.apps.maps",
        "मानचित्र" to "com.google.android.apps.maps",
        "地图" to "com.google.android.apps.maps",
        "гмейл" to "com.google.android.gm",
        "जीमेल" to "com.google.android.gm",
    )

    /**
     * Normalise text for matching: lowercase Latin, unify Arabic letter
     * forms (أإآ → ا، ة → ه، ى → ي)، strip tatweel and diacritics, and
     * collapse whitespace. So "أحمد" matches "احمد", and "WhatsApp"
     * matches "whatsapp".
     */
    fun normalize(text: String): String {
        val sb = StringBuilder()
        for (ch in text) {
            val c = when (ch) {
                'أ', 'إ', 'آ' -> 'ا'
                'ة' -> 'ه'
                'ى' -> 'ي'
                'ـ' -> continue
                in '\u064B'..'\u0652' -> continue // Arabic diacritics
                else -> ch.lowercaseChar()
            }
            sb.append(c)
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    /** Search everything. Call off the main thread (reads JSON + probes). */
    fun search(context: Context, rawQuery: String): List<SearchResult> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val results = ArrayList<SearchResult>()

        // 1) The query itself is a time → a "go to" result first.
        parseTimeQuery(query, now)?.let { target ->
            results.add(
                SearchResult(
                    timeMillis = target,
                    title = formatTime(target),
                    snippet = "go_to_time",
                    reason = SearchReason.TIME,
                ),
            )
        }

        val norm = normalize(query)
        val segments = RecordingStore.listSegments(context).sortedBy { it.startMillis } +
            RecordingStore.listTrash(context).sortedBy { it.startMillis }
        val markers = MarkerStore.list(context)
        val pins = PinStore.list(context)
        val ocr = OcrIndex.load(context)

        // 2) App: alias (واتساب → com.whatsapp) or substring on app name.
        val aliasPackage = APP_ALIASES[norm]
        for (m in markers) {
            val appMatch = aliasPackage != null && m.appPackage == aliasPackage ||
                m.appName.isNotBlank() && normalize(m.appName).contains(norm) ||
                m.appPackage.contains(norm)
            if (appMatch) {
                results.add(
                    SearchResult(
                        timeMillis = m.timeMillis,
                        title = m.appName.ifBlank { m.appPackage },
                        snippet = m.title,
                        reason = SearchReason.APP,
                        appName = m.appName,
                        segmentId = segmentFor(markers, m.timeMillis, segments),
                    ),
                )
            } else if (m.type == MarkerType.NOTIFICATION &&
                (normalize(m.title).contains(norm) || normalize(m.detail).contains(norm))
            ) {
                // 3) Notification title / detail contains the query.
                results.add(
                    SearchResult(
                        timeMillis = m.timeMillis,
                        title = m.appName.ifBlank { m.appPackage },
                        snippet = m.title,
                        reason = SearchReason.NOTIFICATION_TEXT,
                        appName = m.appName,
                        segmentId = segmentFor(markers, m.timeMillis, segments),
                    ),
                )
            }
        }

        // 4) Pinned notes.
        for (p in pins) {
            if (p.note.isNotBlank() && normalize(p.note).contains(norm)) {
                results.add(
                    SearchResult(
                        timeMillis = p.timeMillis,
                        title = p.note,
                        snippet = "pin",
                        reason = SearchReason.PIN_NOTE,
                        segmentId = p.segmentName,
                    ),
                )
            }
        }

        // 5) OCR text read from frames (Latin via ML Kit, Arabic via
        //    on-device Tesseract since 0.1.6).
        for (entry in ocr) {
            val text = normalize(entry.text)
            val idx = text.indexOf(norm)
            if (idx >= 0) {
                // Snippet from the normalised text: its indices match
                // (normalisation can shorten Arabic text, so raw-text
                // indices would be wrong).
                val start = maxOf(0, idx - 30)
                val end = minOf(text.length, idx + norm.length + 50)
                results.add(
                    SearchResult(
                        timeMillis = entry.timeMillis,
                        title = text.substring(start, end).trim(),
                        snippet = "ocr",
                        reason = SearchReason.OCR_TEXT,
                        segmentId = entry.segmentId,
                    ),
                )
            }
        }

        // Dedupe: same moment (±10s) from several sources keeps the
        // highest-priority reason (pin > notification > OCR > app).
        val priority = mapOf(
            SearchReason.PIN_NOTE to 4,
            SearchReason.NOTIFICATION_TEXT to 3,
            SearchReason.OCR_TEXT to 2,
            SearchReason.APP to 1,
            SearchReason.TIME to 0,
        )
        val deduped = results
            .sortedWith(
                compareByDescending<SearchResult> { priority[it.reason] ?: 0 }
                    .thenByDescending { it.timeMillis },
            )
            .fold(ArrayList<SearchResult>()) { acc, r ->
                val close = acc.any {
                    it.reason != SearchReason.TIME &&
                        kotlin.math.abs(it.timeMillis - r.timeMillis) < 10_000
                }
                if (!close) acc.add(r)
                acc
            }
        // The "go to time" result stays first, the rest newest first.
        val (times, rest) = deduped.partition { it.reason == SearchReason.TIME }
        return (times + rest.sortedByDescending { it.timeMillis }).take(MAX_RESULTS)
    }

    private fun segmentFor(
        @Suppress("UNUSED_PARAMETER") markers: List<Marker>,
        timeMillis: Long,
        segments: List<Segment>,
    ): String? = segments.firstOrNull {
        timeMillis >= it.startMillis && timeMillis < it.startMillis + it.durationMs
    }?.id

    /** Parse a time query. Returns the absolute wall-clock millis, or null. */
    fun parseTimeQuery(query: String, now: Long): Long? {
        val q = query.trim()
        // "قبل 3 ساعات" / "قبل 30 دقيقة" / "3 hours ago" / "30 min ago".
        val agoAr = Regex("""قبل\s+(\d+)\s*(ساعة|ساعات|دقيقة|دقائق|ثانية|ثواني)""").find(q)
        if (agoAr != null) {
            val n = agoAr.groupValues[1].toLongOrNull() ?: return null
            val unit = agoAr.groupValues[2]
            val ms = when {
                unit.startsWith("ساعة") || unit.startsWith("ساعات") -> n * 3_600_000
                unit.startsWith("دقيقة") || unit.startsWith("دقائق") -> n * 60_000
                else -> n * 1_000
            }
            return now - ms
        }
        // "قبل ساعة" / "قبل ساعتين" / "قبل دقيقة" — no digit.
        val agoArBare = Regex("""قبل\s+(ساعة|ساعتين|دقيقة|دقيقتين|ثانية|ثانيتين)""").find(q)
        if (agoArBare != null) {
            val unit = agoArBare.groupValues[1]
            val n = if (unit.endsWith("ين")) 2L else 1L
            val ms = when {
                unit.startsWith("ساع") -> n * 3_600_000
                unit.startsWith("دقيق") -> n * 60_000
                else -> n * 1_000
            }
            return now - ms
        }
        // "an hour ago" / "a minute ago".
        if (q.equals("an hour ago", ignoreCase = true)) return now - 3_600_000
        if (q.equals("a minute ago", ignoreCase = true)) return now - 60_000
        val agoEn = Regex("""(\d+)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\s+ago""", RegexOption.IGNORE_CASE).find(q)
        if (agoEn != null) {
            val n = agoEn.groupValues[1].toLongOrNull() ?: return null
            val ms = when {
                agoEn.groupValues[2].startsWith("h", ignoreCase = true) -> n * 3_600_000
                agoEn.groupValues[2].startsWith("m", ignoreCase = true) -> n * 60_000
                else -> n * 1_000
            }
            return now - ms
        }
        // 0.1.5: "X ago" in the other 8 launch languages.
        // Group 1 is always the number, group 2 (when present) the unit.
        fun agoMs(pattern: Regex, unitMs: (String) -> Long): Long? {
            val m = pattern.find(q) ?: return null
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = if (m.groupValues.size > 2) m.groupValues[2] else ""
            return now - n * unitMs(unit)
        }
        agoMs(Regex("""hace\s+(\d+)\s*(horas?|minutos?|segundos?)""", RegexOption.IGNORE_CASE)) {
            when { it.startsWith("ho") -> 3_600_000; it.startsWith("mi") -> 60_000; else -> 1_000 }
        }?.let { return it } // es
        agoMs(Regex("""il y a\s+(\d+)\s*(heures?|minutes?|secondes?)""", RegexOption.IGNORE_CASE)) {
            when { it.startsWith("he") -> 3_600_000; it.startsWith("mi") -> 60_000; else -> 1_000 }
        }?.let { return it } // fr
        agoMs(Regex("""vor\s+(\d+)\s*(stunden|minuten|sekunden)""", RegexOption.IGNORE_CASE)) {
            when { it.startsWith("st") -> 3_600_000; it.startsWith("mi") -> 60_000; else -> 1_000 }
        }?.let { return it } // de
        agoMs(Regex("""há\s+(\d+)\s*(horas?|minutos?|segundos?)""", RegexOption.IGNORE_CASE)) {
            when { it.startsWith("ho") -> 3_600_000; it.startsWith("mi") -> 60_000; else -> 1_000 }
        }?.let { return it } // pt
        agoMs(Regex("""(\d+)\s*(час|часа|часов|минут|минуты|минуту|секунд|секунды|секунду)\s+назад""")) {
            when { it.startsWith("час") -> 3_600_000; it.startsWith("минут") -> 60_000; else -> 1_000 }
        }?.let { return it } // ru
        agoMs(Regex("""(\d+)\s*(saat|dakika|saniye)\s+önce""", RegexOption.IGNORE_CASE)) {
            when (it.lowercase()) { "saat" -> 3_600_000; "dakika" -> 60_000; else -> 1_000 }
        }?.let { return it } // tr
        agoMs(Regex("""(\d+)\s*(घंटे|घंटा|मिनट|सेकंड)\s+पहले""")) {
            when { it.startsWith("घंट") -> 3_600_000; it.startsWith("मिनट") -> 60_000; else -> 1_000 }
        }?.let { return it } // hi
        agoMs(Regex("""(\d+)\s*小时前""")) { 3_600_000 }?.let { return it } // zh
        agoMs(Regex("""(\d+)\s*分钟前""")) { 60_000 }?.let { return it } // zh
        agoMs(Regex("""(\d+)\s*秒前""")) { 1_000 }?.let { return it } // zh
        // Bare "an hour ago" / "a minute ago" in the other languages.
        val bareAgo = mapOf(
            "hace una hora" to 3_600_000L, "hace un minuto" to 60_000L,
            "il y a une heure" to 3_600_000L, "il y a une minute" to 60_000L,
            "vor einer stunde" to 3_600_000L, "vor einer minute" to 60_000L,
            "há uma hora" to 3_600_000L, "há um minuto" to 60_000L,
            "час назад" to 3_600_000L, "минуту назад" to 60_000L,
            "bir saat önce" to 3_600_000L, "bir dakika önce" to 60_000L,
            "एक घंटे पहले" to 3_600_000L, "एक मिनट पहले" to 60_000L,
        )
        bareAgo.entries.firstOrNull { q.equals(it.key, ignoreCase = true) }
            ?.let { return now - it.value }
        // Yesterday / today in all 10 languages. ("कल" in Hindi means
        // both yesterday and tomorrow; here it is read as yesterday.)
        val yesterday = setOf("ayer", "hier", "ontem", "вчера", "dün", "कल", "昨天")
        val today = setOf("hoy", "aujourd'hui", "heute", "hoje", "сегодня", "bugün", "आज", "今天")
        if (q.lowercase() in yesterday) return now - 24 * 3_600_000
        if (q.lowercase() in today) return now
        // "أمس" / "yesterday" → same time yesterday; "اليوم" → now.
        if (q == "أمس" || q.equals("yesterday", ignoreCase = true)) return now - 24 * 3_600_000
        if (q == "اليوم" || q.equals("today", ignoreCase = true)) return now
        // "22:14" or "22:14:30" — today, or yesterday if it is in the future.
        val hm = Regex("""^(\d{1,2}):(\d{2})(?::(\d{2}))?$""").find(q)
        if (hm != null) {
            val h = hm.groupValues[1].toIntOrNull() ?: return null
            val m = hm.groupValues[2].toIntOrNull() ?: return null
            val s = hm.groupValues[3].toIntOrNull() ?: 0
            if (h !in 0..23 || m !in 0..59 || s !in 0..59) return null
            val cal = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, h)
                set(Calendar.MINUTE, m)
                set(Calendar.SECOND, s)
                set(Calendar.MILLISECOND, 0)
            }
            var target = cal.timeInMillis
            if (target > now) target -= 24 * 3_600_000 // already passed today → yesterday
            return target
        }
        // "2026-12-10 22:14" or "2026-12-10".
        val full = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})(?:[ T](\d{1,2}):(\d{2}))?$""").find(q)
        if (full != null) {
            return runCatching {
                val fmt = if (full.groupValues[4].isNotEmpty()) {
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                } else {
                    SimpleDateFormat("yyyy-MM-dd", Locale.US)
                }
                fmt.parse(q)?.time
            }.getOrNull()
        }
        return null
    }

    fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            .format(java.util.Date(millis))

    fun formatShortTime(millis: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            .format(java.util.Date(millis))
}
