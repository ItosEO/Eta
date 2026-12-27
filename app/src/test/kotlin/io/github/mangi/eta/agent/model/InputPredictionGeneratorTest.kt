package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient.ConversationMessage
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider
import io.github.mangi.eta.agent.runtime.AgentRunController
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InputPredictionGeneratorTest {
    @Test
    fun usesOnlyConversationTextAndAppendsOriginalPromptOnce() = runBlocking {
        val assets = RuntimeEnvironment.getApplication().assets
        val prompt = assets.open("Codex-Composer-5.3.txt").bufferedReader().use { it.readText() }
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://fixture.invalid/v1", apiKey = "fixture", model = "small",
            systemPrompt = "", hostedWebSearchEnabled = true,
        )
        val requests = mutableListOf<ProviderRequest>()
        val suggestion = AgentMessage.assistant("""{"suggestion":"怎么复现？"}""")
        var reply = suggestion
        val generator = InputPredictionGenerator(assets) {
            object : AgentProviderClient by OpenAiChatCompletionsProvider {
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse {
                    requests += request
                    return ProviderResponse(reply)
                }
            }
        }
        val files = listOf(AgentFileReference("log.txt", "/private/log.txt", AgentFileReferenceKind.File))
        val supplement = AgentFileReferencePromptCodec.format("只看最新一条", files)
        val userMessages = mapOf(
            "u" to AgentComposerMessageCodec.format("分析日志", files, listOf(AgentExplicitSkillInvocation("debug"))),
            "s" to supplement,
        )
        val history = listOf(
            ConversationMessage("system", "系统指令"),
            ConversationMessage("assistant", "已有摘要", contextSummary = true),
            ConversationMessage("user", "<explicit_skill>内部指令</explicit_skill>\n\n分析日志", messageId = "u"),
            ConversationMessage("assistant", reasoningContent = "推理", toolCallsJson = """[{"id":"c1"}]"""),
            ConversationMessage("tool", "工具结果", toolCallId = "c1"),
            ConversationMessage("user", "用户补充指令：$supplement\n\n继续执行", messageId = "s"),
            ConversationMessage("user", "内部收尾提醒", messageId = "missing"),
            ConversationMessage("user", contentJson = """[{"type":"text","text":"先别改代码"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AA=="}}]"""),
            ConversationMessage("assistant", "可能是缓存问题", reasoningContent = "分析过程"),
        )
        assertEquals("怎么复现？", generator.generate(config, history, "可能是缓存问题", userMessages))
        val request = requests.single()
        assertEquals(ProviderRequestPurpose.INPUT_PREDICTION, request.purpose)
        assertTrue(request.effectiveTools.isEmpty())
        assertFalse(request.effectiveConfig.hostedWebSearchEnabled)
        assertEquals(listOf(
            AgentMessage.assistant("已有摘要"),
            AgentMessage.userText("分析日志"),
            AgentMessage.userText("只看最新一条"),
            AgentMessage.userText("先别改代码"),
            AgentMessage.assistant("可能是缓存问题"),
            AgentMessage.userText(prompt),
        ), request.messages)
        reply = suggestion.copy(stopReason = AssistantStopReason.OUTPUT_LIMIT)
        assertNull(generator.generate(config, history.dropLast(1), "可能是缓存问题", userMessages))
        assertEquals(request.messages, requests.last().messages)
        reply = suggestion.copy(refusalExplanation = "拒绝")
        assertNull(generator.generate(config, history, "可能是缓存问题", userMessages))
        reply = AgentMessage.assistant(
            content = suggestion.textContent,
            toolCalls = listOf(AgentModelClient.ToolCall("t", "read_file", "{}")),
            stopReason = AssistantStopReason.END_TURN,
        )
        assertNull(generator.generate(config, history, "可能是缓存问题", userMessages))
    }

    @Test
    fun acceptsOnlySingleLineSuggestionsAndCountsUnicodeCodePoints() {
        val decode = InputPredictionGenerator::decodeSuggestion
        val limit = "🙂".repeat(240)
        assertEquals(limit, decode("""{"suggestion":"$limit"}"""))
        for (invalid in listOf(
            """{"suggestion":null}""", """{"suggestion":" "}""", """{"suggestion":false}""",
            """{"suggestion":"$limit!"}""", """{"suggestion":"a\nb"}""",
            """{"suggestion":"text","extra":1}""", """{"suggestion":"text"} trailing""", "invalid",
        )) {
            assertNull(invalid, decode(invalid))
        }
    }
}
