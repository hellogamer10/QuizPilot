package com.example.knowledge

import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory

internal data class AcademicFact(
    val subject: SubjectCategory,
    val keywords: List<String>,
    val answer: String,
    val explanation: String,
    val aliases: List<String> = emptyList()
)

/**
 * Compact, lazy-initialized offline knowledge base (< 60 KB in memory) covering
 * Physics, Chemistry, Biology, Astronomy, Computer Science, History, Geography,
 * Civics, Political Science, Economics, Environmental Science, Literature, Grammar, and GK.
 */
internal object OfflineAcademicKnowledgeBase {

    private val FACTS: List<AcademicFact> by lazy { buildFacts() }

    private val ELEMENTS: Map<String, Triple<Int, String, String>> by lazy {
        mapOf(
            "hydrogen" to Triple(1, "H", "1.008"),
            "helium" to Triple(2, "He", "4.003"),
            "lithium" to Triple(3, "Li", "6.94"),
            "beryllium" to Triple(4, "Be", "9.012"),
            "boron" to Triple(5, "B", "10.81"),
            "carbon" to Triple(6, "C", "12.011"),
            "nitrogen" to Triple(7, "N", "14.007"),
            "oxygen" to Triple(8, "O", "15.999"),
            "fluorine" to Triple(9, "F", "18.998"),
            "neon" to Triple(10, "Ne", "20.180"),
            "sodium" to Triple(11, "Na", "22.990"),
            "magnesium" to Triple(12, "Mg", "24.305"),
            "aluminium" to Triple(13, "Al", "26.982"),
            "aluminum" to Triple(13, "Al", "26.982"),
            "silicon" to Triple(14, "Si", "28.085"),
            "phosphorus" to Triple(15, "P", "30.974"),
            "sulfur" to Triple(16, "S", "32.06"),
            "chlorine" to Triple(17, "Cl", "35.45"),
            "argon" to Triple(18, "Ar", "39.948"),
            "potassium" to Triple(19, "K", "39.098"),
            "calcium" to Triple(20, "Ca", "40.078"),
            "iron" to Triple(26, "Fe", "55.845"),
            "copper" to Triple(29, "Cu", "63.546"),
            "zinc" to Triple(30, "Zn", "65.38"),
            "silver" to Triple(47, "Ag", "107.87"),
            "tin" to Triple(50, "Sn", "118.71"),
            "iodine" to Triple(53, "I", "126.90"),
            "gold" to Triple(79, "Au", "196.97"),
            "mercury" to Triple(80, "Hg", "200.59"),
            "lead" to Triple(82, "Pb", "207.2"),
            "uranium" to Triple(92, "U", "238.03")
        )
    }

    fun trySolve(
        rawInput: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        val lower = classified.cleanedQuestion.lowercase()

        // 1. Periodic table symbol / atomic number queries
        lookupElement(rawInput, lower, classified, source, confidence)?.let { return it }

        // 2. Grammar & English mechanics checks
        solveGrammarRule(rawInput, classified, source, confidence)?.let { return it }

        // 3. Score matching academic facts
        val tokens = tokenizeWords(lower)
        if (tokens.isEmpty()) return null

        var bestFact: AcademicFact? = null
        var bestScore = 0
        for (fact in FACTS) {
            var score = 0
            for (kw in fact.keywords) {
                if (lower.contains(kw)) {
                    score += if (' ' in kw) 16 else 8
                }
            }
            if (fact.subject == classified.subject) score += 4
            if (score > bestScore) {
                bestScore = score
                bestFact = fact
            }
        }

        if (bestFact != null && bestScore >= 14) {
            val matchedOption = matchMcqOption(bestFact, classified.options)
            val finalAnswer = matchedOption?.let { "${it.label}) ${it.text}" } ?: bestFact.answer
            val isUncertain = classified.isTimeSensitive
            val caveat = if (isUncertain) {
                "Time-sensitive question: offline answer may not reflect recent changes."
            } else null

            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = classified.cleanedQuestion,
                answer = finalAnswer,
                steps = buildList {
                    add("Subject: ${bestFact.subject.displayName} • Type: ${classified.questionType.displayName}")
                    add("Matched offline academic concept: ${bestFact.answer}")
                    if (matchedOption != null) add("Matched choice ${matchedOption.label}) ${matchedOption.text}")
                },
                confidence = confidence,
                source = source,
                subject = bestFact.subject,
                questionType = classified.questionType,
                explanation = bestFact.explanation,
                isUncertain = isUncertain,
                verificationNote = caveat
            )
        }
        return null
    }

    private fun lookupElement(
        raw: String,
        lower: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        if (!lower.contains("symbol") && !lower.contains("atomic number") && !lower.contains("atomic mass")) {
            return null
        }
        for ((name, info) in ELEMENTS) {
            if (lower.contains(name)) {
                val (num, sym, mass) = info
                val ans = when {
                    lower.contains("symbol") -> sym
                    lower.contains("atomic number") -> num.toString()
                    else -> "$mass u"
                }
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = classified.cleanedQuestion,
                    answer = ans,
                    steps = listOf("${name.replaceFirstChar { it.uppercase() }}: Symbol = $sym, Atomic Number = $num, Atomic Mass ≈ $mass u"),
                    confidence = confidence,
                    source = source,
                    subject = SubjectCategory.CHEMISTRY,
                    questionType = classified.questionType,
                    explanation = "Looked up standard IUPAC periodic table properties for ${name.replaceFirstChar { it.uppercase() }}."
                )
            }
        }
        return null
    }

    private fun solveGrammarRule(
        raw: String,
        classified: ClassifiedQuestion,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success? {
        val q = classified.cleanedQuestion
        val lower = q.lowercase()
        // Fill-in-the-blank article check: "___ hour", "___ apple", "___ university", "___ honest"
        val articleBlank = Regex("""(?:___+|\[\s*\]|\(\s*\))\s+([a-zA-Z]+)""").find(q)
        if (articleBlank != null && (classified.options.any { it.text.lowercase() in setOf("a", "an", "the") } || lower.contains("article"))) {
            val word = articleBlank.groupValues[1].lowercase()
            val anExceptions = setOf("hour", "honest", "honor", "honour", "heir")
            val aExceptions = listOf("uni", "eu", "use", "user", "one")
            val chosen = when {
                word in anExceptions -> "an"
                aExceptions.any { word.startsWith(it) } -> "a"
                word.firstOrNull() in setOf('a', 'e', 'i', 'o', 'u') -> "an"
                else -> "a"
            }
            val opt = classified.options.firstOrNull { it.text.equals(chosen, ignoreCase = true) }
            val ans = opt?.let { "${it.label}) ${it.text}" } ?: chosen
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = q,
                answer = ans,
                steps = listOf("Use '$chosen' before the pronunciation sound of '$word'."),
                confidence = confidence,
                source = source,
                subject = SubjectCategory.GRAMMAR,
                questionType = classified.questionType,
                explanation = "Indefinite articles depend on initial phonetic vowel vs consonant sound."
            )
        }
        return null
    }

    private fun matchMcqOption(fact: AcademicFact, options: List<QuizOption>): QuizOption? {
        if (options.isEmpty()) return null
        val targets = (listOf(fact.answer) + fact.aliases).map { it.lowercase() }
        return options.firstOrNull { opt ->
            val o = opt.text.lowercase()
            targets.any { t -> o == t || o.contains(t) || t.contains(o) }
        }
    }

    private fun tokenizeWords(s: String): List<String> =
        s.split(Regex("""[^a-z0-9]+""")).filter { it.length >= 2 }

    private fun buildFacts(): List<AcademicFact> = listOf(
        // Biology
        AcademicFact(SubjectCategory.BIOLOGY, listOf("powerhouse", "cell"), "Mitochondria", "Mitochondria generate most of the cell's ATP through cellular respiration.", listOf("mitochondrion")),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("photosynthesis", "gas", "released", "byproduct"), "Oxygen (O₂)", "During photosynthesis, plants convert CO₂ and water into glucose and release oxygen."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("photosynthesis", "gas", "absorbed"), "Carbon dioxide (CO₂)", "Plants absorb carbon dioxide (CO₂) from the air as a carbon source for photosynthesis."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("photosynthesis", "pigment", "green"), "Chlorophyll", "Chlorophyll absorbs light energy (especially red and blue wavelengths) inside chloroplasts."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("basic unit of life", "structural", "functional"), "Cell", "The cell is the fundamental structural and functional unit of all living organisms."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("carry oxygen", "red blood", "protein"), "Hemoglobin", "Hemoglobin is the iron-containing protein in red blood cells that transports oxygen.", listOf("haemoglobin")),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("functional unit", "kidney"), "Nephron", "Each kidney contains roughly a million nephrons that filter blood and form urine."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("transport", "water", "plant"), "Xylem", "Xylem tissue transports water and dissolved minerals upward from roots to leaves."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("transport", "food", "sucrose", "plant"), "Phloem", "Phloem translocates sugars produced during photosynthesis throughout the plant."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("ribosome", "function", "synthesize"), "Protein synthesis", "Ribosomes translate mRNA sequences into polypeptide chains (proteins)."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("normal human", "body temperature"), "37°C (98.6°F)", "Average normal human core body temperature is 37°C (98.6°F)."),
        AcademicFact(SubjectCategory.BIOLOGY, listOf("chromosomes", "human"), "46 (23 pairs)", "Typical human somatic cells contain 46 chromosomes arranged in 23 pairs."),

        // Physics
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "force"), "Newton (N)", "Force equals mass × acceleration (kg·m/s²), defined as 1 Newton (N).", listOf("newton")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "energy"), "Joule (J)", "Work and energy are measured in Joules (1 J = 1 N·m).", listOf("joule")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "power"), "Watt (W)", "Power is the rate of doing work (1 W = 1 J/s).", listOf("watt")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "electric", "current"), "Ampere (A)", "Electric current is measured in Amperes (1 A = 1 C/s).", listOf("ampere")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "resistance"), "Ohm (Ω)", "Electrical resistance is measured in Ohms (Ω = V/A).", listOf("ohm")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("si unit", "frequency"), "Hertz (Hz)", "Frequency measures cycles per second in Hertz (1 Hz = 1 s⁻¹).", listOf("hertz")),
        AcademicFact(SubjectCategory.PHYSICS, listOf("speed of light", "vacuum"), "299,792,458 m/s (≈ 3 × 10⁸ m/s)", "The speed of light in vacuum is an exact universal constant c = 299,792,458 m/s."),
        AcademicFact(SubjectCategory.PHYSICS, listOf("acceleration due to gravity", "earth"), "9.8 m/s² (9.81 m/s²)", "Standard gravitational acceleration near Earth's surface is approximately 9.81 m/s²."),
        AcademicFact(SubjectCategory.PHYSICS, listOf("newton", "first law", "inertia"), "Law of Inertia", "An object remains at rest or in uniform motion unless acted on by a net external force."),
        AcademicFact(SubjectCategory.PHYSICS, listOf("ohm", "law", "formula"), "V = I × R", "Voltage across an ohmic conductor is proportional to current times resistance."),

        // Chemistry
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("ph", "neutral", "pure water"), "7", "At 25°C, pure water has [H⁺] = 10⁻⁷ M, giving a neutral pH of 7."),
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("avogadro", "number", "constant"), "6.022 × 10²³ mol⁻¹", "One mole contains 6.02214076 × 10²³ elementary entities."),
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("most abundant gas", "atmosphere"), "Nitrogen (≈ 78%)", "Earth's dry atmosphere is ~78% nitrogen, ~21% oxygen, and ~0.93% argon."),
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("chemical formula", "water"), "H₂O", "Water consists of two hydrogen atoms covalently bonded to one oxygen atom.", listOf("h2o")),
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("chemical formula", "common salt", "table salt"), "NaCl (Sodium chloride)", "Table salt is sodium chloride (NaCl).", listOf("nacl")),
        AcademicFact(SubjectCategory.CHEMISTRY, listOf("hardest", "natural", "substance"), "Diamond", "Diamond's tetrahedral covalent carbon lattice makes it the hardest natural mineral (10 on Mohs scale)."),

        // Astronomy
        AcademicFact(SubjectCategory.ASTRONOMY, listOf("largest planet", "solar system"), "Jupiter", "Jupiter is the largest planet in the Solar System by both mass and radius."),
        AcademicFact(SubjectCategory.ASTRONOMY, listOf("closest planet", "sun"), "Mercury", "Mercury orbits closest to the Sun with an orbital period of ~88 Earth days."),
        AcademicFact(SubjectCategory.ASTRONOMY, listOf("red planet"), "Mars", "Mars appears reddish due to iron oxide (rust) dust covering its surface."),
        AcademicFact(SubjectCategory.ASTRONOMY, listOf("hottest planet"), "Venus", "Venus is the hottest planet (~465°C) due to a dense CO₂ runaway greenhouse atmosphere."),
        AcademicFact(SubjectCategory.ASTRONOMY, listOf("nearest star", "earth", "sun"), "The Sun (next nearest: Proxima Centauri)", "The Sun is Earth's star; Proxima Centauri is the closest star beyond the Solar System (~4.24 light-years)."),

        // Geography
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "france"), "Paris", "Paris is the capital and largest city of France."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "japan"), "Tokyo", "Tokyo is the capital of Japan."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "india"), "New Delhi", "New Delhi is the capital of India."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "united kingdom", "uk", "england"), "London", "London is the capital of the United Kingdom."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "usa", "united states"), "Washington, D.C.", "Washington, D.C. is the federal capital of the United States."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "germany"), "Berlin", "Berlin is the capital of Germany."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "italy"), "Rome", "Rome is the capital of Italy."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "australia"), "Canberra", "Canberra is the federal capital of Australia."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "canada"), "Ottawa", "Ottawa is the capital of Canada."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("capital", "brazil"), "Brasília", "Brasília has been Brazil's capital since 1960."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("largest ocean"), "Pacific Ocean", "The Pacific Ocean covers about one-third of Earth's surface."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("largest continent"), "Asia", "Asia is the largest continent by both land area (~44.5M km²) and population."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("highest mountain", "peak", "world"), "Mount Everest", "Mount Everest (8,848.86 m) in the Himalayas is Earth's highest peak above sea level."),
        AcademicFact(SubjectCategory.GEOGRAPHY, listOf("longest river"), "Nile (or Amazon by some measurements)", "The Nile (~6,650 km) is traditionally cited as longest; the Amazon (~6,400–7,000 km) has the largest discharge."),

        // History
        AcademicFact(SubjectCategory.HISTORY, listOf("world war ii", "end", "ended", "year"), "1945", "World War II ended in 1945 (May in Europe, September in the Pacific)."),
        AcademicFact(SubjectCategory.HISTORY, listOf("world war i", "start", "began", "year"), "1914 (1914–1918)", "World War I began in July 1914 and ended with the Armistice in November 1918."),
        AcademicFact(SubjectCategory.HISTORY, listOf("french revolution", "year", "began"), "1789", "The French Revolution began in 1789 with the Estates-General and Storming of the Bastille."),
        AcademicFact(SubjectCategory.HISTORY, listOf("united nations", "founded", "established"), "1945 (October 24, 1945)", "The United Nations Charter entered into force on October 24, 1945."),
        AcademicFact(SubjectCategory.HISTORY, listOf("magna carta", "signed", "year"), "1215", "King John sealed Magna Carta at Runnymede in 1215."),
        AcademicFact(SubjectCategory.HISTORY, listOf("india", "independence", "year"), "1947 (August 15, 1947)", "India gained independence on August 15, 1947."),

        // Civics & Political Science
        AcademicFact(SubjectCategory.CIVICS, listOf("three branches", "government"), "Legislative, Executive, and Judicial", "Separation of powers divides government into law-making (legislative), enforcing (executive), and interpreting (judicial) branches."),
        AcademicFact(SubjectCategory.POLITICAL_SCIENCE, listOf("sovereignty", "meaning", "define"), "Supreme authority within a territory", "Sovereignty is a state's supreme, independent authority over its own affairs without external control."),

        // Economics
        AcademicFact(SubjectCategory.ECONOMICS, listOf("gdp", "stand", "full form"), "Gross Domestic Product", "GDP measures the total market value of all final goods and services produced within a country in a given period."),
        AcademicFact(SubjectCategory.ECONOMICS, listOf("opportunity cost", "define", "meaning"), "Value of the next best alternative forgone", "Opportunity cost represents the benefits lost from the next highest-valued alternative not chosen."),
        AcademicFact(SubjectCategory.ECONOMICS, listOf("inflation", "meaning", "define"), "Sustained rise in general price level", "Inflation decreases the purchasing power of a currency over time as prices broadly rise."),
        AcademicFact(SubjectCategory.ECONOMICS, listOf("law of demand"), "Inverse relationship between price and quantity demanded", "Ceteris paribus, as a good's price rises, quantity demanded falls (and vice versa)."),

        // Computer Science
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("binary search", "time complexity", "big o"), "O(log n)", "Binary search halves a sorted array at each step, running in O(log n) worst-case time."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("merge sort", "time complexity"), "O(n log n)", "Merge sort runs in O(n log n) time across best, average, and worst cases."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("fifo", "data structure"), "Queue", "A Queue follows First-In, First-Out (FIFO) ordering."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("lifo", "data structure"), "Stack", "A Stack follows Last-In, First-Out (LIFO) ordering."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("cpu", "full form", "stand"), "Central Processing Unit", "The CPU fetches, decodes, and executes program instructions."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("http", "full form", "stand"), "Hypertext Transfer Protocol", "HTTP is the application-layer protocol powering hypermedia exchange on the Web."),
        AcademicFact(SubjectCategory.COMPUTER_SCIENCE, listOf("bits in a byte", "how many bits"), "8 bits", "One standard byte equals 8 bits (256 distinct values)."),

        // Environmental Science
        AcademicFact(SubjectCategory.ENVIRONMENTAL_SCIENCE, listOf("ozone layer", "protects", "uv"), "Ultraviolet (UV) radiation", "Stratospheric ozone absorbs most harmful UV-B and UV-C solar radiation."),
        AcademicFact(SubjectCategory.ENVIRONMENTAL_SCIENCE, listOf("greenhouse gas", "global warming"), "Carbon dioxide (CO₂), Methane (CH₄), Nitrous oxide (N₂O)", "Greenhouse gases trap outgoing infrared radiation, warming Earth's lower atmosphere."),

        // Literature
        AcademicFact(SubjectCategory.LITERATURE, listOf("romeo and juliet", "wrote", "author"), "William Shakespeare", "William Shakespeare wrote Romeo and Juliet around 1595."),
        AcademicFact(SubjectCategory.LITERATURE, listOf("hamlet", "wrote", "author"), "William Shakespeare", "Hamlet is a tragedy written by William Shakespeare around 1600."),
        AcademicFact(SubjectCategory.LITERATURE, listOf("1984", "wrote", "author"), "George Orwell", "George Orwell published the dystopian novel Nineteen Eighty-Four (1984) in 1949."),
        AcademicFact(SubjectCategory.LITERATURE, listOf("odyssey", "wrote", "author"), "Homer", "The Odyssey is an ancient Greek epic poem attributed to Homer."),
        AcademicFact(SubjectCategory.LITERATURE, listOf("pride and prejudice", "wrote", "author"), "Jane Austen", "Jane Austen published Pride and Prejudice in 1813.")
    )
}
