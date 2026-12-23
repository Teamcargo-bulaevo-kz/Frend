package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelRoutesTest {

    private val g = ModelRoutes.GROQ
    private val gem = ModelRoutes.GEMINI
    private val or = ModelRoutes.OPENROUTER
    private val all = setOf(g, gem, or)

    private fun plan(role: String, keys: Set<String> = all, main: String = "", rest: Map<String, Long> = emptyMap(), prefer: String? = null,
                     available: Map<String, List<String>> = emptyMap()) =
        ModelRoutes.plan(role, keys, available, main, "my-model", rest, 1000, prefer).map { it.model }

    @Test fun quickToGroqDeepToGemini() {
        assertEquals("openai/gpt-oss-120b", plan(ModelRoutes.FAST).first())
        assertEquals("gemini-3.5-flash-lite", plan(ModelRoutes.FAST)[1])
        assertEquals("gemini-3.8-flash", plan(ModelRoutes.SMART).first())
        assertEquals("gemini-3.6-flash", plan(ModelRoutes.GOOD).first())
        // OpenRouter на простое — в самом конце
        assertTrue(plan(ModelRoutes.FAST).last().endsWith(":free"))
        assertEquals(ModelRoutes.SMART, ModelRoutes.roleFor("high")); assertEquals(ModelRoutes.FAST, ModelRoutes.roleFor(null))
    }

    @Test fun onlyGroqStillWorksAndHasSpares() {
        assertEquals(listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b"), plan(ModelRoutes.SMART, setOf(g)))
        assertEquals(listOf("qwen/qwen3.8-27b"), plan(ModelRoutes.VISION, setOf(g)))
        assertTrue(plan(ModelRoutes.FAST, emptySet()).isEmpty())
    }

    @Test fun restingMainAndPrefer() {
        assertEquals("qwen/qwen3.8-27b", plan(ModelRoutes.FAST, setOf(g), rest = mapOf("$g|openai/gpt-oss-120b" to 5000L)).first())
        assertTrue(plan(ModelRoutes.SMART, rest = mapOf(gem to 5000L)).none { it.startsWith("gemini") })
        assertEquals("gemini-3.8-flash", plan(ModelRoutes.SMART, rest = mapOf(gem to 500L)).first())
        assertTrue(plan(ModelRoutes.FAST, main = gem).first().startsWith("gemini"))
        assertEquals("gemini-3.8-flash", plan(ModelRoutes.FAST, prefer = "$gem|gemini-3.8-flash").first())
        assertEquals("openai/gpt-oss-120b", plan(ModelRoutes.FAST, prefer = "$gem|gemini-3.8-flash", rest = mapOf("$gem|gemini-3.8-flash" to 5000L)).first())
        assertEquals(listOf("my-model"), plan(ModelRoutes.GOOD, setOf(ModelRoutes.CUSTOM)))
    }

    @Test fun newModelsArePickedUpOldOnesDropped() {
        val ids = listOf("gemini-4.1-flash", "gemini-3.8-flash", "gemini-4-flash-lite", "gemini-4.1-flash-image", "gemini-3.1-pro-preview", "gemini-10-flash")
        assertEquals(listOf("gemini-10-flash", "gemini-4.1-flash", "gemini-4-flash-lite"), ModelRoutes.models(gem, ids, ModelRoutes.SMART))
        assertEquals(listOf("openai/gpt-oss-120b", "qwen/qwen4"), ModelRoutes.models(g, listOf("openai/gpt-oss-120b", "openai/gpt-oss-safeguard-20b", "whisper", "qwen/qwen3.8-27b", "qwen/qwen4"), ModelRoutes.FAST))
        assertEquals(3, ModelRoutes.models(g, listOf("whisper"), ModelRoutes.FAST).size)
        assertEquals(listOf("x/new:free"), ModelRoutes.models(or, listOf("x/new:free", "y/paid"), ModelRoutes.FAST))
        val json = """{"data":[{"id":"a:free","supported_parameters":["tools"]},{"id":"b:free","supported_parameters":["top_p"]},{"id":"c","supported_parameters":["tools"]}]}"""
        assertEquals(listOf("a:free"), ModelRoutes.parseModels(or, json))
        assertEquals(listOf("gemini-3.8-flash"), ModelRoutes.parseModels(gem, """{"data":[{"id":"models/gemini-3.8-flash"}]}"""))
    }

    private fun rest(s: String, code: Int, body: String, h: Map<String, String> = emptyMap()) = ModelRoutes.rest(s, code, h, body, 1000, 7_200_000)

    @Test fun howLongToRest() {
        assertEquals(ModelRoutes.Rest(3_600_000, true), rest(gem, 400, "Please pass a valid API key"))
        assertEquals(7_200_000L, rest(gem, 429, """quotaId: "GenerateRequestsPerDayPerProjectPerModel-FreeTier" "retryDelay": "34s"""")!!.ms)
        assertEquals(34_000L, rest(gem, 429, """"retryDelay": "34s"""")!!.ms)
        assertEquals(24 * 3_600_000L, rest(gem, 429, "Quota exceeded, limit: 0, model: x")!!.ms)
        assertEquals(7_660L, rest(g, 429, "Rate limit on tokens per minute (TPM). Please try again in 7.66s.")!!.ms)
        assertEquals(12_000L, rest(g, 429, "", mapOf("retry-after" to "12"))!!.ms)
        val daily = rest(or, 429, "Rate limit exceeded: free-models-per-day", mapOf("x-ratelimit-reset" to "901000"))!!
        assertEquals(900_000L, daily.ms); assertTrue(daily.all)
        assertEquals(24 * 3_600_000L, rest(g, 404, "model does not exist")!!.ms)
        assertEquals(ModelRoutes.Rest(600_000, true), rest(or, 404, "No endpoints found matching your data policy"))
        assertNull(rest(g, 400, "bad schema")); assertNull(rest(g, 413, "Request too large"))
    }

    private fun convo(by: String) = JSONArray()
        .put(JSONObject().put("role", "system").put("content", "A"))
        .put(JSONObject().put("role", "user").put("content", "привет"))
        .put(JSONObject().put("role", "system").put("content", "B"))
        .put(JSONObject().put("role", "assistant").put("content", JSONObject.NULL).put("reasoning", "думаю").put(ModelRoutes.MADE_BY, by)
            .put("tool_calls", JSONArray()
                .put(JSONObject().put("id", "c1").put("type", "function").put("function", JSONObject().put("name", "f").put("arguments", "{}")))
                .put(JSONObject().put("id", "c2").put("type", "function").put("function", JSONObject().put("name", "h").put("arguments", "")))))
        .put(JSONObject().put("role", "tool").put("tool_call_id", "c2").put("content", "ок"))

    @Test fun messagesFitTheService() {
        val src = convo("$g|openai/gpt-oss-120b")
        val before = src.toString()
        val x = ModelRoutes.adapt(src, ModelRoutes.Route(gem, "gemini-3.8-flash"))
        assertEquals("исходные сообщения не меняются", before, src.toString())
        assertEquals("A\n\nB", x.getJSONObject(0).getString("content"))
        assertEquals(4, x.length())
        val a = x.getJSONObject(2)
        assertFalse(a.has("content") || a.has("reasoning") || a.has(ModelRoutes.MADE_BY))
        val calls = a.getJSONArray("tool_calls")
        assertEquals("skip_thought_signature_validator", calls.getJSONObject(0).getJSONObject("extra_content").getJSONObject("google").getString("thought_signature"))
        assertFalse(calls.getJSONObject(1).has("extra_content"))
        assertEquals("{}", calls.getJSONObject(1).getJSONObject("function").getString("arguments"))
        assertEquals("h", x.getJSONObject(3).getString("name"))
        // Свой сервис: служебные поля остаются, отметка в сеть не уходит
        val own = ModelRoutes.adapt(src, ModelRoutes.Route(g, "openai/gpt-oss-120b"))
        assertEquals(5, own.length()); assertTrue(own.getJSONObject(3).has("reasoning")); assertFalse(own.toString().contains(ModelRoutes.MADE_BY))
        assertEquals("$g|openai/gpt-oss-120b", ModelRoutes.lastMaker(src))
    }

    @Test fun bodies() {
        val m = JSONArray().put(JSONObject().put("role", "user").put("content", "x"))
        val a = ModelRoutes.body(ModelRoutes.Route(g, "openai/gpt-oss-120b"), m, null, "low", 1000, true)
        assertEquals("low", a.getString("reasoning_effort")); assertEquals(1000, a.getInt("max_completion_tokens"))
        val b = ModelRoutes.body(ModelRoutes.Route(gem, "gemini-3.8-flash"), m, null, "high", 1000, true)
        assertEquals("high", b.getString("reasoning_effort")); assertEquals(9000, b.getInt("max_tokens"))
        val c = ModelRoutes.body(ModelRoutes.Route(or, "x:free"), m, null, "high", 1000, true)
        assertEquals("high", c.getJSONObject("reasoning").getString("effort")); assertFalse(c.has("reasoning_effort"))
        assertEquals(setOf("model", "messages"), ModelRoutes.body(ModelRoutes.Route(gem, "g"), m, null, "high", 1, false).keySet())
    }

    @Test fun streamKeepsGeminiSignatureAndParallelCalls() {
        val s = StreamAssembler()
        fun call(id: String, name: String, extra: String = "") =
            s.line("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","function":{"name":"$name","arguments":"{\"a\":1}"}$extra}]}}]}""")
        call("a", "one", ""","extra_content":{"google":{"thought_signature":"S"}}"""); call("b", "two")
        assertEquals(listOf("one", "two"), s.toolCalls().map { it.second })
        val calls = s.assistantMessage().getJSONArray("tool_calls")
        assertEquals("S", calls.getJSONObject(0).getJSONObject("extra_content").getJSONObject("google").getString("thought_signature"))
        assertFalse(calls.getJSONObject(1).has("extra_content"))
        assertEquals("""{"a":1}""", calls.getJSONObject(1).getJSONObject("function").getString("arguments"))
    }

    @Test fun toolsFitGemini() {
        val m = JSONArray().put(JSONObject().put("role", "user").put("content", "x"))
        for (src in listOf(Tools.all, Tools.compact)) {
            val out = ModelRoutes.body(ModelRoutes.Route(gem, "g"), m, src, null, null, true).getJSONArray("tools")
            assertEquals(src.length(), out.length())
            for (i in 0 until out.length()) {
                val f = out.getJSONObject(i).getJSONObject("function")
                val p = f.optJSONObject("parameters") ?: continue
                val props = p.getJSONObject("properties")
                assertTrue(f.getString("name"), props.length() > 0)
                p.optJSONArray("required")?.let { r -> for (j in 0 until r.length()) assertTrue(f.getString("name") + "." + r.getString(j), props.has(r.getString(j))) }
                assertTrue(f.getString("name"), Regex("[A-Za-z0-9_-]{1,64}").matches(f.getString("name")))
            }
        }
    }

    @Test fun keysAndNames() {
        assertNull(ModelRoutes.cleanKey("https://aistudio.google.com/apikey"))
        assertEquals(g, ModelRoutes.keyOwner("gsk_abc")); assertEquals(or, ModelRoutes.keyOwner("sk-or-v1-abc")); assertNull(ModelRoutes.keyOwner("AQ.abc"))
        assertEquals("AIzaSyA1234567890abc", ModelRoutes.cleanKey("  \"AIzaSyA1234567890abc\"\n"))
        assertNull(ModelRoutes.cleanKey("мой ключ от дома 12345")); assertNull(ModelRoutes.cleanKey("short")); assertNull(ModelRoutes.cleanKey("два слова через пробел тут"))
        assertEquals("https://api.x.ai/v1", ModelRoutes.cleanBase("https://api.x.ai/v1/chat/completions/"))
        assertNull(ModelRoutes.cleanBase("http://api.x.ai/v1")); assertNull(ModelRoutes.cleanBase("https://a@b.c/v1"))
        assertEquals("Gemini 3.8 Flash", ModelRoutes.nice("gemini-3.8-flash")); assertEquals("GPT OSS 120b", ModelRoutes.nice("openai/gpt-oss-120b"))
        assertEquals("ответ", ModelRoutes.clean("<think>долго</think>\nответ"))
        val meta = AnswerMeta.parse(AnswerMeta.build("model", "разговор" + AnswerMeta.BY + "Gemini 3.8 Flash", emptyList(), 0, "", emptyList()))!!
        assertTrue(AnswerMeta.line(meta).endsWith("Gemini 3.8 Flash"))
    }
}
