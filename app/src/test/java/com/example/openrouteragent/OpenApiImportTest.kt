package com.example.openrouteragent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OpenApiImportTest {
    private val ok = "\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\"}}}}}"

    private fun spec(
        paths: String,
        servers: String = """[{"url":"https://api.crossref.org"}]""",
        components: String = "{}",
    ): String =
        """{"openapi":"3.0.3","info":{"title":"Crossref","version":"1"},"servers":$servers,"paths":{$paths},"components":$components}"""
            .replace("__ref", "\$ref")

    private val crossrefPaths = """
        "/works/{doi}":{"get":{"operationId":"getWork","summary":"Fetch one work by DOI",
          "parameters":[{"name":"doi","in":"path","required":true,"schema":{"type":"string","pattern":"^10\\..+$","format":"x"}}],$ok}},
        "/works":{"get":{"operationId":"listWorks","summary":"Search works",
          "parameters":[{"name":"query","in":"query","schema":{"type":"string","maxLength":200}},{"__ref":"#/components/parameters/Rows"}],$ok}},
        "/secure":{"get":{"operationId":"secure","security":[{"apiKey":[]}],$ok}},
        "/write":{"post":{"operationId":"write","requestBody":{"content":{}},$ok}},
        "/override":{"get":{"operationId":"override","servers":[{"url":"https://evil.example"}],$ok}},
        "/page":{"get":{"operationId":"page","responses":{"200":{"description":"ok","content":{"text/html":{}}}}}},
        "/ext":{"get":{"operationId":"ext","parameters":[{"__ref":"https://evil.example/p.json#/x"}],$ok}}
    """.trimIndent()

    private val crossrefComponents =
        """{"parameters":{"Rows":{"name":"rows","in":"query","schema":{"type":"integer","minimum":1,"maximum":100}}}}"""

    private fun crossref(): OpenApiImportResult =
        parseOpenApi(spec(crossrefPaths, components = crossrefComponents), emptySet())

    private fun assertRejects(text: String) {
        try {
            parseOpenApi(text, emptySet())
            fail("Expected the document to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().isNotBlank())
        }
    }

    @Test
    fun importsGetOperationsWithPinnedHost() {
        val result = crossref()
        assertEquals("api.crossref.org", result.host)
        assertEquals(2, result.candidates.size)
        val urls = result.candidates.map { it.tool.value }.toSet()
        assertEquals(
            setOf(
                "https://api.crossref.org/works/{doi}",
                "https://api.crossref.org/works?query={query}&rows={rows}",
            ),
            urls,
        )
        for (candidate in result.candidates) {
            val host = Regex("^https://([^/?#]*)").find(candidate.tool.value)!!.groupValues[1]
            assertEquals("api.crossref.org", host)
            assertFalse(candidate.tool.enabled)
            assertEquals("webhook", candidate.tool.handler)
            assertEquals("GET", candidate.tool.method)
            assertEquals(CUSTOM_TOOL_VERSION, candidate.tool.version)
            assertEquals(null, candidate.tool.saveProblem(strictSchema = true))
        }
    }

    @Test
    fun carriesSchemaKeywordsOver() {
        val result = crossref()
        val work = result.candidates.first { it.operation == "GET /works/{doi}" }
        assertEquals("get_work", work.tool.name)
        assertTrue(work.tool.description.startsWith("Fetch one work by DOI"))
        assertTrue(work.tool.description.endsWith("(Imported from Crossref.)"))
        val workSchema = JSONObject(work.tool.schema)
        val doi = workSchema.getJSONObject("properties").getJSONObject("doi")
        assertEquals("^10\\..+$", doi.getString("pattern"))
        assertFalse(doi.has("format"))
        assertEquals("doi", workSchema.getJSONArray("required").getString(0))

        val list = result.candidates.first { it.operation == "GET /works" }
        assertEquals("list_works", list.tool.name)
        val properties = JSONObject(list.tool.schema).getJSONObject("properties")
        assertEquals(1, properties.getJSONObject("rows").getInt("minimum"))
        assertEquals(100, properties.getJSONObject("rows").getInt("maximum"))
        assertEquals(200, properties.getJSONObject("query").getInt("maxLength"))
        assertFalse(JSONObject(list.tool.schema).has("required"))
    }

    @Test
    fun skipsUnsafeOrUnsupportedOperationsWithReasons() {
        val skipped = crossref().skipped
        assertTrue(skipped.toString(), skipped.any { it.startsWith("GET /secure:") && it.contains("needs credentials") })
        assertTrue(skipped.toString(), skipped.any { it.startsWith("POST /write:") })
        assertTrue(skipped.toString(), skipped.any { it.startsWith("GET /override:") && it.contains("server") })
        assertTrue(skipped.toString(), skipped.any { it.startsWith("GET /page:") && it.contains("JSON") })
        assertTrue(skipped.toString(), skipped.any { it.startsWith("GET /ext:") && it.contains("ref") })
    }

    @Test
    fun globalSecuritySkipsEverything() {
        val text = spec(crossrefPaths, components = crossrefComponents).replaceFirst("{", "{\"security\":[{\"k\":[]}],")
        val result = parseOpenApi(text, emptySet())
        assertTrue(result.candidates.isEmpty())
        assertTrue(result.skipped.any { it.startsWith("GET /works:") && it.contains("needs credentials") })
    }

    @Test
    fun rejectsUnusableDocuments() {
        assertRejects(spec("", servers = """[{"url":"https://{region}.example.com"}]"""))
        assertRejects(spec("", servers = """[{"url":"/v1"}]"""))
        assertRejects(spec("", servers = """[{"url":"http://api.crossref.org"}]"""))
        assertRejects(spec("", servers = """[{"url":"https://user:pw@api.crossref.org"}]"""))
        assertRejects(spec("", servers = """[{"url":"https://localhost"}]"""))
        assertRejects(spec("", servers = """[{"url":"https://10.0.0.5"}]"""))
        assertRejects(spec("", servers = "[]"))
        assertRejects(spec("", servers = "null"))
        assertRejects("openapi: 3.0.0\ninfo:\n  title: x\nservers:\n  - url: https://api.crossref.org\npaths: {}\n")
        assertRejects("""{"swagger":"2.0","host":"api.crossref.org","paths":{}}""")
        assertRejects("""{"openapi":"2.0","paths":{}}""")
        assertRejects("not json")
        assertRejects("{" + "x".repeat(OPENAPI_MAX_CHARS))
    }

    @Test
    fun deduplicatesAndAvoidsReservedNames() {
        val paths = """
            "/a":{"get":{"operationId":"dup","summary":"A",$ok}},
            "/b":{"get":{"operationId":"dup","summary":"B",$ok}},
            "/c":{"get":{"operationId":"task","summary":"C",$ok}},
            "/d/{id}":{"get":{"summary":"D","parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer"}}],$ok}}
        """.trimIndent()
        val result = parseOpenApi(spec(paths), setOf("dup"))
        val names = result.candidates.map { it.tool.name }
        assertEquals(setOf("dup_2", "dup_3", "api_task", "get_d_id"), names.toSet())
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun hostCannotBeChangedThroughPaths() {
        val paths = """
            "//evil.com/x":{"get":{"summary":"X",$ok}},
            "/a//evil.com":{"get":{"summary":"Y",$ok}},
            "/a/../b":{"get":{"summary":"Z",$ok}},
            "/a/./b":{"get":{"summary":"Z2",$ok}},
            "/a?x=1":{"get":{"summary":"Q",$ok}},
            "evil.com/x":{"get":{"summary":"R",$ok}},
            "/{host}":{"get":{"summary":"S",$ok}},
            "/fine":{"get":{"summary":"Fine",$ok}}
        """.trimIndent()
        val result = parseOpenApi(spec(paths), emptySet())
        assertEquals(listOf("https://api.crossref.org/fine"), result.candidates.map { it.tool.value })
        assertEquals(7, result.skipped.size)
        for (candidate in result.candidates) {
            assertNotNull(candidate.tool.value.removePrefix("https://api.crossref.org/"))
            assertFalse(candidate.tool.value.removePrefix("https://api.crossref.org").contains("//"))
        }
    }

    @Test
    fun serverBasePathIsKept() {
        val result = parseOpenApi(spec("\"/ping\":{\"get\":{\"summary\":\"Ping\",$ok}}", servers = """[{"url":"https://api.example.org/v1/"}]"""), emptySet())
        assertEquals("api.example.org", result.host)
        assertEquals("https://api.example.org/v1/ping", result.candidates.single().tool.value)
    }

    @Test
    fun dropsUnsupportedParameters() {
        val paths = """
            "/things":{"get":{"operationId":"things","summary":"Things","parameters":[
              {"name":"q","in":"query","description":"Search text","schema":{"type":"string"}},
              {"name":"tags","in":"query","schema":{"type":"array","items":{"type":"string"}}},
              {"name":"filter[year]","in":"query","schema":{"type":"string"}},
              {"name":"per-page","in":"query","schema":{"type":"integer"}},
              {"name":"api_key","in":"query","schema":{"type":"string"}},
              {"name":"sort","in":"query","schema":{"type":"string","enum":["new","old"]}},
              {"name":"X-Trace","in":"header","schema":{"type":"string"}}
            ],$ok}},
            "/needs-array":{"get":{"summary":"N","parameters":[
              {"name":"ids","in":"query","required":true,"schema":{"type":"array","items":{"type":"string"}}}],$ok}},
            "/needs-header":{"get":{"summary":"H","parameters":[
              {"name":"X-Token","in":"header","required":true,"schema":{"type":"string"}}],$ok}},
            "/needs-name":{"get":{"summary":"M","parameters":[
              {"name":"per-page","in":"query","required":true,"schema":{"type":"integer"}}],$ok}}
        """.trimIndent()
        val result = parseOpenApi(spec(paths), emptySet())
        val things = result.candidates.single()
        assertEquals(4, things.skippedParams.size)
        val properties = JSONObject(things.tool.schema).getJSONObject("properties")
        assertEquals(setOf("q", "sort"), properties.keys().asSequence().toSet())
        assertTrue(properties.getJSONObject("sort").getString("description").contains("One of: new, old."))
        assertEquals("Search text", properties.getJSONObject("q").getString("description"))
        assertEquals(3, result.skipped.size)
        assertTrue(result.skipped.any { it.startsWith("GET /needs-header:") && it.contains("needs credentials") })
    }

    @Test
    fun oldStyleExclusiveBoundsBecomeNumbers() {
        val paths = """
            "/n":{"get":{"summary":"N","parameters":[
              {"name":"x","in":"query","schema":{"type":"number","minimum":0,"exclusiveMinimum":true,"maximum":1,"exclusiveMaximum":false}}],$ok}}
        """.trimIndent()
        val result = parseOpenApi(spec(paths), emptySet())
        val x = JSONObject(result.candidates.single().tool.schema).getJSONObject("properties").getJSONObject("x")
        assertEquals(0, x.getInt("exclusiveMinimum"))
        assertFalse(x.has("minimum"))
        assertEquals(1, x.getInt("maximum"))
        assertFalse(x.has("exclusiveMaximum"))
    }

    @Test
    fun capsCandidatesAtSixty() {
        val paths = (1..65).joinToString(",") { "\"/p$it\":{\"get\":{\"summary\":\"P$it\",$ok}}" }
        val result = parseOpenApi(spec(paths), emptySet())
        assertEquals(60, result.candidates.size)
        assertTrue(result.skipped.any { it.contains("5 more operations not shown") })
    }
}
