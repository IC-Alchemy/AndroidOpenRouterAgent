package com.example.openrouteragent

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomProviderViewModelTest {
    private val studio = ModelProvider("studio", "Studio", "https://studio.example/v1", apiKey = "studio-secret")
    private val lab = ModelProvider("lab", "Lab", "https://lab.example/v1", apiKey = "lab-secret")

    @Test
    fun customOnlyCatalogShowsPricesEvenWhenAnotherProviderFails() = MockWebServer().use { server ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/studio.example/v1/models" -> models()
                "/lab.example/v1/models" -> MockResponse().setResponseCode(401)
                else -> MockResponse().setResponseCode(404)
            }
        }
        val vm = model(server)
        runBlocking { vm.saveSettings(AgentConfig(modelProviders = listOf(lab, studio))) }
        awaitCondition { !vm.catalogLoading }
        assertTrue(vm.providerReady)
        assertFalse(vm.openRouterReady)
        assertEquals("custom/studio/shared/model", vm.selectedModel?.id)
        assertEquals("$1 in · $2 out per 1M tokens", priceLabel(vm.selectedModel?.pricing))
        assertEquals("Billed by Studio. OpenRouter routing doesn't apply.", runBlocking {
            vm.routedPriceFor(checkNotNull(vm.selectedModel).id, vm.config.sdk)
        })
        assertTrue(vm.catalogError.orEmpty().contains("Lab models couldn't load."))
        assertFalse(vm.catalogError.orEmpty().contains(lab.apiKey))
    }

    @Test
    fun updatingAndRemovingProvidersRefreshesTheSelectionWithoutResettingTheChat() = MockWebServer().use { server ->
        val vm = model(server)
        val store = "custom/studio/shared/model"
        val chat = vm.workspace.id
        server.enqueue(models())
        runBlocking { vm.saveSettings(AgentConfig(model = store, modelProviders = listOf(studio))) }
        awaitCondition { !vm.catalogLoading }
        assertEquals(store, vm.selectedModel?.id)
        val updated = studio.copy(apiKey = "studio-replacement")
        server.enqueue(models())
        runBlocking { vm.saveSettings(vm.config.copy(modelProviders = listOf(updated))) }
        awaitCondition { !vm.catalogLoading }
        assertEquals("Bearer ${studio.apiKey}", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
        assertEquals("Bearer ${updated.apiKey}", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))

        server.enqueue(MockResponse().setBody("Hello from Studio"))
        vm.send("Hello")
        awaitCondition { vm.activePrompt == null && vm.workspace.messages.size == 2 }
        assertEquals("Hello from Studio", vm.workspace.messages.last().text)
        assertEquals(store, vm.workspace.messages.last().modelUsed)

        server.enqueue(models())
        runBlocking { vm.saveSettings(vm.config.copy(modelProviders = listOf(lab))) }
        awaitCondition { !vm.catalogLoading }
        assertEquals("custom/lab/shared/model", vm.selectedModel?.id)
        assertEquals(store, vm.config.model)
        assertEquals(chat, vm.workspace.id)
        assertEquals("Hello from Studio", vm.workspace.messages.last().text)

        runBlocking { vm.saveSettings(vm.config.copy(modelProviders = emptyList())) }
        assertNull(vm.selectedModel)
        vm.send("Hello")
        assertTrue(vm.turnError.orEmpty().contains("Settings"))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun keyTestReportsModelAndPriceCountsAndRejectsBlankKeysLocally() = MockWebServer().use { server ->
        val vm = model(server)
        server.enqueue(models())
        assertEquals("Loaded 2 models, 1 with prices.", runBlocking { vm.validateProviderKey(studio) })
        val error = runBlocking { runCatching { vm.validateProviderKey(studio.copy(apiKey = "")) }.exceptionOrNull() }
        assertTrue(error?.message.orEmpty().contains("Studio"))
        assertEquals(1, server.requestCount)
    }

    private fun model(server: MockWebServer): AgentViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().url(server.url("/${request.url.host}${request.url.encodedPath}")).build())
        }.build()
        return AgentViewModel(
            application = app,
            textModerator = null,
            reportClient = ModerationReportClient(),
            client = OpenRouterAgentClient(baseUrl = server.url("/v1/")),
            sdk = TestAgentSdkRuntime(app, server),
            storage = testAgentStorage(app),
            modelProviderClient = ModelProviderClient(http),
        ).also { vm -> awaitCondition { !vm.isLoading } }
    }

    private fun models() = MockResponse().setBody(
        """{"data":[{"id":"shared/model","pricing":{"prompt":"0.000001","completion":"0.000002"}},{"id":"other"}]}"""
    )

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for the custom provider catalog." }
            Thread.sleep(10)
        }
    }
}
