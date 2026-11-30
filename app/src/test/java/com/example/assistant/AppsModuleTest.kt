package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppsModuleTest {

    @Test fun protectsMoneyAndPasswords() {
        for ((pkg, label) in listOf("kz.kaspi.mobile" to "Kaspi.kz", "ru.sberbankmobile" to "СберБанк", "com.idamob.tinkoff.android" to "Т-Банк",
                "kz.halyk.onlinebank" to "Halyk", "com.google.android.apps.authenticator2" to "Authenticator", "com.x8bit.bitwarden" to "Bitwarden",
                "ru.rostel" to "Госуслуги", "com.binance.dev" to "Binance", "com.google.android.apps.walletnfcrel" to "Кошелёк")) {
            assertTrue("$pkg должен быть защищён", AppCatalog.sensitive(pkg, label))
        }
        for ((pkg, label) in listOf("com.whatsapp" to "WhatsApp", "org.telegram.messenger" to "Telegram", "com.google.android.youtube" to "YouTube",
                "com.zhiliaoapp.musically" to "TikTok", "com.android.chrome" to "Chrome")) {
            assertFalse("$pkg не должен быть защищён", AppCatalog.sensitive(pkg, label))
        }
        // ручные правки владельца важнее правил
        assertFalse(AppCatalog.sensitive("kz.kaspi.mobile", "Kaspi", allow = setOf("kz.kaspi.mobile")))
        assertTrue(AppCatalog.sensitive("com.whatsapp", "WhatsApp", block = setOf("com.whatsapp")))
    }

    @Test fun preinstalledAppKnowledgeIsValid() {
        val known = AppCatalog.parseKnown(File("src/main/assets/brain/apps.json").readText())
        assertTrue(known.size >= 10)
        val names = known.map { it.name }
        assertTrue(names.containsAll(listOf("WhatsApp", "Telegram", "YouTube", "TikTok")))
        for (k in known) {
            assertTrue(k.name, k.packages.isNotEmpty() && k.about.isNotBlank())
            val arr = k.scenarios ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                assertEquals(o.getString("name"), o.getJSONArray("steps").length(), AgentScript.parseSteps(o.getJSONArray("steps"), 0).size)
                assertTrue(o.getJSONArray("triggers").length() > 0)
            }
        }
        // фраза с местом попадает в сценарий
        assertEquals(mapOf("x" to "максиму", "y" to "привет как дела"), AgentScript.matchTrigger("напиши в телеграм {x} {y}", "напиши в телеграм максиму привет как дела"))
    }

    @Test fun appCommands() {
        assertEquals("learn" to "telegram", AppCommands.parse("Изучи приложение Telegram"))
        assertEquals("learn" to "мой трекер", AppCommands.parse("научись пользоваться мой трекер"))
        assertEquals("info" to "ютуб музыка", AppCommands.parse("что умеет ютуб музыка"))
        assertEquals("github_owner" to "teamcargo-bulaevo-kz", AppCommands.parse("мой гитхаб teamcargo-bulaevo-kz"))
        assertEquals("protect" to "каспи", AppCommands.parse("защити приложение каспи"))
        assertEquals("unprotect" to "каспи", AppCommands.parse("разреши приложение каспи"))
        assertNull(AppCommands.parse("изучи все приложения"))
        assertNull(AppCommands.parse("разреши доступ к микрофону"))
        assertEquals("apps_learn_all", FeatureCommands.parse("изучи все приложения"))
        assertEquals("apps_learn_current", FeatureCommands.parse("изучи это приложение"))
    }

    @Test fun frendConnectCapabilities() {
        val c = FrendConnect.parseCapabilities("""[{"command":"add_task","title":"Добавить задачу","args":["text","due"],"phrases":["добавь задачу {text}"]},{"title":"без имени"},{"name":"list"}]""")
        assertEquals(listOf("add_task", "list"), c.map { it.command })
        assertEquals(listOf("text", "due"), c[0].args)
        val ui = FrendConnect.parseCapabilities("""[{"command":"open","title":"Открыть","ui":true,"phrases":["открой пульт"]},{"command":"channel","args":["number"],"phrases":["включи канал {number}"]}]""")
        assertTrue(ui[0].ui); assertFalse(ui[1].ui)
        assertEquals(mapOf("number" to "5"), AgentScript.matchTrigger(ui[1].phrases[0], "Включи канал 5"))
        assertTrue(FrendConnect.parseCapabilities("мусор").isEmpty())
        assertTrue(FrendConnect.parseCapabilities(null).isEmpty())
    }

    @Test fun gitHubParsing() {
        assertEquals("com.example.music", GitHubApps.parseApplicationId("android {\n defaultConfig {\n  applicationId = \"com.example.music\"\n }\n}"))
        assertEquals("kz.app.tracker", GitHubApps.parseApplicationId("defaultConfig { applicationId 'kz.app.tracker' }"))
        assertEquals("com.example.lib", GitHubApps.parseApplicationId("android { namespace = \"com.example.lib\" }"))
        assertNull(GitHubApps.parseApplicationId("plugins {}"))
        val repos = GitHubApps.parseRepos("""[{"name":"music","description":"Плеер","default_branch":"main","fork":false,"html_url":"https://github.com/o/music"},
            {"name":"lib","description":null,"default_branch":"master","fork":true,"html_url":"u"}]""")
        assertEquals(2, repos.size); assertEquals("", repos[1].description); assertTrue(repos[1].fork)
        val sum = GitHubApps.parseSummaries("""ок {"music":{"about":"Музыкальный плеер","functions":["моя волна","лайки"]}}""")
        assertEquals("Музыкальный плеер", sum["music"]!!.first); assertEquals(2, sum["music"]!!.second.size)
    }

    @Test fun appLearning() {
        assertTrue(AppLearner.navigable("Чаты", "вкладка"))
        assertTrue(AppLearner.navigable("Настройки", "кнопка"))
        assertFalse(AppLearner.navigable("Аудиозвонок", "кнопка"))
        assertFalse(AppLearner.navigable("Отправить", "кнопка"))
        assertFalse(AppLearner.navigable("Удалить чат", "кнопка"))
        assertFalse(AppLearner.navigable("Сообщение", "поле ввода"))
        assertEquals("Главный экран: Чаты, Звонки; Звонки: Новый звонок", AppLearner.mapText(listOf("Главный экран" to listOf("Чаты", "Звонки"), "Звонки" to listOf("Новый звонок"))))
        val r = AppLearner.parse("""{"about":"Мессенджер","functions":["чаты","звонки"],"scenarios":[
            {"name":"Telegram: избранное","goal":"открыть избранное","triggers":["Открой избранное в телеге"],"steps":[{"action":"open_app","text":"Telegram"},{"action":"tap","text":"Избранное"}]},
            {"name":"пустой","steps":[]}]}""")!!
        assertEquals("Мессенджер", r.about); assertEquals(1, r.scenarios.size)
        assertEquals(listOf("открой избранное в телеге"), r.scenarios[0].phrases)
    }
}
