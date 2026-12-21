package com.example.scanner

import android.graphics.Rect
import com.example.knowledge.OcrTextCleaner
import com.example.knowledge.QuestionCandidate
import com.example.knowledge.SubjectClassifier
import kotlin.math.max

sealed class MainQuestionSelection {
    data class Single(
        val primary: QuestionCandidate,
        val allCandidates: List<QuestionCandidate>
    ) : MainQuestionSelection()

    data class Ambiguous(
        val candidates: List<QuestionCandidate>
    ) : MainQuestionSelection()

    data object None : MainQuestionSelection()
}

/**
 * Spatial OCR block clusterer and main-question selector:
 * - Excludes status bars, bottom navigation bars, overlay bounds, ads, badges, and timers.
 * - Clusters vertically adjacent/wrapped stem lines + nearby MCQ options into coherent [QuestionCandidate]s.
 * - Scores question cues (?, "=" equations, interrogatives, MCQ options, prominence, vertical position).
 * - Flags multiple competing main questions on the same screen ([MainQuestionSelection.Ambiguous])
 *   rather than guessing silently.
 */
object MainQuestionDetector {

    private val UI_CHROME_NOISE = Regex(
        """^(?:(?:score|level|lives|timer|xp|coins|skip|next|submit|continue|advertisement|sponsored|ad|settings|home|back|quizpilot|scan now|no net|online req|select q|p-area|t-area|edit q|auto:(?:on|off|a11y|ok|fail|stop|\.{3})|tap:\s*\S+)\b|\d{2}:\d{2}(?::\d{2})?$|rec(?:\s+\d{1,2}:\d{2})?$|recording\.{0,3}$|screen\s+recorder$|tap\s+to\s+stop$|start\s+recording$)""",
        RegexOption.IGNORE_CASE
    )
    private val INTERROGATIVE_OR_IMPERATIVE = Regex(
        """\b(?:what|which|who|whom|whose|where|when|why|how|find|solve|calculate|compute|evaluate|simplify|identify|determine|convert|define|explain|factor)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NUMBERED_QUESTION_START = Regex("""^(?:Q\.?\s*\d+|\d{1,2}\s*[.)]|Question\s+\d+)\b""", RegexOption.IGNORE_CASE)

    fun detectMainQuestion(
        lines: List<Pair<String, Rect?>>,
        frameWidth: Int,
        frameHeight: Int,
        lineConfidences: Map<String, Float>? = null,
        respectSelectionBounds: Boolean = false
    ): MainQuestionSelection {
        val cleanLines = lines.mapNotNull { (raw, box) ->
            val trimmed = OcrTextCleaner.cleanPreservingMeaning(raw)
            if (trimmed.length < 2) return@mapNotNull null
            if (UI_CHROME_NOISE.containsMatchIn(trimmed) && !trimmed.contains('?') && !trimmed.contains('=')) {
                return@mapNotNull null
            }
            if (!respectSelectionBounds && box != null && frameHeight > 0) {
                val cy = box.centerY().toFloat() / frameHeight.toFloat()
                if (cy < 0.055f || cy > 0.91f) return@mapNotNull null
            }
            Triple(trimmed, box, lineConfidences?.get(raw))
        }

        if (cleanLines.isEmpty()) return MainQuestionSelection.None

        // Sort top-to-bottom for block clustering
        val sorted = cleanLines.sortedWith(compareBy<Triple<String, Rect?, Float?>> { it.second?.top ?: 0 }.thenBy { it.second?.left ?: 0 })
        val frameAllowsEqualsOptions = SubjectClassifier.blockUsesEqualsOptions(sorted.map { it.first })

        // Cluster vertically close lines into candidate question blocks; split when a new numbered question starts or big vertical gap appears
        val clusters = mutableListOf<MutableList<Triple<String, Rect?, Float?>>>()
        for (item in sorted) {
            val prevCluster = clusters.lastOrNull()
            if (prevCluster == null) {
                clusters.add(mutableListOf(item))
                continue
            }
            val lastItem = prevCluster.last()
            val lastBox = lastItem.second
            val curBox = item.second
            val itemIsOption = SubjectClassifier.parseOptionLine(item.first, frameAllowsEqualsOptions) != null
            val startsNewNumbered = !itemIsOption &&
                NUMBERED_QUESTION_START.containsMatchIn(item.first) &&
                prevCluster.none { NUMBERED_QUESTION_START.containsMatchIn(it.first) && it === prevCluster.last() }
            val startsSecondInterrogative = !itemIsOption &&
                (item.first.endsWith("?") || INTERROGATIVE_OR_IMPERATIVE.containsMatchIn(item.first)) &&
                prevCluster.any {
                    it.first.endsWith("?") &&
                        SubjectClassifier.parseOptionLine(it.first, frameAllowsEqualsOptions) == null
                }

            val verticalGapTooLarge = if (lastBox != null && curBox != null && frameHeight > 0) {
                val lineH = max(lastBox.height(), curBox.height()).coerceAtLeast(18)
                val gap = curBox.top - lastBox.bottom
                gap > max(lineH * 3.2f, frameHeight * 0.14f)
            } else false

            if (startsNewNumbered || startsSecondInterrogative || verticalGapTooLarge) {
                clusters.add(mutableListOf(item))
            } else {
                prevCluster.add(item)
            }
        }

        val scored = clusters.mapNotNull { cluster ->
            val blockText = cluster.joinToString("\n") { it.first }
            val classified = SubjectClassifier.classify(blockText)
            val stem = classified.cleanedQuestion
            if (stem.length < 3) return@mapNotNull null

            val clusterAllowEquals = SubjectClassifier.blockUsesEqualsOptions(cluster.map { it.first })
            // Use ONLY the non-option stem lines for boundingBox so MCQ options below/beside
            // the question are NEVER excluded as "inside the question" during auto-clicking.
            val stemEntries = cluster.filterNot {
                SubjectClassifier.parseOptionLine(it.first, clusterAllowEquals) != null
            }.ifEmpty { cluster }
            val stemBox = stemEntries.firstNotNullOfOrNull { it.second }?.let { first ->
                Rect(first).apply {
                    stemEntries.forEach { (_, b, _) -> if (b != null) union(b) }
                }
            }
            val score = scoreCandidateBlock(blockText, stem, classified.options.size, stemBox, frameWidth, frameHeight)
            if (score < 22) return@mapNotNull null

            val avgConf = cluster.mapNotNull { it.third }.takeIf { it.isNotEmpty() }?.average()?.toFloat()
            QuestionCandidate(
                rawText = blockText,
                normalizedStem = stem,
                score = score,
                boundingBox = stemBox,
                confidence = avgConf
            )
        }.distinctBy { it.normalizedStem.lowercase() }
            .sortedByDescending { it.score }

        if (scored.isEmpty()) return MainQuestionSelection.None
        if (scored.size == 1) return MainQuestionSelection.Single(scored.first(), scored)

        val top = scored[0]
        val second = scored[1]
        // Ambiguous only if two genuinely separate substantial questions score comparably high
        val bothSubstantial = top.normalizedStem.length >= 12 && second.normalizedStem.length >= 12 &&
            (top.normalizedStem.contains('?') || top.normalizedStem.contains('=') || INTERROGATIVE_OR_IMPERATIVE.containsMatchIn(top.normalizedStem)) &&
            (second.normalizedStem.contains('?') || second.normalizedStem.contains('=') || INTERROGATIVE_OR_IMPERATIVE.containsMatchIn(second.normalizedStem))
        if (bothSubstantial && second.score >= 48 && (top.score - second.score) <= 10) {
            return MainQuestionSelection.Ambiguous(scored.take(3))
        }
        return MainQuestionSelection.Single(top, scored)
    }

    private fun scoreCandidateBlock(
        blockText: String,
        stem: String,
        optionCount: Int,
        box: Rect?,
        frameWidth: Int,
        frameHeight: Int
    ): Int {
        var score = 10
        if (stem.contains('?')) score += 32
        if (stem.contains('=') || Regex("""[+\-−×÷*/^√∛]""").containsMatchIn(stem)) score += 26
        if (INTERROGATIVE_OR_IMPERATIVE.containsMatchIn(stem)) score += 24
        if (optionCount >= 2) score += 22
        if (stem.length in 10..240) score += 12
        if (blockText.lines().size == 1 && stem.length < 8 && !stem.contains('=') && !Regex("""\d+\s*[+\-−*/×÷^]\s*\d+""").containsMatchIn(stem)) {
            score -= 20
        }
        if (UI_CHROME_NOISE.containsMatchIn(stem) && !stem.contains('?')) score -= 35

        if (box != null && frameHeight > 0) {
            val cyFrac = box.centerY().toFloat() / frameHeight.toFloat()
            if (cyFrac in 0.12f..0.72f) score += 16
            else if (cyFrac < 0.08f || cyFrac > 0.85f) score -= 20

            val hFrac = box.height().toFloat() / frameHeight.toFloat()
            score += (hFrac * 120f).toInt().coerceIn(0, 24)
        }
        return score
    }
}
