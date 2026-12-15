package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.62: понимание по смыслу без интернета — синонимы, разговорные слова, учёба на переформулировках. */
class MeaningTest {

    private val intents = IntentModel.parseTsv(File("src/main/assets/brain/intents.tsv").readText())
    private val massive = IntentModel.parseTsv(File("src/main/assets/brain/massive_ru.tsv").readText())
    private val syn = Synonyms.parseTsv(File("src/main/assets/brain/synonyms.tsv").readText())
    private val plain = IntentModel(intents + massive)
    private val smart = IntentModel(intents + massive, syn)

    @Test fun dictionaryAndRewrite() {
        assertEquals("включи", syn["вруби"])
        assertEquals("вайфай", syn["wi fi"])
        assertEquals("включи музыку", Synonyms.rewrite("Вруби музон", syn))
        assertEquals("включи вайфай", Synonyms.rewrite("вруби wi-fi", syn))
        assertEquals("скажи привет", Synonyms.rewrite("скажи привет", syn))
        // Каждое слово-вариант встречается в словаре один раз (иначе неоднозначно)
        val lines = File("src/main/assets/brain/synonyms.tsv").readLines().filter { it.contains('\t') && !it.startsWith("#") }
        val variants = lines.flatMap { it.substringAfter('\t').split('|') }
        assertEquals(variants.size, variants.distinct().size)
    }

    @Test fun slangIsUnderstood() {
        val cases = mapOf(
            "вруби музон" to "включи музыку",
            "врубани фонарь" to "включи фонарик",
            "вырубай инет" to "отключи мобильный интернет",
            "сделай скрин" to "сделай скриншот",
            "погромчей" to "громче",
            "выруби синезуб" to "выключи блютуз"
        )
        val wrong = cases.filter { (t, c) -> smart.predict(t)?.canonical != c }.map { (t, c) -> "$t → ${smart.predict(t)?.canonical} (ждал $c)" }
        assertTrue("не понял: $wrong", wrong.isEmpty())
    }

    @Test fun synonymsDoNotBreakExistingExamples() {
        fun share(m: IntentModel) = intents.filter { (c, t) -> t != c }.count { (c, t) -> m.predict(t)?.canonical != c }.toDouble() / intents.size
        val before = share(plain); val after = share(smart)
        assertTrue("было $before, стало $after", after <= before + 0.01 && after < 0.12)
    }

    @Test fun learnsFromRephrase() {
        assertEquals("вжарь" to "включи", Synonyms.align("вжарь музыку", "включи музыку"))
        assertEquals("вжарь" to "включи", Synonyms.align("ну вжарь музыку пожалуйста", "включи музыку"))
        assertNull(Synonyms.align("включай музыку", "включи музыку"))       // однокоренные
        assertNull(Synonyms.align("вжарь музыку громко", "включи музыку тихо")) // два отличия
        assertNull(Synonyms.align("погода", "включи музыку"))               // ничего общего
        assertNull(Synonyms.align("громкость 5", "громкость 7"))            // числа
        val vocab = smart.vocabulary
        assertTrue("включи" in vocab)
        assertTrue(Synonyms.acceptable("вжарь" to "включи", vocab, syn))
        assertFalse(Synonyms.acceptable("музыку" to "песню", vocab, syn))  // обычное слово не переопределяю
        // Выученное слово сразу работает
        val learned = IntentModel(intents + massive, syn + ("вжарь" to "включи"))
        assertEquals("включи музыку", learned.predict("вжарь музон")?.canonical)
    }
}
