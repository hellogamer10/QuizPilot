package com.example.knowledge

import com.example.math.QuestionType
import com.example.math.SubjectCategory

internal data class QuizOption(
    val label: String,
    val text: String
)

internal data class ClassifiedQuestion(
    val subject: SubjectCategory,
    val questionType: QuestionType,
    val cleanedQuestion: String,
    val options: List<QuizOption>,
    val assertion: String? = null,
    val reason: String? = null,
    val isTimeSensitive: Boolean = false,
    val requiresVisualDiagram: Boolean = false,
    val isMathematicalOrNumerical: Boolean = false
)

/**
 * Context- and meaning-aware subject and question-format classifier.
 * Uses weighted multi-signal scoring across all 16+ academic subjects rather than
 * brittle first-match regexes (so e.g. "third equation of motion" scores PHYSICS,
 * not MATHEMATICS, and "Identify the noun" scores GRAMMAR).
 */
internal object SubjectClassifier {

    private val OPTION_STD_REGEX = Regex(
        """^\s*\(?([A-Da-d])\s*[.):\]]\s+(.+?)\s*$"""
    )
    private val OPTION_NUM_REGEX = Regex(
        """^\s*(?:\(?([1-4])\s*[):\]=]\s+|([1-4])\.\s+)(.+?)\s*$"""
    )
    private val OPTION_EQ_REGEX = Regex(
        """^\s*\(?([A-Da-d])\s*=\s*(.+?)\s*$"""
    )
    private val ASSERTION_REGEX = Regex("""Assertion\s*\(?A\)?\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE)
    private val REASON_REGEX = Regex("""Reason\s*\(?R\)?\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE)

    internal fun blockUsesEqualsOptions(lines: List<String>): Boolean {
        val trimmed = lines.map { it.trim() }.filter { it.isNotEmpty() }
        if (trimmed.size < 2) return false
        val eqCount = trimmed.count { OPTION_EQ_REGEX.matches(it) }
        if (eqCount >= 2) return true
        if (eqCount == 1 && trimmed.any { OPTION_STD_REGEX.matches(it) || OPTION_NUM_REGEX.matches(it) }) {
            return true
        }
        return false
    }

    internal fun parseOptionLine(line: String, allowEqualsFormat: Boolean = false): QuizOption? {
        val trimmed = line.trim()
        OPTION_STD_REGEX.matchEntire(trimmed)?.let { m ->
            val txt = m.groupValues[2].trim()
            if (txt.isNotEmpty()) return QuizOption(m.groupValues[1].uppercase(), txt)
        }
        OPTION_NUM_REGEX.matchEntire(trimmed)?.let { m ->
            val label = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
            val txt = m.groupValues[3].trim()
            if (label.isNotEmpty() && txt.isNotEmpty()) return QuizOption(label, txt)
        }
        if (allowEqualsFormat) {
            OPTION_EQ_REGEX.matchEntire(trimmed)?.let { m ->
                val txt = m.groupValues[2].trim()
                if (txt.isNotEmpty()) return QuizOption(m.groupValues[1].uppercase(), txt)
            }
        }
        return null
    }

    private data class SignalRule(
        val subject: SubjectCategory,
        val pattern: Regex,
        val weight: Int
    )

    private val RULES: List<SignalRule> = listOf(
        // Physics (concepts + mechanics + kinematics + electricity + optics + thermodynamics)
        SignalRule(SubjectCategory.PHYSICS, Regex("""\b(equation(?:s)? of motion|third equation of motion|first equation of motion|second equation of motion|laws? of motion|newton'?s\s+(?:first|second|third|universal)\s+law)\b"""), 45),
        SignalRule(SubjectCategory.PHYSICS, Regex("""\b(potential energy|kinetic energy|mechanical energy|conservation of energy|work done|power\s*=|average speed|average velocity|instantaneous velocity)\b"""), 40),
        SignalRule(SubjectCategory.PHYSICS, Regex("""\b(ohm|voltage|volt|ampere|resistance|kinematics|velocity|acceleration|momentum|impulse|torque|inertia|friction|gravity|gravitational|refraction|reflection|lens|mirror|magnetic|electromagnetic|circuit|thermodynamics|entropy|wavelength|frequency|hertz|joule|watt|newton|pascal|displacement|speed of light)\b"""), 20),
        SignalRule(SubjectCategory.PHYSICS, Regex("""\b(travels?|moves?|covers?)\s+\d+(?:\.\d+)?\s*(?:km|m|miles?|mi)\s+in\s+\d+(?:\.\d+)?\s*(?:hours?|hrs?|h|minutes?|mins?|min|seconds?|sec|s)\b"""), 40),

        // Chemistry
        SignalRule(SubjectCategory.CHEMISTRY, Regex("""\b(atomic number|atomic mass|periodic table|molar mass|molecular weight|chemical formula|chemical symbol|covalent|ionic bond|valency|electronegativity|avogadro|ph\s+of|neutralization|oxidation|reduction|catalyst|hydrocarbon|alkane|alkene|isotope|allotrope)\b"""), 35),
        SignalRule(SubjectCategory.CHEMISTRY, Regex("""\b(element|atom|molecule|acid|alkali|base|molarity|mole|h2o|co2|nacl|h2so4|o2|n2|ch4|boyle'?s law|charles'?s law|ideal gas|electron|proton|neutron|halogens?|noble gas)\b"""), 18),

        // Biology
        SignalRule(SubjectCategory.BIOLOGY, Regex("""\b(photosynthesis|chlorophyll|chloroplast|mitochondria|cellular respiration|transpiration|homeostasis|natural selection|dna replication|protein synthesis|nervous system|circulatory system|digestive system)\b"""), 40),
        SignalRule(SubjectCategory.BIOLOGY, Regex("""\b(cell|organelle|enzyme|nucleus|osmosis|mitosis|meiosis|chromosome|hemoglobin|haemoglobin|neuron|nephron|xylem|phloem|ribosome|genetics|bacteria|virus|respiration|plants?|leaves|stomata|blood|heart|kidney|liver|organism|species)\b"""), 16),

        // Astronomy
        SignalRule(SubjectCategory.ASTRONOMY, Regex("""\b(solar system|milky way|black hole|red planet|light[- ]year|parsec|supernova|exoplanet|kepler|hubble|big bang)\b"""), 38),
        SignalRule(SubjectCategory.ASTRONOMY, Regex("""\b(planet|galaxy|star|orbit|comet|asteroid|eclipse|jupiter|saturn|mars|venus|mercury|neptune|uranus|constellation|astronomy|telescope|moon)\b"""), 20),

        // Computer Science
        SignalRule(SubjectCategory.COMPUTER_SCIENCE, Regex("""\b(time complexity|big[- ]o|data structure|binary search|merge sort|quick sort|fifo|lifo|operating system|osi model|turing machine|cpu|gpu|ram|rom|sql|http|https|tcp/ip|dns)\b"""), 40),
        SignalRule(SubjectCategory.COMPUTER_SCIENCE, Regex("""\b(binary|hexadecimal|octal|algorithm|stack|queue|linked list|hash table|compiler|database|boolean|xor|nand|logic gate|recursion|bit|byte|programming|software|hardware|network)\b"""), 18),

        // Environmental Science
        SignalRule(SubjectCategory.ENVIRONMENTAL_SCIENCE, Regex("""\b(ozone layer|greenhouse gas|greenhouse effect|climate change|global warming|acid rain|carbon footprint|deforestation|biodiversity|biodegradable|renewable energy)\b"""), 38),
        SignalRule(SubjectCategory.ENVIRONMENTAL_SCIENCE, Regex("""\b(ecosystem|pollution|conservation|watershed|sustainable|habitat|ecology|endangered|fossil fuel)\b"""), 20),

        // Economics
        SignalRule(SubjectCategory.ECONOMICS, Regex("""\b(gdp|gnp|opportunity cost|law of demand|law of supply|fiscal policy|monetary policy|inflation|deflation|microeconomics|macroeconomics|elasticity of demand|central bank)\b"""), 40),
        SignalRule(SubjectCategory.ECONOMICS, Regex("""\b(economy|economic|recession|tariff|monopoly|oligopoly|supply|demand|unemployment|market|currency|trade deficit|interest rate)\b"""), 18),

        // Civics & Political Science
        SignalRule(SubjectCategory.CIVICS, Regex("""\b(three branches|fundamental rights|constitution|parliament|judiciary|supreme court|separation of powers|municipality|panchayat|civics|amendment|bill of rights|electoral)\b"""), 36),
        SignalRule(SubjectCategory.POLITICAL_SCIENCE, Regex("""\b(sovereignty|treaty of|political science|geopolitics|cold war|united nations|totalitarian|authoritarian|socialism|capitalism|liberalism|federalism|republic|democracy)\b"""), 34),

        // History
        SignalRule(SubjectCategory.HISTORY, Regex("""\b(world war i|world war ii|french revolution|industrial revolution|american revolution|magna carta|independence of|battle of|signed in|founded in)\b"""), 38),
        SignalRule(SubjectCategory.HISTORY, Regex("""\b(war|revolution|empire|dynasty|treaty|independence|ancient|medieval|renaissance|civilization|pharaoh|emperor|colonial|century|historic|1947|1776|1789|1914|1939|1945|1215)\b"""), 18),

        // Geography
        SignalRule(SubjectCategory.GEOGRAPHY, Regex("""\b(capital of|largest ocean|largest continent|highest mountain|highest peak|longest river|tropic of|latitude and longitude)\b"""), 42),
        SignalRule(SubjectCategory.GEOGRAPHY, Regex("""\b(continent|ocean|river|mountain|plateau|equator|latitude|longitude|monsoon|desert|archipelago|peninsula|strait|glacier|volcano|country|australia|france|japan|india|brazil|canada)\b"""), 16),

        // Literature
        SignalRule(SubjectCategory.LITERATURE, Regex("""\b(who wrote|author of|shakespeare|romeo and juliet|hamlet|macbeth|odyssey|iliad|pride and prejudice|1984|nineteen eighty-four|jane austen|george orwell|charles dickens|homer)\b"""), 42),
        SignalRule(SubjectCategory.LITERATURE, Regex("""\b(novel|poem|poet|sonnet|metaphor|simile|alliteration|protagonist|tragedy|drama|literary|stanza|play|playwright)\b"""), 20),

        // English Grammar & Languages
        SignalRule(SubjectCategory.GRAMMAR, Regex("""\b(identify the (?:noun|verb|adjective|adverb|pronoun|preposition|conjunction|subject|predicate)|part of speech|passive voice|active voice|past participle|present perfect|subject-verb agreement|fill in the blank.*article)\b"""), 45),
        SignalRule(SubjectCategory.GRAMMAR, Regex("""\b(noun|verb|adjective|adverb|pronoun|preposition|conjunction|interjection|tense|synonym|antonym|plural of|grammar|punctuation|clause|phrase|sentence)\b"""), 22),
        SignalRule(SubjectCategory.LANGUAGE, Regex("""\b(translate|etymology|idiom|homophone|meaning of the word|prefix|suffix|spanish|french|german|latin|hindi|japanese|vocabulary)\b"""), 24),

        // General Science (when scientific context exists without clear Physics/Chem/Bio specificity)
        SignalRule(SubjectCategory.SCIENCE, Regex("""\b(scientific method|hypothesis|experiment|si unit|boiling point|freezing point|states of matter|density|solid|liquid|gas)\b"""), 22),

        // Current Affairs
        SignalRule(SubjectCategory.CURRENT_AFFAIRS, Regex("""\b(current|latest|2025|2026|nobel prize|olympics|summit|recent|incumbent)\b"""), 26),

        // Mathematics (strong mathematical symbols, algebra, calculus, geometry, arithmetic)
        SignalRule(SubjectCategory.MATHEMATICS, Regex("""(?:[+\-−*/^=√∛∜∫<>≤≥×÷]|d/d[a-z]|lim\s*\()"""), 28),
        SignalRule(SubjectCategory.MATHEMATICS, Regex("""\b(solve|simplify|factori[sz]e|factor|expand|rationali[sz]e|derivative|integral|differentiate|integrate|determinant|matrix|eigenvalue|quadratic|polynomial|logarithm|hypotenuse|triangle|circle|cylinder|sphere|cone|perimeter|circumference|gcd|lcm|prime|factorial|sin|cos|tan|mean|median|variance|standard deviation|arithmetic|times|plus|minus|divided by|multiplied by)\b"""), 24)
    )

    fun classify(
        rawInput: String,
        overrideSubject: SubjectCategory? = null
    ): ClassifiedQuestion {
        val cleanedRaw = OcrTextCleaner.cleanPreservingMeaning(rawInput)
        val lower = cleanedRaw.lowercase()
        val lines = cleanedRaw.lines().map { it.trim() }.filter { it.isNotEmpty() }

        val allowEqualsOptions = blockUsesEqualsOptions(lines)
        val options = mutableListOf<QuizOption>()
        val stemLines = mutableListOf<String>()
        for (line in lines) {
            val opt = if (lines.size >= 2) parseOptionLine(line, allowEqualsOptions) else null
            if (opt != null) {
                options.add(opt)
            } else {
                stemLines.add(line)
            }
        }
        val stem = if (stemLines.isNotEmpty()) stemLines.joinToString(" ") else cleanedRaw

        val assertion = lines.firstNotNullOfOrNull { ASSERTION_REGEX.find(it)?.groupValues?.get(1)?.trim() }
        val reason = lines.firstNotNullOfOrNull { REASON_REGEX.find(it)?.groupValues?.get(1)?.trim() }

        val requiresDiagram = Regex(
            """\b(?:in the (?:given )?(?:figure|diagram|graph|chart|map|table|circuit|image)|from the (?:figure|diagram|graph|chart|map|table)|refer to the (?:diagram|figure|map|chart))\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(lower)

        val isTimeSensitive = Regex(
            """\b(?:current(?:ly)?|today|this year|latest|202[4-9]|203\d|incumbent|who is the present|recent(?:ly)?)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(lower)

        val questionType = detectQuestionType(stem.lowercase(), lower, options, assertion, reason, requiresDiagram)
        val detectedSubject = if (overrideSubject != null && overrideSubject != SubjectCategory.AUTO) {
            overrideSubject
        } else {
            detectSubject(stem.lowercase(), lower, options)
        }

        val isMathNumerical = isMathematicalOrNumericalQuery(stem.lowercase(), detectedSubject, questionType)

        return ClassifiedQuestion(
            subject = detectedSubject,
            questionType = questionType,
            cleanedQuestion = stem,
            options = options,
            assertion = assertion,
            reason = reason,
            isTimeSensitive = isTimeSensitive,
            requiresVisualDiagram = requiresDiagram,
            isMathematicalOrNumerical = isMathNumerical
        )
    }

    private fun detectQuestionType(
        stemLower: String,
        fullLower: String,
        options: List<QuizOption>,
        assertion: String?,
        reason: String?,
        requiresDiagram: Boolean
    ): QuestionType {
        if (assertion != null && reason != null) return QuestionType.ASSERTION_REASON
        if (fullLower.contains("match the following") || fullLower.contains("column i") || fullLower.contains("list i")) {
            return QuestionType.MATCH_FOLLOWING
        }
        if (requiresDiagram) return QuestionType.VISUAL_DIAGRAM
        if (fullLower.contains("true or false") || fullLower.contains("true/false") ||
            Regex("""\b(?:is it true|state true or false)\b""").containsMatchIn(fullLower)
        ) {
            return QuestionType.TRUE_FALSE
        }
        if (stemLower.contains("___") || stemLower.contains("fill in the blank") || Regex("""\.\.\.|\[_+\]""").containsMatchIn(stemLower)) {
            return QuestionType.FILL_IN_BLANKS
        }
        if (options.size >= 2) return QuestionType.MCQ
        if (Regex("""^(?:what is (?:a |an |the )?(?:potential|kinetic|meaning|definition)|define|what is meant by|meaning of|explain the term)\b""").containsMatchIn(stemLower) ||
            Regex("""^what is (?:potential energy|kinetic energy|photosynthesis|osmosis|inertia|sovereignty|inflation|gdp|the ozone layer)\b""").containsMatchIn(stemLower)
        ) {
            return QuestionType.DEFINITION
        }
        if (Regex("""^(?:explain|describe|why does|how does|discuss|compare)\b""").containsMatchIn(stemLower)) {
            return if (stemLower.length > 90) QuestionType.LONG_ANSWER else QuestionType.SHORT_ANSWER
        }
        if (Regex("""[+\-−*/^=√∛∫×÷]|(?:\b(?:sin|cos|tan|log|ln|det|lim|d/dx|gcd|lcm|mean|median|area|volume|perimeter|solve|calculate|compute|evaluate|average speed|convert)\b)""").containsMatchIn(stemLower)) {
            return QuestionType.NUMERICAL
        }
        return QuestionType.DIRECT_FACTUAL
    }

    fun detectSubject(
        stemLower: String,
        fullLower: String = stemLower,
        options: List<QuizOption> = emptyList()
    ): SubjectCategory {
        val cleanStemLower = OcrTextCleaner.cleanPreservingMeaning(stemLower).lowercase()
        val cleanFullLower = OcrTextCleaner.cleanPreservingMeaning(fullLower).lowercase()
        val optTexts = options.map { it.text.trim().lowercase() }.toSet()
        if (("a" in optTexts && "an" in optTexts) || ("in" in optTexts && "on" in optTexts && "at" in optTexts)) {
            return SubjectCategory.GRAMMAR
        }

        val scores = HashMap<SubjectCategory, Int>()
        fun addScore(subj: SubjectCategory, pts: Int) {
            scores[subj] = (scores[subj] ?: 0) + pts
        }

        for (rule in RULES) {
            val stemMatches = rule.pattern.findAll(cleanStemLower).count()
            if (stemMatches > 0) {
                addScore(rule.subject, rule.weight + (stemMatches - 1) * 8)
            } else if (rule.pattern.containsMatchIn(cleanFullLower)) {
                addScore(rule.subject, (rule.weight * 0.6f).toInt())
            }
        }

        // Context adjustments:
        // "third equation of motion" has "equation" (math) AND "equation of motion" (physics) -> Physics wins!
        if ((scores[SubjectCategory.PHYSICS] ?: 0) >= 35 &&
            (cleanStemLower.contains("motion") || cleanStemLower.contains("energy") || cleanStemLower.contains("force") || cleanStemLower.contains("speed"))
        ) {
            addScore(SubjectCategory.PHYSICS, 20)
        }

        // Pure numeric equations / expressions without conceptual prose get a strong Math boost
        val hasMathDigitsAndOp = cleanStemLower.any { it.isDigit() } &&
            Regex("""[+\-*/^=√∛∫×÷]|(?:\b(?:times|plus|minus|divided by|multiplied by)\b)""").containsMatchIn(cleanStemLower)
        if (hasMathDigitsAndOp && (scores[SubjectCategory.PHYSICS] ?: 0) == 0 && (scores[SubjectCategory.CHEMISTRY] ?: 0) == 0) {
            addScore(SubjectCategory.MATHEMATICS, 25)
        }

        // Literature sentence grammar check ("Identify the noun in: The cat slept on the mat.")
        if (cleanStemLower.contains("identify the ") && (scores[SubjectCategory.GRAMMAR] ?: 0) > 0) {
            addScore(SubjectCategory.GRAMMAR, 25)
        }

        val best = scores.maxByOrNull { it.value }
        return if (best != null && best.value > 0) best.key else SubjectCategory.GENERAL_KNOWLEDGE
    }

    private fun isMathematicalOrNumericalQuery(
        stemLower: String,
        subject: SubjectCategory,
        questionType: QuestionType
    ): Boolean {
        if (subject == SubjectCategory.MATHEMATICS) return true
        // Numeric physics kinematics / speed-distance-time / unit conversions / CS base conversion / numeric molarity
        if (questionType == QuestionType.NUMERICAL && stemLower.any { it.isDigit() }) return true
        if (Regex("""\b\d+(?:\.\d+)?\s*(?:km|m|cm|mm|miles?|kg|g|l|ml|hours?|hrs?|min|s|°?[cfk]|km/h|m/s|mph)\b""").containsMatchIn(stemLower) &&
            Regex("""\b(?:convert|to|in|speed|distance|time|average|voltage|current|resistance|force|mass|acceleration|kinetic|potential|binary|hex|octal|decimal|molar)\b""").containsMatchIn(stemLower)
        ) {
            return true
        }
        return false
    }
}
