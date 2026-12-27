package io.github.mangi.eta.agent.model

import android.content.res.AssetManager
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.completeToolFreeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal class InputPredictionGenerator(
    assets: AssetManager,
    private val providerFor: (AgentModelClient.ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
) {
    private val prompt by lazy {
        assets.open("Codex-Composer-5.3.txt").bufferedReader().use { it.readText() }
    }

    suspend fun generate(
        config: AgentModelClient.ModelConfig,
        history: List<AgentModelClient.ConversationMessage>,
        assistantReply: String,
        userMessages: Map<String, String>,
    ): String? = withContext(Dispatchers.IO) {
        val messages = buildList {
            for (item in history) {
                when (item.role) {
                    "user" -> {
                        // 有消息 ID 时只取气泡原文，避免传入展开后的技能或内部指令。
                        val text = if (item.messageId.isBlank()) {
                            AgentConversationCodec.extractPlainText(item)
                                .removeSuffix(AgentConversationCodec.IMAGE_OMITTED_TEXT)
                        } else {
                            userMessages[item.messageId] ?: continue
                        }
                        val request = AgentComposerMessageCodec.parse(text).request
                        if (request.isNotBlank()) add(AgentMessage.userText(request))
                    }
                    "assistant" -> {
                        val text = AgentConversationCodec.extractPlainText(item)
                        if (text.isNotBlank()) add(AgentMessage.assistant(text))
                    }
                }
            }
            // 轮末压缩可能只留下摘要，仍需保留刚刚展示的完整回复。
            if ((lastOrNull() as? AgentMessage.Assistant)?.textContent?.trim() != assistantReply.trim()) {
                add(AgentMessage.assistant(assistantReply))
            }
            add(AgentMessage.userText(prompt))
        }
        val raw = providerFor(config).completeToolFreeText(
            ProviderRequest(config, messages, purpose = ProviderRequestPurpose.INPUT_PREDICTION),
            timeoutMs = 15_000L,
        )
        raw?.let(::decodeSuggestion)
    }

    @Serializable
    private data class Prediction(val suggestion: String?)

    internal companion object {
        fun decodeSuggestion(raw: String): String? {
            val text = try {
                Json.decodeFromString<Prediction>(raw).suggestion ?: return null
            } catch (_: SerializationException) {
                return null
            }
            if (text.isBlank() || text.codePointCount(0, text.length) > 240 ||
                text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }
            ) return null
            return text.trim()
        }
    }
}
