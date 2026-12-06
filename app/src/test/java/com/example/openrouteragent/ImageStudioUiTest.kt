package com.example.openrouteragent

import android.app.Application
import android.os.Looper
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageStudioUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun firstImageRequestOpensThePricedPickerAndKeepsThePrompt() {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = when (request.path) {
                        "/v1/models/user" -> """{"data":[{"id":"$DEFAULT_MODEL","supported_parameters":["tools"]}]}"""
                        "/v1/images/models" -> """
                            {"data":[{"id":"mock/image","name":"Mock Image","architecture":{"output_modalities":["image"]}}]}
                        """.trimIndent()
                        "/v1/images/models/mock/image/endpoints" -> """
                            {"endpoints":[{"pricing":[{"billable":"output_image","unit":"image","cost_usd":0.04}]}]}
                        """.trimIndent()
                        "/v1/images" -> """
                            {"data":[{"media_type":"image/png","b64_json":"$TEST_PNG"}],"usage":{"cost":0.04}}
                        """.trimIndent()
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setBody(response)
                }
            }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val storage = testAgentStorage(app)
            storage.saveConfig(AgentConfig(apiKey = "mock-key"))
            val agent = AgentViewModel(app, null, ModerationReportClient(),
                OpenRouterAgentClient(baseUrl = server.url("/v1/")), TestAgentSdkRuntime(app, server), storage)
            compose.setContent { OpenRouterAgentTheme { OpenRouterAgentScreen(agent) } }
            compose.waitUntil(5_000) { agent.selectedModel?.id == DEFAULT_MODEL }
            assertEquals("", agent.config.imageModel)
            compose.onNodeWithContentDescription("Image studio").performClick()
            compose.onNodeWithText("Describe the image").performTextInput("A blue lighthouse")
            compose.onNode(hasText("Generate image") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .performClick()
            compose.onNodeWithText("Choose default image model").assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithText("$0.04 / image").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(3, server.requestCount)
            compose.onNode(hasText("Mock Image") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .performSemanticsAction(SemanticsActions.OnClick) { it() }
            runCatching {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    !agent.isGeneratingImage && (agent.generatedImages.isNotEmpty() ||
                        agent.imageGenerationError != null || agent.storageError != null)
                }
            }.getOrElse {
                throw AssertionError("Image model ${agent.config.imageModel}, available ${agent.selectedImageModel?.id}, " +
                    "saving ${agent.isSavingSettings}, generating ${agent.isGeneratingImage}, " +
                    "requests ${server.requestCount}, prompt '${agent.imagePrompt}'", it)
            }
            assertNull(agent.storageError)
            assertNull(agent.imageGenerationError)
            assertEquals("mock/image", storage.loadConfig().imageModel)
            assertEquals("A blue lighthouse", agent.imagePrompt)
            assertEquals(listOf("mock/image"), storage.recentModels())
            assertEquals(4, server.requestCount)
            compose.onNodeWithText("Save image").performScrollTo().assertIsDisplayed()
        }
    }

    private companion object {
        const val TEST_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgaPgPAAIDAYAkYfWXAAAAAElFTkSuQmCC"
    }
}
