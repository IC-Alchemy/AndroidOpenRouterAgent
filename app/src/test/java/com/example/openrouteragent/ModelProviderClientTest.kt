package com.example.openrouteragent

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ModelProviderClientTest {
    private val provider = ModelProvider("openuncensored", "OpenUncensored", "https://api.example.com/v1")

    @Test
    fun readsModelsWithPricesAndModalities() {
        val raw = """{"data":[
            {"id":"alpha","context_length":32000,"pricing":{"prompt":"0.00000033","completion":"0.00000132"}},
            {"id":"vision","architecture":{"input_modalities":["text","image"]},"pricing":{"prompt":1e-6,"completion":2e-6}}
        ]}"""
        val models = parseProviderModels(provider, raw)
        assertEquals(listOf("custom/openuncensored/alpha", "custom/openuncensored/vision"), models.map { it.id })
        val alpha = models[0]
        assertEquals("OpenUncensored: alpha", alpha.name)
        assertEquals(32000, alpha.contextLength)
        assertEquals("$0.33 in · $1.32 out per 1M tokens", priceLabel(alpha.pricing))
        assertTrue(alpha.supportsTools)
        assertTrue("max_tokens" in alpha.parameters)
        assertEquals(setOf("text"), alpha.inputModalities)
        assertEquals(setOf("text", "image"), models[1].inputModalities)
        assertEquals("$1 in · $2 out per 1M tokens", priceLabel(models[1].pricing))
    }

    @Test
    fun modelsWithoutAUsablePriceAreStillListed() {
        val raw = """{"data":[
            {"id":"none"},
            {"id":"nul","pricing":null},
            {"id":"text","pricing":{"prompt":"abc","completion":"abc"}},
            {"id":"neg","pricing":{"prompt":"-1","completion":"-1"}}
        ]}"""
        val models = parseProviderModels(provider, raw)
        assertEquals(4, models.size)
        assertTrue(models.all { it.pricing == null })
    }

    @Test
    fun applyPricesOnlyFillsMissingPrices() {
        val own = ModelPricing(1e-6, 2e-6, null)
        val models = listOf(
            CatalogModel("custom/p/a", "P: a", 0, setOf("tools"), pricing = own),
            CatalogModel("custom/p/b", "P: b", 0, setOf("tools")),
            CatalogModel("custom/p/c", "P: c", 0, setOf("tools")),
        )
        val page = mapOf("a" to ModelPricing(9.0, 9.0, null), "b" to ModelPricing(3e-6, 4e-6, null))
        val result = applyPrices(models, page)
        assertEquals(own, result[0].pricing)
        assertEquals(ModelPricing(3e-6, 4e-6, null), result[1].pricing)
        assertNull(result[2].pricing)
    }

    @Test
    fun pricingPageWithoutPricesGivesNothing() {
        assertTrue(parsePricingPage("<html>nothing</html>").isEmpty())
    }

    @Test
    fun readsPricesFromTheRealPricingPageSample() {
        val html = checkNotNull(javaClass.getResource("/uncensoredllm-pricing.html")).readText()
        val prices = parsePricingPage(html)
        val fable = checkNotNull(prices["claude-fable-5.2-uncensored"])
        assertEquals("$4 in · $20 out per 1M tokens", priceLabel(fable))
        assertEquals(0.12e-6, checkNotNull(prices["gemma-3n-e2b-it-uncensored"]).prompt!!, 1e-12)
        // A row whose output price is "flat" has no usable price.
        assertFalse("qwen3.8-2.4t-a95b-uncensored" in prices)
    }

    @Test
    fun perRequestPriceCellsAreNotPerMillionPrices() {
        // The inline row is synthetic (real Aion row with a numeric output); the fixture holds the real Aion row.
        val row = """<tr role="row"><td role="cell" data-label="Model" data-primary="true"><span><a href="/models/aion">Aion</a><span class="ed-meta" style="display:block;margin-top:3px">aion-3.5-mini-uncensored</span></span></td><td role="cell" data-label="Input $/M" data-numeric="true">${'$'}0.13<!-- --> <!-- -->a request</td><td role="cell" data-label="Output $/M" data-sorted="true" data-numeric="true">${'$'}1.00</td></tr>"""
        assertTrue(parsePricingPage("<table><tbody>$row</tbody></table>").isEmpty())
        val html = checkNotNull(javaClass.getResource("/uncensoredllm-pricing.html")).readText()
        assertFalse("aion-3.5-mini-uncensored" in parsePricingPage(html))
    }

    @Test
    fun numericZeroPriceIsFree() {
        val models = parseProviderModels(provider, """{"data":[{"id":"f","pricing":{"prompt":0,"completion":0}}]}""")
        assertEquals("Free", priceLabel(models[0].pricing))
    }

    @Test
    fun modelsListProviderNeverFetchesThePricingPage() = withServer { server, client ->
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m"}]}"""))
        server.enqueue(MockResponse().setBody("<html>unused</html>"))
        val modelsList = local(server).copy(
            priceSource = PriceSource.ModelsList, pricingPageUrl = server.url("/pricing").toString())
        val models = client.models(modelsList)
        assertNull(models[0].pricing)
        assertEquals(1, server.requestCount)
    }

    private fun withServer(block: suspend (MockWebServer, ModelProviderClient) -> Unit) {
        MockWebServer().use { server ->
            runBlocking { block(server, ModelProviderClient(allowHttp = true)) }
        }
    }

    private fun local(server: MockWebServer, key: String = "", page: Boolean = false) = ModelProvider(
        "local", "Local", server.url("/v1/").toString(),
        priceSource = if (page) PriceSource.ModelsListThenPage else PriceSource.ModelsList,
        pricingPageUrl = if (page) " " + server.url("/pricing") + " " else "", apiKey = key
    )

    @Test
    fun sendsNoAuthorizationWithoutAKeyAndBearerWithOne() = withServer { server, client ->
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m"}]}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m"}]}"""))
        client.models(local(server))
        client.models(local(server, key = " sk-test "))
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("/v1/models", first.path!!.substringBefore("?"))
        assertNull(first.getHeader("Authorization"))
        assertEquals("Bearer sk-test", second.getHeader("Authorization"))
    }

    @Test
    fun readsMissingPricesFromThePageWithoutTheKey() = withServer { server, client ->
        val html = checkNotNull(javaClass.getResource("/uncensoredllm-pricing.html")).readText()
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"claude-fable-5.2-uncensored"},{"id":"unknown"}]}"""))
        server.enqueue(MockResponse().setBody(html))
        val models = client.models(local(server, key = "sk-test", page = true))
        assertEquals("$4 in · $20 out per 1M tokens", priceLabel(models[0].pricing))
        assertNull(models[1].pricing)
        server.takeRequest()
        val pageRequest = server.takeRequest()
        assertEquals("/pricing", pageRequest.path)
        assertNull(pageRequest.getHeader("Authorization"))
    }

    @Test
    fun aFailingPricingPageStillReturnsTheModels() = withServer { server, client ->
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"m"}]}"""))
        server.enqueue(MockResponse().setResponseCode(500))
        val models = client.models(local(server, page = true))
        assertEquals(listOf("custom/local/m"), models.map { it.id })
        assertNull(models[0].pricing)
    }

    @Test
    fun statusErrorsNameTheProviderAndNeverTheKey() = withServer { server, client ->
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            client.models(local(server, key = "sk-secret"))
            fail("expected an error")
        } catch (e: ApiStatusException) {
            assertEquals(401, e.code)
            assertTrue(e.message!!.startsWith("Local HTTP 401."))
            assertFalse("sk-secret" in e.message!!)
        }
    }

    @Test
    fun invalidBaseUrlFailsClearlyWithoutARequest() = runBlocking {
        try {
            ModelProviderClient().models(provider.copy(baseUrl = "http://api.example.com/v1", apiKey = "sk-secret"))
            fail("expected an error")
        } catch (e: IOException) {
            assertTrue("base URL" in e.message!!)
            assertFalse("sk-secret" in e.message!!)
        }
    }
}
