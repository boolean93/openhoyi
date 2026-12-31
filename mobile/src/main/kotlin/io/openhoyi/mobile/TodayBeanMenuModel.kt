package io.openhoyi.mobile

import android.content.Context
import io.openhoyi.bean.BatchBalance
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Local showcase preferences for「今日豆单」, isolated from BeanMetadataStore so hiding a batch
 * on the bar menu never mutates its inventory archived state.
 * Bar signature priority:
 *   1. Custom menu signature saved in Manage dialog
 *   2. Shared store signature from print/label preferences (`shot_print_preferences/shop_signature`)
 *   3. Default fallback `HOYI BAR`
 */
internal class TodayMenuPreferences(private val storage: Storage) {
    interface Storage {
        fun readBarSignature(): String?
        fun writeBarSignature(value: String): Boolean
        fun readHiddenBatchIds(): Set<String>
        fun writeHiddenBatchIds(ids: Set<String>): Boolean
        fun readShownHoldBatchIds(): Set<String> = emptySet()
        fun writeShownHoldBatchIds(ids: Set<String>): Boolean = true
        fun readShowCardGrind(): Boolean = true
        fun writeShowCardGrind(show: Boolean): Boolean = true
        fun readSharedShopSignature(): String? = null
    }

    fun customBarSignature(): String? =
        cleanOptionalSignature(runCatching { storage.readBarSignature() }.getOrNull())

    fun sharedShopSignature(): String? =
        cleanOptionalSignature(runCatching { storage.readSharedShopSignature() }.getOrNull())

    fun fallbackBarSignature(): String = sharedShopSignature() ?: DEFAULT_BAR_SIGNATURE

    fun barSignature(): String = customBarSignature() ?: fallbackBarSignature()

    fun setBarSignature(raw: String): String {
        val cleaned = cleanOptionalSignature(raw)
        if (cleaned == null) {
            runCatching { storage.writeBarSignature("") }
            return fallbackBarSignature()
        }
        runCatching { storage.writeBarSignature(cleaned) }
        return cleaned
    }

    fun hiddenBatchIds(): Set<String> =
        runCatching { storage.readHiddenBatchIds() }
            .getOrDefault(emptySet())
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    fun isBatchHidden(batchId: String): Boolean = batchId in hiddenBatchIds()

    fun setBatchHidden(batchId: String, hidden: Boolean): Set<String> {
        val key = batchId.trim()
        if (key.isEmpty()) return hiddenBatchIds()
        val next = hiddenBatchIds().toMutableSet()
        if (hidden) next.add(key) else next.remove(key)
        val immutable = next.toSet()
        runCatching { storage.writeHiddenBatchIds(immutable) }
        return immutable
    }

    fun clearHiddenBatches(): Set<String> {
        runCatching { storage.writeHiddenBatchIds(emptySet()) }
        return emptySet()
    }

    fun shownHoldBatchIds(): Set<String> =
        runCatching { storage.readShownHoldBatchIds() }
            .getOrDefault(emptySet())
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()

    fun isHoldBatchShown(batchId: String): Boolean = batchId in shownHoldBatchIds()

    fun setHoldBatchShown(batchId: String, shown: Boolean): Set<String> {
        val key = batchId.trim()
        if (key.isEmpty()) return shownHoldBatchIds()
        val next = shownHoldBatchIds().toMutableSet()
        if (shown) next.add(key) else next.remove(key)
        val immutable = next.toSet()
        runCatching { storage.writeShownHoldBatchIds(immutable) }
        return immutable
    }

    fun clearShownHoldBatches(): Set<String> {
        runCatching { storage.writeShownHoldBatchIds(emptySet()) }
        return emptySet()
    }

    fun showCardGrind(): Boolean =
        runCatching { storage.readShowCardGrind() }.getOrDefault(true)

    fun setShowCardGrind(show: Boolean): Boolean {
        runCatching { storage.writeShowCardGrind(show) }
        return show
    }

    companion object {
        const val PREFS_NAME = "today_bean_menu"
        const val KEY_BAR_SIGNATURE = "bar_signature"
        const val KEY_HIDDEN_BATCH_IDS = "hidden_batch_ids"
        const val KEY_SHOWN_HOLD_BATCH_IDS = "shown_hold_batch_ids"
        const val KEY_SHOW_CARD_GRIND = "show_card_grind"
        const val SHARED_SHOP_SIGNATURE_PREFS = "shot_print_preferences"
        const val KEY_SHARED_SHOP_SIGNATURE = "shop_signature"
        const val DEFAULT_BAR_SIGNATURE = "HOYI BAR"
        const val MAX_SIGNATURE_CHARS = 40

        fun cleanOptionalSignature(raw: String?): String? {
            val cleaned = BeanMetadataStore.stripControlChars(
                raw.orEmpty().replace('\t', ' '),
                allowNewline = false,
            )
                .trim()
                .replace(Regex("\\s+"), " ")
                .take(MAX_SIGNATURE_CHARS)
            return cleaned.takeIf { it.isNotEmpty() }
        }

        fun sanitizeSignature(raw: String?): String =
            cleanOptionalSignature(raw) ?: DEFAULT_BAR_SIGNATURE

        fun create(context: Context): TodayMenuPreferences {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val sharedPrintPrefs = context.getSharedPreferences(SHARED_SHOP_SIGNATURE_PREFS, Context.MODE_PRIVATE)
            return TodayMenuPreferences(object : Storage {
                override fun readBarSignature(): String? = prefs.getString(KEY_BAR_SIGNATURE, null)
                override fun writeBarSignature(value: String): Boolean =
                    prefs.edit().putString(KEY_BAR_SIGNATURE, value).commit()

                override fun readHiddenBatchIds(): Set<String> =
                    prefs.getStringSet(KEY_HIDDEN_BATCH_IDS, null)?.toSet().orEmpty()

                override fun writeHiddenBatchIds(ids: Set<String>): Boolean =
                    prefs.edit().putStringSet(KEY_HIDDEN_BATCH_IDS, HashSet(ids)).commit()

                override fun readShownHoldBatchIds(): Set<String> =
                    prefs.getStringSet(KEY_SHOWN_HOLD_BATCH_IDS, null)?.toSet().orEmpty()

                override fun writeShownHoldBatchIds(ids: Set<String>): Boolean =
                    prefs.edit().putStringSet(KEY_SHOWN_HOLD_BATCH_IDS, HashSet(ids)).commit()

                override fun readShowCardGrind(): Boolean =
                    prefs.getBoolean(KEY_SHOW_CARD_GRIND, true)

                override fun writeShowCardGrind(show: Boolean): Boolean =
                    prefs.edit().putBoolean(KEY_SHOW_CARD_GRIND, show).commit()

                override fun readSharedShopSignature(): String? =
                    sharedPrintPrefs.getString(KEY_SHARED_SHOP_SIGNATURE, null)
            })
        }
    }
}

/**
 * Dual-tone ambient ceramic glaze specification for v8 framed micro-sleeve covers.
 * Colors align 1:1 with the v8 design specification (5 light glazes + 5 nocturnal dark glazes).
 */
internal data class CeramicGlazeSpec(
    val id: String,
    val linearStart: Int,
    val linearEnd: Int,
    val highlightOrb: Int,
    val deepOrb: Int,
    val flatSwatch: Int,
)

/**
 * Sliding-window non-colliding palette assigner for「今日豆单」v8.
 * Guarantees no two cards inside any consecutive 4-card window share the same ceramic glaze,
 * deterministically mapping 6 beans to Sage → Dusty Rose → Warm Oat → Mist Blue → Smoke Lavender → Sage.
 */
internal object DeckPaletteAssigner {
    const val PALETTE_COUNT = 5
    const val DEFAULT_WINDOW_SIZE = 4

    val LIGHT_GLAZES: List<CeramicGlazeSpec> = listOf(
        CeramicGlazeSpec(
            id = "sage",
            linearStart = 0xFFC7D6B6.toInt(),
            linearEnd = 0xFFB4C6A3.toInt(),
            highlightOrb = 0xFFE4EAD1.toInt(),
            deepOrb = 0xFF96AE84.toInt(),
            flatSwatch = 0xFFB9CAA8.toInt(),
        ),
        CeramicGlazeSpec(
            id = "dusty_rose",
            linearStart = 0xFFE8C4C6.toInt(),
            linearEnd = 0xFFD9AEB3.toInt(),
            highlightOrb = 0xFFF6DFD6.toInt(),
            deepOrb = 0xFFC6959B.toInt(),
            flatSwatch = 0xFFDFB6BA.toInt(),
        ),
        CeramicGlazeSpec(
            id = "warm_oat",
            linearStart = 0xFFE6D4BC.toInt(),
            linearEnd = 0xFFD6BFA2.toInt(),
            highlightOrb = 0xFFF5EAD8.toInt(),
            deepOrb = 0xFFC4AA89.toInt(),
            flatSwatch = 0xFFDEC9AE.toInt(),
        ),
        CeramicGlazeSpec(
            id = "mist_blue",
            linearStart = 0xFFBACDE3.toInt(),
            linearEnd = 0xFFA3B9D4.toInt(),
            highlightOrb = 0xFFDCE8F6.toInt(),
            deepOrb = 0xFF8BA5C4.toInt(),
            flatSwatch = 0xFFAABFD9.toInt(),
        ),
        CeramicGlazeSpec(
            id = "smoke_lavender",
            linearStart = 0xFFCEC7E3.toInt(),
            linearEnd = 0xFFB9B0D3.toInt(),
            highlightOrb = 0xFFE6E0F4.toInt(),
            deepOrb = 0xFFA398C3.toInt(),
            flatSwatch = 0xFFC1B9DA.toInt(),
        ),
    )

    val DARK_GLAZES: List<CeramicGlazeSpec> = listOf(
        CeramicGlazeSpec(
            id = "sage",
            linearStart = 0xFF364938.toInt(),
            linearEnd = 0xFF29382B.toInt(),
            highlightOrb = 0xFF4A634C.toInt(),
            deepOrb = 0xFF1E2A20.toInt(),
            flatSwatch = 0xFF324334.toInt(),
        ),
        CeramicGlazeSpec(
            id = "dusty_rose",
            linearStart = 0xFF583A42.toInt(),
            linearEnd = 0xFF432B31.toInt(),
            highlightOrb = 0xFF734C56.toInt(),
            deepOrb = 0xFF321F24.toInt(),
            flatSwatch = 0xFF52363D.toInt(),
        ),
        CeramicGlazeSpec(
            id = "warm_oat",
            linearStart = 0xFF544635.toInt(),
            linearEnd = 0xFF3F3427.toInt(),
            highlightOrb = 0xFF6E5C45.toInt(),
            deepOrb = 0xFF2F261C.toInt(),
            flatSwatch = 0xFF4E4131.toInt(),
        ),
        CeramicGlazeSpec(
            id = "mist_blue",
            linearStart = 0xFF354960.toInt(),
            linearEnd = 0xFF273749.toInt(),
            highlightOrb = 0xFF486280.toInt(),
            deepOrb = 0xFF1D2937.toInt(),
            flatSwatch = 0xFF314358.toInt(),
        ),
        CeramicGlazeSpec(
            id = "smoke_lavender",
            linearStart = 0xFF463E5E.toInt(),
            linearEnd = 0xFF342E47.toInt(),
            highlightOrb = 0xFF5E547E.toInt(),
            deepOrb = 0xFF272236.toInt(),
            flatSwatch = 0xFF413A57.toInt(),
        ),
    )

    fun glazeAt(paletteIndex: Int, dark: Boolean): CeramicGlazeSpec {
        val list = if (dark) DARK_GLAZES else LIGHT_GLAZES
        return list[Math.floorMod(paletteIndex, list.size)]
    }

    fun assign(count: Int, windowSize: Int = DEFAULT_WINDOW_SIZE): List<Int> {
        if (count <= 0) return emptyList()
        val effectiveWindow = windowSize.coerceIn(1, PALETTE_COUNT)
        val assigned = ArrayList<Int>(count)
        for (i in 0 until count) {
            val recentStart = (i - (effectiveWindow - 1)).coerceAtLeast(0)
            val forbidden = assigned.subList(recentStart, i).toSet()
            val preferred = i % PALETTE_COUNT
            val picked = if (preferred !in forbidden) {
                preferred
            } else {
                (0 until PALETTE_COUNT).first { it !in forbidden }
            }
            assigned += picked
        }
        return assigned
    }

    fun assignForBatches(batchIds: List<String>, windowSize: Int = DEFAULT_WINDOW_SIZE): List<Int> =
        assign(batchIds.size, windowSize)
}

/**
 * 5-step offline flavor note sanitizer scoped exclusively to「今日豆单」.
 * Never alters BeanArchivePresentation.splitFlavorPills behavior in the bean archive.
 */
internal object BeanFlavorSanitizer {
    private val ANCHOR_REGEX = Regex(
        """(?:参考风味|风味描述|风味笔记|杯测风味|品鉴风味|风味|tasting\s*notes?|flavour\s*notes?|flavor\s*notes?|notes?)\s*[:：]""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_STOP_REGEX = Regex(
        """(?:^|[\s。；;，,、·|])(?:推荐|建议|实测|适合|注意)""",
    )

    private val PAREN_META_NOISE_REGEX = Regex(
        """(?:具体以|仅供参考|以袋身|以实物|标签为准|袋身标签|官方|标签|英文|日晒|水洗|蜜处理|厌氧|发酵|烘焙|浅烘|中烘|深烘|全能|omni|light|medium|dark|washed|natural|honey|anaerobic|espresso|soe|sob|拼配|意式|手冲|熟豆|阿拉比卡|arabica|海拔|处理站|处理法|产区|庄园|℃|°c|bar|ml|\d+g|%)""",
        RegexOption.IGNORE_CASE,
    )

    private val DELIMITERS_REGEX = Regex("""[·•、,，;；/|+｜\n。]+""")
    private val EDGE_PUNCT_REGEX = Regex("""^[•·\-–—~*#【】\[\]()（）《》"'「」『』:：。.!！?？\s]+|[•·\-–—~*#【】\[\]()（）《》"'「」『』:：。.!！?？\s]+$""")
    private val LEADING_LABEL_REGEX = Regex("""^(?:参考风味|风味描述|风味|口感|带有|伴有|伴随)[:：\s]*""")
    private val CJK_REGEX = Regex("""[\u4e00-\u9fff]""")
    private val PURE_NUMBER_OR_SYMBOL_REGEX = Regex("""^[\d\s.%+\-–—/#()（）℃°a-zA-Z]{0,4}$""")

    private val TOKEN_NOISE_REGEX = Regex(
        """(?:100%|阿拉比卡|arabica|意式咖啡|咖啡熟豆|熟豆|烘焙|omni|全能|处理站|处理法|\bsoe\b|\bsob\b|拼配|\bblend\b|意式浓缩|手冲|批次|袋身|标签|为准|仅供参考|海拔|℃|°c|\bbar\b|\bml\b|\bmcp\b|factory-|实测|推荐|建议|适合|注意)""",
        RegexOption.IGNORE_CASE,
    )

    private val PURE_PROCESS_TOKEN_REGEX = Regex(
        """^(?:厌氧|双重厌氧|红酒|黑|红|黄|白)?(?:日晒|水洗|蜜处理|湿刨|厌氧发酵|自然日晒|natural|washed|honey|anaerobic)(?:处理)?$""",
        RegexOption.IGNORE_CASE,
    )

    private val KNOWN_VARIETY_TOKENS = setOf(
        "瑰夏", "艺伎", "艺妓", "geisha", "gesha",
        "波旁", "bourbon", "粉红波旁", "pink bourbon", "黄波旁", "红波旁",
        "铁皮卡", "铁毕卡", "typica",
        "卡杜拉", "caturra", "卡杜艾", "catuai", "卡蒂姆", "catimor",
        "帕卡马拉", "pacamara", "帕卡斯", "pacas",
        "sl28", "sl34", "原生种", "heirloom", "本地原生种",
        "西达摩", "耶加雪菲", "埃塞俄比亚", "埃塞", "哥伦比亚", "巴拿马", "肯尼亚", "曼特宁", "蓝山",
    )

    fun sanitize(raw: String?, structuredVariety: String = ""): List<String> {
        val normalized = raw
            .orEmpty()
            .replace('\u3000', ' ')
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return emptyList()

        // Step 1: Take right side of FIRST flavor anchor and truncate before advice/brewing markers.
        val firstAnchor = ANCHOR_REGEX.find(normalized)
        var working = if (firstAnchor != null) {
            normalized.substring(firstAnchor.range.last + 1).trim()
        } else {
            normalized
        }
        val stopMatch = TRAILING_STOP_REGEX.find(working)
        if (stopMatch != null) {
            working = working.substring(0, stopMatch.range.first).trim()
        }
        if (working.isEmpty()) return emptyList()

        // Step 2: Parenthesis-aware cleaning (strip disclaimers & roast/process notes; expand pure flavor sub-items).
        working = processParentheses(working)

        // Step 3: Split by standard delimiters + CJK word whitespace splitting.
        val rawTokens = mutableListOf<String>()
        for (segment in working.split(DELIMITERS_REGEX)) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.contains(' ') && CJK_REGEX.containsMatchIn(trimmed)) {
                val parts = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val cjkParts = parts.count { CJK_REGEX.containsMatchIn(it) }
                if (parts.size >= 2 && cjkParts >= 2) {
                    rawTokens.addAll(parts)
                } else {
                    rawTokens.add(trimmed)
                }
            } else {
                rawTokens.add(trimmed)
            }
        }

        // Step 4: Strip redundant prefixes/punctuation and reject empty, noisy, or overlong non-flavor sentences.
        val cleaned = mutableListOf<String>()
        val seenKeys = LinkedHashSet<String>()
        for (rawToken in rawTokens) {
            val stripped = rawToken
                .replace(EDGE_PUNCT_REGEX, "")
                .replace(LEADING_LABEL_REGEX, "")
                .replace(EDGE_PUNCT_REGEX, "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (stripped.isEmpty()) continue
            val hasCjk = CJK_REGEX.containsMatchIn(stripped)
            if (hasCjk && stripped.length > 14) continue
            if (!hasCjk && stripped.length > 26) continue
            if (!hasCjk && PURE_NUMBER_OR_SYMBOL_REGEX.matches(stripped) && stripped.none { it.isLetter() }) continue
            if (stripped.contains('：') || stripped.contains(':') || stripped.contains('。')) continue
            if (TOKEN_NOISE_REGEX.containsMatchIn(stripped) || PURE_PROCESS_TOKEN_REGEX.matches(stripped)) continue
            val dedupeKey = stripped.lowercase(Locale.ROOT)
            if (seenKeys.add(dedupeKey)) {
                cleaned += stripped
            }
        }

        if (cleaned.isEmpty()) return emptyList()

        // Step 5: Remove variety words ONLY when structured variety is non-empty OR >= 2 non-variety flavors exist.
        val structuredVarietyTokens = extractVarietyTokens(structuredVariety)
        fun isVarietyToken(token: String): Boolean {
            val key = token.lowercase(Locale.ROOT)
            if (key in KNOWN_VARIETY_TOKENS) return true
            if (structuredVarietyTokens.any { it == key }) return true
            return false
        }

        val nonVarietyCount = cleaned.count { !isVarietyToken(it) }
        val shouldDedupeVariety = structuredVariety.isNotBlank() || nonVarietyCount >= 2
        return if (shouldDedupeVariety) {
            cleaned.filterNot { isVarietyToken(it) }
        } else {
            cleaned
        }
    }

    private fun processParentheses(input: String): String {
        val sb = StringBuilder(input.length + 8)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '(' || ch == '（') {
                val closeIdx = findMatchingClose(input, i)
                val inner = if (closeIdx >= 0) {
                    input.substring(i + 1, closeIdx).trim()
                } else {
                    // Unclosed trailing parenthesis (e.g. "香槟（厌氧日晒、中度烘焙")
                    input.substring(i + 1).trim()
                }
                val isNoise = inner.isEmpty() ||
                    PAREN_META_NOISE_REGEX.containsMatchIn(inner) ||
                    inner.length > 24
                if (!isNoise) {
                    sb.append('、').append(inner).append('、')
                } else {
                    sb.append('、')
                }
                i = if (closeIdx >= 0) closeIdx + 1 else input.length
            } else if (ch == ')' || ch == '）') {
                sb.append('、')
                i++
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun findMatchingClose(text: String, openIndex: Int): Int {
        var depth = 0
        for (idx in openIndex until text.length) {
            when (text[idx]) {
                '(', '（' -> depth++
                ')', '）' -> {
                    depth--
                    if (depth == 0) return idx
                }
            }
        }
        return -1
    }

    private fun extractVarietyTokens(variety: String): Set<String> {
        if (variety.isBlank()) return emptySet()
        return variety
            .split(Regex("""[\s·•、,，/()（）]+"""))
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }
            .toSet()
    }
}

/**
 * Detail-overlay note filter for「今日豆单」.
 * - Main cards never render raw remark/brewNotes.
 * - Detail overlay strips machine/curve/MCP technical logs while preserving altitude and sensory %.
 * - Parses official sensory bars (e.g. Sinloy) into clean horizontal micro-chips.
 */
internal object BeanNoteFilter {
    data class SensoryChip(
        val label: String,
        val value: String,
    )

    data class FilteredNote(
        val sensoryChips: List<SensoryChip>,
        val cleanText: String,
    ) {
        val isEmpty: Boolean get() = sensoryChips.isEmpty() && cleanText.isEmpty()
    }

    private val SENSORY_HEADER_REGEX = Regex("""【\s*(?:官方)?感官(?:条|评分|评估|描述)?\s*】""")
    private val SENSORY_ITEM_REGEX = Regex(
        """(甜度|香气|醇厚度|酸度|苦度|余韵|顺滑度|均衡度|平衡感|风味强度|洁净度|甜感|质感)\s*[:：]?\s*([^\s·•,，;；|（）()…]+(?:\s*[（(][^）)]*[）)])?)""",
    )

    private val TECH_LOG_REGEX = Regex(
        """(?:factory-v\d+-\d+|defaultCurveId|curveId|batchId|beanId|\bMCP\b|平板详情页|默认绑定|暂未开放|直接写入|对应今日萃取曲线|萃取曲线|预浸泡|峰值压力|出液|压力控制|流速控制|实测|上限\s*\d+\s*ml|\d+(?:\.\d+)?\s*(?:℃|°C|bar\b|ml\b|g/s|ml/s)|\d+(?:\.\d+)?s\s*/\s*\d+(?:\.\d+)?g|20\d{2}-\d{2}-\d{2}\s+\d{2}:\d{2})""",
        RegexOption.IGNORE_CASE,
    )

    fun filter(raw: String?, maxChars: Int = TodayBeanMenuLogic.MAX_DETAIL_STORY_CHARS): FilteredNote {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return FilteredNote(emptyList(), "")

        val chips = mutableListOf<SensoryChip>()
        val seenLabels = LinkedHashSet<String>()
        val remainingLines = mutableListOf<String>()

        val paragraphs = trimmed.replace('\r', '\n').split('\n')
        for (para in paragraphs) {
            val line = para.trim()
            if (line.isEmpty()) continue

            val hasSensoryHeader = SENSORY_HEADER_REGEX.containsMatchIn(line)
            val matches = SENSORY_ITEM_REGEX.findAll(line).toList()
            if (matches.size >= 2 || (hasSensoryHeader && matches.isNotEmpty())) {
                for (m in matches) {
                    val label = m.groupValues[1].trim()
                    val rawVal = m.groupValues[2].trim()
                    val cleanVal = formatSensoryValue(rawVal)
                    if (label.isNotEmpty() && cleanVal.isNotEmpty() && seenLabels.add(label)) {
                        chips += SensoryChip(label, cleanVal)
                    }
                }
                // Check if any non-sensory clean prose follows after a period/semicolon
                val strippedSensory = line
                    .replace(SENSORY_HEADER_REGEX, "")
                    .replace(SENSORY_ITEM_REGEX, "")
                    .replace(Regex("""[·•,，;；|…\s]+"""), " ")
                    .trim()
                if (strippedSensory.length >= 6 && !TECH_LOG_REGEX.containsMatchIn(strippedSensory)) {
                    remainingLines += strippedSensory
                }
                continue
            }

            // Split sentence-by-sentence so altitude / tasting prose survives alongside stripped tech logs
            val clauses = line.split(Regex("""(?<=[。；;！!？?])"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val cleanClauses = clauses.filterNot { clause ->
                TECH_LOG_REGEX.containsMatchIn(clause) ||
                    clause.startsWith("注：") && clause.contains("默认")
            }
            if (cleanClauses.isNotEmpty()) {
                remainingLines += cleanClauses.joinToString("")
            }
        }

        val joined = remainingLines.joinToString("\n").trim()
        val capped = if (joined.length <= maxChars) {
            joined
        } else {
            joined.take(maxChars).trimEnd() + "…"
        }
        return FilteredNote(sensoryChips = chips, cleanText = capped)
    }

    private fun formatSensoryValue(raw: String): String {
        val openIdx = raw.indexOfAny(charArrayOf('（', '('))
        if (openIdx < 0) return raw.trim()
        val main = raw.substring(0, openIdx).trim()
        val paren = raw.substring(openIdx + 1)
            .trimEnd('）', ')', ' ')
            .trim()
        return listOf(main, paren).filter { it.isNotEmpty() }.joinToString(" ")
    }
}

/**
 * Display-safe tasting model for「今日豆单」v8.
 * Strictly excludes inventory/back-office values (balanceMg, defaultDoseMg, priceCents,
 * lotCode, curve display name) from presentation. Only [defaultCurveId] is retained solely as an
 * opaque Intent extra for launching BeanPreparationActivity; [grindRecommendation] and
 * [latestNextAdjustment] carry barista reference grind info (card visibility toggleable in Manage).
 */
internal data class TodayBeanMenuItem(
    val batchId: String,
    val beanId: String,
    val displayName: String,
    val cardTitle: String,
    val roaster: String,
    val brewStyleCode: String,
    val daysSinceRoast: Int?,
    val phase: BeanMetadataStore.BeanPhase,
    val isLastCup: Boolean,
    val flavorPills: List<String>,
    val rawFlavorNotes: String,
    val story: String,
    val filteredNote: BeanNoteFilter.FilteredNote,
    val country: String,
    val region: String,
    val farm: String,
    val altitude: String,
    val process: String,
    val variety: String,
    val roastLevel: String,
    val roastLevelIndex: Int,
    val roastScaleSpec: RoastScaleSpec?,
    val agtron: Int?,
    val defaultCurveId: String?,
    val pinned: Boolean,
    val effectiveRoastedOn: LocalDate?,
    val effectiveOpenedOn: LocalDate?,
    val inventoryOrder: Int,
    val rescuedCountry: String = "",
    val rescuedRegion: String = "",
    val rescuedProcess: String = "",
    val rescuedRoastLevel: String = "",
    val batchVersionTag: String = "",
    val storageStatus: String = BeanMetadataStore.STATUS_STOCK,
    val grindRecommendation: BeanGrindRecommendation.Result? = null,
    val latestNextAdjustment: String? = null,
) {
    val hasMenuPhase: Boolean
        get() = daysSinceRoast != null && phase in MENU_VISIBLE_PHASES

    val isHoldBatch: Boolean
        get() = TodayBeanMenuLogic.isHoldStatus(storageStatus)

    val effectiveCountry: String get() = country.ifEmpty { rescuedCountry }
    val effectiveRegion: String get() = region.ifEmpty { rescuedRegion }
    val effectiveProcess: String get() = process.ifEmpty { rescuedProcess }
    val effectiveRoastLevel: String get() = roastLevel.ifEmpty { rescuedRoastLevel }

    val originSummary: String
        get() = TodayBeanMenuLogic.formatOriginSummary(effectiveCountry, effectiveRegion, farm)

    val terroirLine: String
        get() = TodayBeanMenuLogic.formatTerroirLine(effectiveCountry, effectiveRegion, farm, effectiveProcess, variety)

    val conciseTerroirLine: String
        get() = TodayBeanMenuLogic.formatConciseCardTerroir(effectiveCountry, effectiveRegion, effectiveProcess, variety)

    val originAndAltitude: String
        get() = TodayBeanMenuLogic.formatOriginAltitude(effectiveCountry, effectiveRegion, farm, altitude)

    val detailStory: String
        get() = filteredNote.cleanText

    val coverBottomBadge: TodayBeanMenuLogic.CoverBottomBadge
        get() = TodayBeanMenuLogic.coverBottomBadge(this)

    val eyebrowKind: TodayBeanMenuLogic.EyebrowKind
        get() = TodayBeanMenuLogic.deriveEyebrowKind(displayName, brewStyleCode, effectiveProcess, rawFlavorNotes)

    val quietProfileKind: TodayBeanMenuLogic.QuietProfileKind
        get() = TodayBeanMenuLogic.deriveQuietProfileKind(displayName, brewStyleCode)

    fun dotMatrixBadge(displayIndexOneBased: Int): String =
        TodayBeanMenuLogic.formatDotMatrixBadge(daysSinceRoast, displayIndexOneBased)

    fun slotNumberLabel(displayIndexOneBased: Int): String {
        val index = displayIndexOneBased.coerceIn(1, 99)
        return if (index < 10) "NO.0$index" else "NO.$index"
    }

    companion object {
        val MENU_VISIBLE_PHASES = setOf(
            BeanMetadataStore.BeanPhase.RESTING,
            BeanMetadataStore.BeanPhase.PEAK,
            BeanMetadataStore.BeanPhase.DECLINE,
        )
    }
}

internal data class TodayBeanMenuCatalog(
    val eligibleItems: List<TodayBeanMenuItem>,
    val visibleItems: List<TodayBeanMenuItem>,
    val holdItems: List<TodayBeanMenuItem> = emptyList(),
)

/** Pure-JVM filtering, sorting, scarcity badge, title/spec derivation and formatting logic for「今日豆单」. */
internal object TodayBeanMenuLogic {
    const val DEFAULT_DOSE_MG = 18_000L
    const val MAX_CARD_FLAVOR_CHIPS = 5
    const val MAX_DETAIL_STORY_CHARS = 300

    enum class PhaseRowVisibility {
        VISIBLE,
        INVISIBLE_PLACEHOLDER,
        GONE,
    }

    enum class CardGrindRowVisibility {
        VISIBLE,
        INVISIBLE_PLACEHOLDER,
        GONE,
    }

    enum class CoverBottomBadge {
        LAST_CUP,
        RESTING,
        PEAK,
        DECLINE,
        ON_BAR,
    }

    enum class EyebrowKind {
        SINGLE_ORIGIN_ESP,
        SINGLE_ORIGIN_HAND,
        SINGLE_ORIGIN_OMNI,
        SEASONAL_ESP,
        SEASONAL_HAND,
        SEASONAL_LOT,
        CUSTOM_NATURAL,
        CUSTOM_LOT,
        ESPRESSO_BLEND,
        BLEND,
        BAR_SELECTION,
    }

    enum class QuietProfileKind {
        CLASSIC_ESPRESSO_BLEND,
        CLASSIC_ESPRESSO,
        SPECIALTY_POUR_OVER,
        OMNI_PROFILE,
        BAR_SELECTION,
    }

    data class RescuedMetadata(
        val country: String = "",
        val region: String = "",
        val process: String = "",
        val roastLevel: String = "",
        val batchVersionTag: String = "",
    )

    /**
     * Cover bottom-right single-line badge priority:
     * Scarcity `LAST_CUP` overrides status capsule so the bottom row never double-stacks.
     */
    fun coverBottomBadge(item: TodayBeanMenuItem): CoverBottomBadge = when {
        item.isLastCup -> CoverBottomBadge.LAST_CUP
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.RESTING -> CoverBottomBadge.RESTING
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.PEAK -> CoverBottomBadge.PEAK
        item.hasMenuPhase && item.phase == BeanMetadataStore.BeanPhase.DECLINE -> CoverBottomBadge.DECLINE
        else -> CoverBottomBadge.ON_BAR
    }

    fun phaseRowVisibility(hasMenuPhase: Boolean, reserveBaselineSpace: Boolean): PhaseRowVisibility = when {
        hasMenuPhase -> PhaseRowVisibility.VISIBLE
        reserveBaselineSpace -> PhaseRowVisibility.INVISIBLE_PLACEHOLDER
        else -> PhaseRowVisibility.GONE
    }

    fun cardGrindRowVisibility(
        showCardGrind: Boolean,
        hasGrind: Boolean,
        reserveBaselineSpace: Boolean,
    ): CardGrindRowVisibility = when {
        !showCardGrind -> CardGrindRowVisibility.GONE
        hasGrind -> CardGrindRowVisibility.VISIBLE
        reserveBaselineSpace -> CardGrindRowVisibility.INVISIBLE_PLACEHOLDER
        else -> CardGrindRowVisibility.GONE
    }

    data class BatchSource(
        val balance: BatchBalance,
        val beanMeta: BeanMetadataStore.Metadata,
        val batchMeta: BeanMetadataStore.BatchMetadata,
        val resolvedDefaultCurveId: String? = null,
        val grindRecommendation: BeanGrindRecommendation.Result? = null,
        val latestNextAdjustment: String? = null,
    )

    sealed interface BrewReturnAction {
        data object StayOnMenu : BrewReturnAction
        data class OpenExtraction(val curveId: String?) : BrewReturnAction
    }

    /**
     * Resolves what Today's Bean Menu should do after returning from BeanPreparationActivity.
     * Any confirmed preparation (RESULT_OK) proceeds directly to Extraction — carrying the
     * selected/default curve when present, or keeping the current curve when null.
     */
    fun resolveBrewReturnAction(
        resultCode: Int,
        okResultCode: Int,
        returnedCurveId: String?,
    ): BrewReturnAction {
        if (resultCode != okResultCode) return BrewReturnAction.StayOnMenu
        return BrewReturnAction.OpenExtraction(
            curveId = returnedCurveId?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    fun isHoldStatus(storageStatus: String): Boolean =
        storageStatus == BeanMetadataStore.STATUS_TRANSIT ||
            storageStatus == BeanMetadataStore.STATUS_FROZEN

    fun isHoldOnShelf(
        balanceMg: Long,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): Boolean {
        if (batchMeta.deleted) return false
        if (balanceMg <= 0L) return false
        val status = BeanMetadataStore.effectiveStorageStatus(batchMeta)
        return isHoldStatus(status)
    }

    fun isEligibleOnShelf(
        balanceMg: Long,
        batchMeta: BeanMetadataStore.BatchMetadata,
    ): Boolean {
        if (batchMeta.deleted) return false
        if (batchMeta.archived) return false
        if (balanceMg <= 0L) return false
        val status = BeanMetadataStore.effectiveStorageStatus(batchMeta)
        if (status == BeanMetadataStore.STATUS_DONE) return false
        if (isHoldStatus(status)) return false
        return true
    }

    /** Concise single-line subtitle for the barista Manage dialog to distinguish same-name batches. */
    fun formatManageBatchSubtitle(
        batchLabel: String,
        daysSinceRoast: Int?,
        statusOrPhaseLabel: String?,
        remainingGramsLabel: String? = null,
    ): String {
        val parts = mutableListOf<String>()
        batchLabel.trim().takeIf { it.isNotEmpty() }?.let { parts += it }
        daysSinceRoast?.takeIf { it >= 0 }?.let { parts += "D+${it.coerceAtMost(999)}" }
        statusOrPhaseLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        remainingGramsLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        return parts.joinToString(" · ")
    }

    /**
     * Scarcity indicator: shown when balance is positive and strictly below 2x estimated dose
     * (defaults to 18g/cup => 36,000mg threshold). Never exposes remaining grams or cup counts.
     */
    fun isLastCup(balanceMg: Long, defaultDoseMg: Long?): Boolean {
        if (balanceMg <= 0L) return false
        val thresholdDoseMg = defaultDoseMg?.takeIf { it > 0L } ?: DEFAULT_DOSE_MG
        return balanceMg < thresholdDoseMg * 2L
    }

    fun formatDotMatrixBadge(daysSinceRoast: Int?, displayIndexOneBased: Int): String {
        if (daysSinceRoast != null && daysSinceRoast >= 0) {
            val capped = daysSinceRoast.coerceAtMost(999)
            return if (capped < 10) "D+0$capped" else "D+$capped"
        }
        val index = displayIndexOneBased.coerceIn(1, 99)
        return if (index < 10) "0$index" else index.toString()
    }

    private val BILINGUAL_COUNTRY_PAIRS = listOf(
        "ethiopia" to listOf("埃塞俄比亚", "埃塞"),
        "colombia" to listOf("哥伦比亚"),
        "panama" to listOf("巴拿马"),
        "kenya" to listOf("肯尼亚"),
        "brazil" to listOf("巴西"),
        "guatemala" to listOf("危地马拉"),
        "costa" to listOf("哥斯达黎加"),
        "yunnan" to listOf("云南"),
        "rwanda" to listOf("卢旺达"),
        "indonesia" to listOf("印尼", "印度尼西亚"),
    )

    private val BILINGUAL_REGION_PAIRS = listOf(
        "sidamo" to "西达摩",
        "sidama" to "西达摩",
        "yirgacheffe" to "耶加雪菲",
        "guji" to "古吉",
        "huila" to "慧兰",
        "boquete" to "波奎特",
        "antigua" to "安提瓜",
    )

    private val CJK_CHAR_REGEX = Regex("""[\u4e00-\u9fff]""")

    /**
     * Produces a crisp single-line main card title by stripping duplicated roaster prefixes,
     * deduplicating bilingual country/region/repeated Latin segments, and tidying separators.
     * The full original [fullName] is always preserved for the detail overlay.
     */
    fun cleanCardTitle(fullName: String, roaster: String): String {
        var title = fullName.trim().replace(Regex("\\s+"), " ")
        if (title.isEmpty()) return ""

        // 1. Strip duplicated leading roaster tokens when a meaningful name remains.
        if (roaster.isNotBlank()) {
            val roasterTokens = buildList {
                add(roaster.trim())
                roaster.split(Regex("""[\s×x·•/|&]+"""))
                    .map { it.trim() }
                    .filter { it.length >= 2 }
                    .forEach { add(it) }
            }.distinctBy { it.lowercase(Locale.ROOT) }
                .sortedByDescending { it.length }

            var stripped = title
            var changed = true
            while (changed) {
                changed = false
                for (tok in roasterTokens) {
                    if (stripped.startsWith(tok, ignoreCase = true) && stripped.length > tok.length) {
                        val after = stripped.substring(tok.length)
                        val sepMatch = Regex("""^[\s·•\-/|]+""").find(after)
                        if (sepMatch != null) {
                            val candidate = after.substring(sepMatch.range.last + 1).trim()
                            if (candidate.length >= 2) {
                                stripped = candidate
                                changed = true
                                break
                            }
                        }
                    }
                }
            }
            title = stripped
        }

        // 2. Deduplicate bilingual origin/region pairs & repeated Latin tokens.
        val tokens = title.split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        if (tokens.size >= 3) {
            val lowerTokens = tokens.map { it.lowercase(Locale.ROOT) }
            val toDrop = HashSet<Int>()

            for ((en, zhList) in BILINGUAL_COUNTRY_PAIRS) {
                val enIdx = lowerTokens.indexOfFirst { it == en }
                val zhIdx = tokens.indexOfFirst { tok -> zhList.any { tok == it } }
                if (enIdx >= 0 && zhIdx >= 0) {
                    toDrop.add(zhIdx)
                }
            }
            for ((en, zh) in BILINGUAL_REGION_PAIRS) {
                val enIdx = lowerTokens.indexOfFirst { it == en }
                val zhIdx = tokens.indexOfFirst { it == zh }
                if (enIdx >= 0 && zhIdx >= 0) {
                    toDrop.add(enIdx)
                }
            }
            val seenLatin = HashSet<String>()
            tokens.forEachIndexed { idx, tok ->
                if (idx !in toDrop && !CJK_CHAR_REGEX.containsMatchIn(tok) && tok.length >= 2) {
                    val key = tok.lowercase(Locale.ROOT)
                    if (!seenLatin.add(key)) {
                        toDrop.add(idx)
                    }
                }
            }
            if (toDrop.isNotEmpty()) {
                val kept = tokens.filterIndexed { idx, _ -> idx !in toDrop }
                if (kept.isNotEmpty()) {
                    // Join Latin prefix + " · " + trailing CJK region when bilingual collapse happened
                    val sb = StringBuilder()
                    kept.forEachIndexed { idx, tok ->
                        if (idx > 0) {
                            val prev = kept[idx - 1]
                            val prevLatin = !CJK_CHAR_REGEX.containsMatchIn(prev)
                            val currCjk = CJK_CHAR_REGEX.containsMatchIn(tok)
                            val droppedBetween = toDrop.any { it in 1 until tokens.size }
                            if (prevLatin && currCjk && droppedBetween) {
                                sb.append(" · ")
                            } else {
                                sb.append(' ')
                            }
                        }
                        sb.append(tok)
                    }
                    title = sb.toString()
                }
            }
        }

        // 3. Tidy CJK hyphenated custom titles (e.g. "阿贝果娜定制日晒-查老师定制" -> "阿贝果娜日晒 · 查老师定制")
        val dashIdx = title.indexOf('-')
        if (dashIdx > 0 && dashIdx < title.lastIndex &&
            CJK_CHAR_REGEX.containsMatchIn(title.substring(0, dashIdx)) &&
            CJK_CHAR_REGEX.containsMatchIn(title.substring(dashIdx + 1))
        ) {
            var left = title.substring(0, dashIdx).trim()
            val right = title.substring(dashIdx + 1).trim()
            if (left.contains("定制") && right.contains("定制")) {
                left = left.replace("定制", "").trim()
            }
            if (left.isNotEmpty() && right.isNotEmpty()) {
                title = "$left · $right"
            }
        }

        return title.trim().ifEmpty { fullName.trim() }
    }

    fun deriveEyebrowKind(
        displayName: String,
        brewStyleCode: String,
        process: String,
        rawFlavorNotes: String,
    ): EyebrowKind {
        val combined = "$displayName $process $rawFlavorNotes"
        val lower = combined.lowercase(Locale.ROOT)
        val style = brewStyleCode.trim().uppercase(Locale.ROOT)
        if (lower.contains("blend") || combined.contains("拼配")) {
            return if (style == "ESP" || style.isEmpty()) EyebrowKind.ESPRESSO_BLEND else EyebrowKind.BLEND
        }
        if (combined.contains("季节") || combined.contains("限定") || lower.contains("seasonal") || lower.contains("limited")) {
            return when (style) {
                "ESP" -> EyebrowKind.SEASONAL_ESP
                "HAND" -> EyebrowKind.SEASONAL_HAND
                else -> EyebrowKind.SEASONAL_LOT
            }
        }
        if (combined.contains("定制") || lower.contains("custom") || lower.contains("private")) {
            return if (combined.contains("日晒") || lower.contains("natural")) {
                EyebrowKind.CUSTOM_NATURAL
            } else {
                EyebrowKind.CUSTOM_LOT
            }
        }
        return when (style) {
            "ESP" -> EyebrowKind.SINGLE_ORIGIN_ESP
            "HAND" -> EyebrowKind.SINGLE_ORIGIN_HAND
            "OMNI" -> EyebrowKind.SINGLE_ORIGIN_OMNI
            else -> EyebrowKind.BAR_SELECTION
        }
    }

    fun deriveQuietProfileKind(displayName: String, brewStyleCode: String): QuietProfileKind {
        val lower = displayName.lowercase(Locale.ROOT)
        if (lower.contains("blend") || displayName.contains("拼配")) {
            return QuietProfileKind.CLASSIC_ESPRESSO_BLEND
        }
        return when (brewStyleCode.trim().uppercase(Locale.ROOT)) {
            "ESP" -> QuietProfileKind.CLASSIC_ESPRESSO
            "HAND" -> QuietProfileKind.SPECIALTY_POUR_OVER
            "OMNI" -> QuietProfileKind.OMNI_PROFILE
            else -> QuietProfileKind.BAR_SELECTION
        }
    }

    private val RESCUE_COUNTRIES = listOf(
        "埃塞俄比亚" to listOf("埃塞俄比亚", "ethiopia", "埃塞"),
        "哥伦比亚" to listOf("哥伦比亚", "colombia"),
        "巴拿马" to listOf("巴拿马", "panama"),
        "肯尼亚" to listOf("肯尼亚", "kenya"),
        "巴西" to listOf("巴西", "brazil"),
        "危地马拉" to listOf("危地马拉", "guatemala"),
        "哥斯达黎加" to listOf("哥斯达黎加", "costa rica"),
        "云南" to listOf("云南", "yunnan"),
        "卢旺达" to listOf("卢旺达", "rwanda"),
        "洪都拉斯" to listOf("洪都拉斯", "honduras"),
        "萨尔瓦多" to listOf("萨尔瓦多", "el salvador"),
        "印尼" to listOf("印度尼西亚", "印尼", "indonesia"),
    )

    private val RESCUE_REGIONS = listOf(
        "西达摩" to listOf("西达摩", "sidamo", "sidama"),
        "耶加雪菲" to listOf("耶加雪菲", "yirgacheffe"),
        "古吉" to listOf("古吉", "guji"),
        "慧兰" to listOf("慧兰", "huila"),
        "波奎特" to listOf("波奎特", "boquete"),
        "安提瓜" to listOf("安提瓜", "antigua"),
    )

    private val RESCUE_PROCESSES = listOf(
        "厌氧日晒" to listOf("厌氧日晒", "anaerobic natural"),
        "厌氧水洗" to listOf("厌氧水洗", "anaerobic washed"),
        "厌氧蜜处理" to listOf("厌氧蜜处理", "anaerobic honey"),
        "双重厌氧" to listOf("双重厌氧", "double anaerobic"),
        "红酒日晒" to listOf("红酒日晒", "wine natural"),
        "二氧化碳浸渍" to listOf("二氧化碳浸渍", "carbonic maceration"),
        "黑蜜" to listOf("黑蜜", "black honey"),
        "红蜜" to listOf("红蜜", "red honey"),
        "黄蜜" to listOf("黄蜜", "yellow honey"),
        "白蜜" to listOf("白蜜", "white honey"),
        "蜜处理" to listOf("蜜处理", "honey process"),
        "湿刨" to listOf("湿刨", "wet hulled"),
        "日晒" to listOf("日晒", "natural"),
        "水洗" to listOf("水洗", "washed"),
    )

    private val RESCUE_ROASTS = listOf(
        "Omni 全能烘焙" to listOf("omni全能烘焙", "omni 全能烘焙", "全能烘焙", "omni"),
        "超深烘焙" to listOf("超深烘焙", "超深烘", "extra dark"),
        "中浅烘焙" to listOf("中浅烘焙", "中浅烘", "light-medium", "medium-light"),
        "中深烘焙" to listOf("中深烘焙", "中深烘", "medium-dark"),
        "浅度烘焙" to listOf("浅度烘焙", "浅烘焙", "浅烘"),
        "中度烘焙" to listOf("中度烘焙", "中烘焙", "中烘"),
        "深度烘焙" to listOf("深度烘焙", "深烘焙", "深烘"),
    )

    private val BATCH_VERSION_REGEX = Regex("""\b(V\.\d+(?:\.\d+)?|V\d+|No\.\d+)\b""", RegexOption.IGNORE_CASE)

    fun extractRescuedMetadata(
        displayName: String,
        rawFlavorNotes: String,
        structuredCountry: String,
        structuredRegion: String,
        structuredProcess: String,
        structuredRoastLevel: String,
    ): RescuedMetadata {
        val text = "$displayName $rawFlavorNotes"
        val lower = text.lowercase(Locale.ROOT)

        val rescuedCountry = if (structuredCountry.isBlank()) {
            RESCUE_COUNTRIES.firstOrNull { (_, keys) -> keys.any { lower.contains(it) } }?.first.orEmpty()
        } else {
            ""
        }
        val rescuedRegion = if (structuredRegion.isBlank()) {
            RESCUE_REGIONS.firstOrNull { (_, keys) -> keys.any { lower.contains(it) } }?.first.orEmpty()
        } else {
            ""
        }
        val rescuedProcess = if (structuredProcess.isBlank()) {
            RESCUE_PROCESSES.firstOrNull { (_, keys) -> keys.any { lower.contains(it) } }?.first.orEmpty()
        } else {
            ""
        }
        val rescuedRoast = if (structuredRoastLevel.isBlank()) {
            RESCUE_ROASTS.firstOrNull { (_, keys) -> keys.any { lower.contains(it) } }?.first.orEmpty()
        } else {
            ""
        }
        val versionTag = BATCH_VERSION_REGEX.find(displayName)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT).orEmpty()
        return RescuedMetadata(
            country = rescuedCountry,
            region = rescuedRegion,
            process = rescuedProcess,
            roastLevel = rescuedRoast,
            batchVersionTag = versionTag,
        )
    }

    fun formatOriginSummary(country: String, region: String, farm: String): String =
        listOf(country, region, farm)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(" · ")

    fun formatTerroirLine(
        country: String,
        region: String,
        farm: String,
        process: String,
        variety: String,
    ): String {
        val origin = formatOriginSummary(country, region, farm)
        return listOf(origin, process.trim(), variety.trim())
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(" · ")
    }

    /**
     * Concise single-line terroir for the main card spec plaque:
     * keeps country + concise region token + process/variety (stripping parenthetical Latin variety glosses).
     */
    fun formatConciseCardTerroir(
        country: String,
        region: String,
        process: String,
        variety: String,
    ): String {
        val c = country.trim()
        val shortRegion = region.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        val p = process.trim()
        val shortVariety = variety.trim().replace(Regex("""\s*[（(][^）)]*[）)]"""), "").trim()
        val parts = mutableListOf<String>()
        if (c.isNotEmpty()) parts += c
        if (shortRegion.isNotEmpty() && shortRegion != c) parts += shortRegion
        if (p.isNotEmpty()) {
            parts += p
        } else if (shortVariety.isNotEmpty()) {
            parts += shortVariety
        }
        return parts.distinct().joinToString(" · ")
    }

    fun formatOriginAltitude(
        country: String,
        region: String,
        farm: String,
        altitude: String,
    ): String {
        val origin = formatOriginSummary(country, region, farm)
        val alt = altitude.trim()
        return listOf(origin, alt).filter(String::isNotEmpty).joinToString(" ")
    }

    fun formatDetailStory(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= MAX_DETAIL_STORY_CHARS) return trimmed
        return trimmed.take(MAX_DETAIL_STORY_CHARS).trimEnd() + "…"
    }

    fun normalizeRoastDisplayText(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.equals("Omni全能烘焙", ignoreCase = true) || t.equals("Omni", ignoreCase = true)) {
            return "Omni 全能烘焙"
        }
        return t
    }

    fun buildCatalog(
        sources: List<BatchSource>,
        hiddenBatchIds: Set<String>,
        today: LocalDate = LocalDate.now(),
        shownHoldBatchIds: Set<String> = emptySet(),
    ): TodayBeanMenuCatalog {
        fun toMenuItem(index: Int, src: BatchSource, storageStatus: String): TodayBeanMenuItem {
            val batch = src.balance.batch
            val meta = src.beanMeta
            val batchMeta = src.batchMeta
            val effectiveRoastedOn = BeanMetadataStore.effectiveRoastedOn(batch, batchMeta)
            val effectiveOpenedOn = BeanMetadataStore.effectiveOpenedOn(batch, batchMeta)
            val daysSinceRoast = effectiveRoastedOn?.let { roasted ->
                val diff = ChronoUnit.DAYS.between(roasted, today)
                if (diff < 0L) null else diff.toInt()
            }
            val phaseInfo = BeanMetadataStore.beanPhase(batch, meta, batchMeta, today)
            val menuPhase = if (daysSinceRoast != null && phaseInfo.phase in TodayBeanMenuItem.MENU_VISIBLE_PHASES) {
                phaseInfo.phase
            } else {
                BeanMetadataStore.BeanPhase.UNKNOWN
            }
            val displayName = meta.displayName.trim().ifEmpty { batch.bean.name.trim() }
            val roaster = meta.roaster.trim()
            val rawFlavors = meta.flavorNotes.trim()
            val story = listOf(meta.brewNotes.trim(), batchMeta.remark.trim())
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("\n")
            val resolvedCurveId = src.resolvedDefaultCurveId?.takeIf(String::isNotBlank)
                ?: meta.defaultCurveId.takeIf(String::isNotBlank)
            val rescued = extractRescuedMetadata(
                displayName = displayName,
                rawFlavorNotes = rawFlavors,
                structuredCountry = meta.country.trim(),
                structuredRegion = meta.region.trim(),
                structuredProcess = meta.process.trim(),
                structuredRoastLevel = meta.roastLevel.trim(),
            )
            val effectiveRoast = meta.roastLevel.trim().ifEmpty { rescued.roastLevel }
            return TodayBeanMenuItem(
                batchId = batch.id,
                beanId = batch.bean.id,
                displayName = displayName,
                cardTitle = cleanCardTitle(displayName, roaster),
                roaster = roaster,
                brewStyleCode = meta.brewStyle.trim(),
                daysSinceRoast = daysSinceRoast,
                phase = menuPhase,
                isLastCup = isLastCup(src.balance.balanceMg, meta.defaultDoseMg),
                flavorPills = BeanFlavorSanitizer.sanitize(rawFlavors, meta.variety.trim()),
                rawFlavorNotes = rawFlavors,
                story = story,
                filteredNote = BeanNoteFilter.filter(story),
                country = meta.country.trim(),
                region = meta.region.trim(),
                farm = meta.farm.trim(),
                altitude = meta.altitude.trim(),
                process = meta.process.trim(),
                variety = meta.variety.trim(),
                roastLevel = meta.roastLevel.trim(),
                roastLevelIndex = BeanArchivePresentation.roastLevelIndex(effectiveRoast),
                roastScaleSpec = RoastScaleMicroView.parseSpec(effectiveRoast),
                agtron = meta.agtron,
                defaultCurveId = resolvedCurveId,
                pinned = meta.pinned,
                effectiveRoastedOn = effectiveRoastedOn,
                effectiveOpenedOn = effectiveOpenedOn,
                inventoryOrder = index,
                rescuedCountry = rescued.country,
                rescuedRegion = rescued.region,
                rescuedProcess = rescued.process,
                rescuedRoastLevel = rescued.roastLevel,
                batchVersionTag = rescued.batchVersionTag,
                storageStatus = storageStatus,
                grindRecommendation = src.grindRecommendation,
                latestNextAdjustment = src.latestNextAdjustment,
            )
        }

        val eligible = mutableListOf<TodayBeanMenuItem>()
        val hold = mutableListOf<TodayBeanMenuItem>()
        sources.forEachIndexed { index, src ->
            val storageStatus = BeanMetadataStore.effectiveStorageStatus(src.batchMeta)
            when {
                isEligibleOnShelf(src.balance.balanceMg, src.batchMeta) -> {
                    eligible += toMenuItem(index, src, storageStatus)
                }
                isHoldOnShelf(src.balance.balanceMg, src.batchMeta) -> {
                    hold += toMenuItem(index, src, storageStatus)
                }
            }
        }
        val sortedEligible = eligible.sortedWith(ITEM_COMPARATOR)
        val sortedHold = hold.sortedWith(ITEM_COMPARATOR)
        val visible = (
            sortedEligible.filterNot { it.batchId in hiddenBatchIds } +
                sortedHold.filter { it.batchId in shownHoldBatchIds }
            ).sortedWith(ITEM_COMPARATOR)
        return TodayBeanMenuCatalog(
            eligibleItems = sortedEligible,
            visibleItems = visible,
            holdItems = sortedHold,
        )
    }

    private fun recencyDate(item: TodayBeanMenuItem): LocalDate? {
        val opened = item.effectiveOpenedOn
        val roasted = item.effectiveRoastedOn
        return when {
            opened != null && roasted != null -> if (opened.isAfter(roasted)) opened else roasted
            opened != null -> opened
            else -> roasted
        }
    }

    private val ITEM_COMPARATOR = Comparator<TodayBeanMenuItem> { a, b ->
        if (a.pinned != b.pinned) return@Comparator if (a.pinned) -1 else 1
        val dateA = recencyDate(a)
        val dateB = recencyDate(b)
        when {
            dateA != null && dateB != null && dateA != dateB -> return@Comparator dateB.compareTo(dateA)
            dateA != null && dateB == null -> return@Comparator -1
            dateA == null && dateB != null -> return@Comparator 1
        }
        a.inventoryOrder.compareTo(b.inventoryOrder)
    }
}

/** Adaptive multi-viewport layout rules for 0 / 1 / 2 / 3 / 4 / 5+ beans and 3-tier font scales. */
internal object TodayBeanMenuLayoutPolicy {
    enum class Mode {
        EMPTY,
        PHONE_VERTICAL,
        TABLET_CENTERED_1,
        TABLET_PAIR_2,
        TABLET_TRIPLE_3,
        TABLET_QUAD_4,
        TABLET_CAROUSEL,
    }

    data class Spec(
        val mode: Mode,
        val isPhone: Boolean,
        val gapDp: Int,
        val cardMinWidthDp: Int,
        val cardMaxWidthDp: Int,
        val maxContainerWidthFraction: Float,
        val visibleCarouselCards: Float,
        val showCarouselHint: Boolean,
        val dotPitchSp: Float,
    )

    const val PHONE_MAX_WIDTH_DP = 599
    const val TABLET_FULL_MIN_WIDTH_DP = 720
    const val LARGE_FONT_THRESHOLD = 1.05f
    const val LARGE_FONT_DOT_PITCH_SCALE = 0.9f

    fun resolvedDotPitchSp(basePitchSp: Float, fontScale: Float): Float =
        if (fontScale > LARGE_FONT_THRESHOLD) basePitchSp * LARGE_FONT_DOT_PITCH_SCALE else basePitchSp

    fun resolve(widthDp: Int, itemCount: Int, fontScale: Float = 1.0f): Spec {
        if (itemCount <= 0) {
            return Spec(
                mode = Mode.EMPTY,
                isPhone = widthDp <= PHONE_MAX_WIDTH_DP,
                gapDp = 12,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 0f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(5.2f, fontScale),
            )
        }
        if (widthDp <= PHONE_MAX_WIDTH_DP) {
            return Spec(
                mode = Mode.PHONE_VERTICAL,
                isPhone = true,
                gapDp = 12,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 0f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(2.55f, fontScale),
            )
        }
        val mediumWindow = widthDp < TABLET_FULL_MIN_WIDTH_DP
        return when {
            itemCount == 1 -> Spec(
                mode = Mode.TABLET_CENTERED_1,
                isPhone = false,
                gapDp = 0,
                cardMinWidthDp = 360,
                cardMaxWidthDp = 440,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 1f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(4.0f, fontScale),
            )
            itemCount == 2 -> Spec(
                mode = Mode.TABLET_PAIR_2,
                isPhone = false,
                gapDp = if (mediumWindow) 16 else 20,
                cardMinWidthDp = if (mediumWindow) 250 else 280,
                cardMaxWidthDp = if (mediumWindow) 310 else 340,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 2f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(4.0f, fontScale),
            )
            !mediumWindow && itemCount == 3 -> Spec(
                mode = Mode.TABLET_TRIPLE_3,
                isPhone = false,
                gapDp = 16,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 0.94f,
                visibleCarouselCards = 3f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(3.55f, fontScale),
            )
            !mediumWindow && itemCount == 4 -> Spec(
                mode = Mode.TABLET_QUAD_4,
                isPhone = false,
                gapDp = 15,
                cardMinWidthDp = 0,
                cardMaxWidthDp = 0,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = 4f,
                showCarouselHint = false,
                dotPitchSp = resolvedDotPitchSp(3.55f, fontScale),
            )
            else -> Spec(
                mode = Mode.TABLET_CAROUSEL,
                isPhone = false,
                gapDp = 15,
                cardMinWidthDp = if (mediumWindow) 220 else 222,
                cardMaxWidthDp = 360,
                maxContainerWidthFraction = 1f,
                visibleCarouselCards = if (mediumWindow) 2.45f else 3.65f,
                showCarouselHint = true,
                dotPitchSp = resolvedDotPitchSp(3.55f, fontScale),
            )
        }
    }
}

/**
 * Pure-JVM state transition guard for waking into live extraction from「今日豆单」.
 * - Ignores an extraction that was already active when the menu opened (prevents spurious jump).
 * - Fires at most once on an IDLE -> ACTIVE transition per cycle, then re-arms once idle again.
 * - Defers passive manual shots to ThemedActivity's PassiveExtractionHostActivity when the
 *   manual presentation gate already owns that shot (avoiding duplicate Activity launches).
 */
internal class TodayMenuExtractionWakeupGuard {
    enum class Action {
        NONE,
        OPEN_MAIN_EXTRACTION,
    }

    private var initialized = false
    private var wasActive = false
    private var firedForCycle = false

    fun reset() {
        initialized = false
        wasActive = false
        firedForCycle = false
    }

    fun observe(
        shotActive: Boolean,
        manualShotActive: Boolean,
        manualGateActive: Boolean,
    ): Action {
        val activeNow = shotActive || manualShotActive
        if (!initialized) {
            initialized = true
            wasActive = activeNow
            firedForCycle = activeNow
            return Action.NONE
        }
        if (!activeNow) {
            wasActive = false
            firedForCycle = false
            return Action.NONE
        }
        val transitionedToActive = !wasActive
        wasActive = true
        if (!transitionedToActive || firedForCycle) {
            return Action.NONE
        }
        if (manualShotActive && !shotActive && manualGateActive) {
            firedForCycle = true
            return Action.NONE
        }
        firedForCycle = true
        return Action.OPEN_MAIN_EXTRACTION
    }
}

/** Subtle OLED burn-in pixel shift schedule: arms after 5 minutes, shifts ±1.5dp every 60s. */
internal object TodayMenuBurnInShift {
    const val INITIAL_DELAY_MS = 5L * 60L * 1000L
    const val STEP_INTERVAL_MS = 60L * 1000L
    const val ANIMATION_DURATION_MS = 1200L

    private val OFFSETS_DP = listOf(
        0f to 0f,
        1.5f to 0f,
        1.5f to 1.5f,
        -1.5f to 1.5f,
        -1.5f to -1.5f,
        0f to -1.5f,
    )

    fun offsetDp(stepIndex: Int): Pair<Float, Float> {
        val safe = Math.floorMod(stepIndex, OFFSETS_DP.size)
        return OFFSETS_DP[safe]
    }
}

/**
 * Top-to-bottom soft alpha gradient scrim for the photo-wallpaper top chrome bar.
 */
internal object TodayMenuChromeScrim {
    private val LIGHT_COLORS = intArrayOf(
        0xB8FFFFFF.toInt(),
        0x59FFFFFF,
        0x00FFFFFF,
    )
    private val DARK_COLORS = intArrayOf(
        0xC2000000.toInt(),
        0x5E000000,
        0x00000000,
    )

    fun colors(dark: Boolean): IntArray = (if (dark) DARK_COLORS else LIGHT_COLORS).copyOf()
}

/**
 * Full-screen zero-blur 3-zone vertical gradient scrim for photo wallpapers (v8).
 * Suppresses noisy background UI text at the top (0%..15%), lets the photo breathe in the middle (50%),
 * and anchors the bottom capsule progress rail cleanly (84%..100%) without RenderEffect blur.
 */
internal object TodayMenuWallpaperScrim {
    val POSITIONS = floatArrayOf(0f, 0.15f, 0.50f, 0.84f, 1.0f)

    // Dark wallpaper: rgba(10,10,12, 0.90 / 0.56 / 0.44 / 0.48 / 0.86)
    private val DARK_COLORS = intArrayOf(
        0xE60A0A0C.toInt(),
        0x8F0A0A0C.toInt(),
        0x700A0A0C,
        0x7A0A0A0C,
        0xDB0A0A0C.toInt(),
    )

    // Light wallpaper: porcelain mist #F1F0EC at 0.83 / 0.48 / 0.30 / 0.38 / 0.80
    private val LIGHT_COLORS = intArrayOf(
        0xD4F1F0EC.toInt(),
        0x7AF1F0EC,
        0x4DF1F0EC,
        0x61F1F0EC,
        0xCCF1F0EC.toInt(),
    )

    fun colors(dark: Boolean): IntArray = (if (dark) DARK_COLORS else LIGHT_COLORS).copyOf()
}
