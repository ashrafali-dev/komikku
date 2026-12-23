package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import android.content.SharedPreferences
import com.mangatranslator.pipeline.ChatbotBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * A chatbot website the translator can drive. No API keys anywhere: the user
 * logs in inside the pane WebView and the page's own chat UI is automated.
 *
 * Selector ownership (gate 1): this file holds only per-site selector
 * *data* (comma-separated CSS selector lists, in priority order).
 * [ChatbotDriver] converts a profile to the engine's
 * `ChatbotBridge.SiteSelectors`, and all page JS lives in `ChatbotBridge`.
 * The generic fallback selectors for custom profiles are derived from
 * `ChatbotBridge.SiteSelectors` defaults below — there is no second copy.
 *
 * The CSS selectors are best-known values and are UNVERIFIED against the live
 * sites from this workspace (no logged-in browser here). They must be checked
 * on the phone per site; the driver has a manual assist path for when a
 * selector misses. Selectors are stored per profile so a fix can ship as
 * data, and custom profiles can override them.
 */
data class ChatbotProfile(
    val id: String,
    val name: String,
    /** Landing/chat URL loaded when the profile is selected. */
    val url: String,
    /** URL that starts a fresh conversation, if the site has one. */
    val newChatUrl: String? = null,
    val inputSelector: String,
    val sendButtonSelector: String,
    /** Matches every assistant reply; the last one is the newest reply. */
    val responseSelector: String,
    /** Matches the "stop generating" control while a reply is streaming. */
    val stopButtonSelector: String? = null,
    /** Prompt sent with every request for this profile; editable in the pane. */
    val prompt: String = DEFAULT_TRANSLATION_PROMPT,
    val isBuiltIn: Boolean = true,
)

object BuiltInChatbots {
    val Gemini = ChatbotProfile(
        id = "gemini",
        name = "Gemini",
        url = "https://gemini.google.com/app",
        newChatUrl = "https://gemini.google.com/app",
        inputSelector = "rich-textarea div[contenteditable='true'], div[contenteditable='true']",
        sendButtonSelector = "button[aria-label='Send message'], button.send-button",
        responseSelector = "model-response message-content, message-content .markdown",
        stopButtonSelector = "button[aria-label='Stop response']",
    )
    val ChatGpt = ChatbotProfile(
        id = "chatgpt",
        name = "ChatGPT",
        url = "https://chatgpt.com/",
        newChatUrl = "https://chatgpt.com/",
        inputSelector = "#prompt-textarea, div[contenteditable='true']",
        sendButtonSelector = "button[data-testid='send-button']",
        responseSelector = "[data-message-author-role='assistant'] .markdown, " +
            "[data-message-author-role='assistant']",
        stopButtonSelector = "button[data-testid='stop-button']",
    )
    val DeepSeek = ChatbotProfile(
        id = "deepseek",
        name = "DeepSeek",
        url = "https://chat.deepseek.com/",
        newChatUrl = "https://chat.deepseek.com/",
        inputSelector = "#chat-input, textarea",
        sendButtonSelector = "div[role='button'][aria-disabled='false'], button[type='submit']",
        responseSelector = ".ds-markdown",
        stopButtonSelector = null,
    )
    val Claude = ChatbotProfile(
        id = "claude",
        name = "Claude",
        url = "https://claude.ai/new",
        newChatUrl = "https://claude.ai/new",
        inputSelector = "div[contenteditable='true']",
        sendButtonSelector = "button[aria-label='Send message'], button[aria-label='Send Message']",
        responseSelector = "[data-testid='assistant-message'], .font-claude-message",
        stopButtonSelector = "button[aria-label='Stop response']",
    )
    val Qwen = ChatbotProfile(
        id = "qwen",
        name = "Qwen",
        url = "https://chat.qwen.ai/",
        newChatUrl = "https://chat.qwen.ai/",
        inputSelector = "textarea, div[contenteditable='true']",
        sendButtonSelector = "button[aria-label='Send'], button[type='submit']",
        responseSelector = ".markdown, [class*='message-content']",
        stopButtonSelector = null,
    )
    val Kimi = ChatbotProfile(
        id = "kimi",
        name = "Kimi",
        url = "https://www.kimi.com/",
        newChatUrl = "https://www.kimi.com/",
        inputSelector = "div[contenteditable='true'], textarea",
        sendButtonSelector = "button[aria-label='Send'], [class*='send-button']",
        responseSelector = ".markdown, [class*='segment-content']",
        stopButtonSelector = null,
    )

    val all: List<ChatbotProfile> = listOf(Gemini, ChatGpt, DeepSeek, Claude, Qwen, Kimi)
}

/**
 * Persists the selected profile, per-profile prompt edits, custom profiles and
 * translator settings. Own SharedPreferences file so this feature needs no
 * change to existing preference classes; can move to PreferenceStore later.
 */
class TranslatorPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var selectedProfileId: String
        get() = prefs.getString(KEY_PROFILE, BuiltInChatbots.Gemini.id) ?: BuiltInChatbots.Gemini.id
        set(value) = prefs.edit().putString(KEY_PROFILE, value).apply()

    var mode: TranslateMode
        get() = runCatching { TranslateMode.valueOf(prefs.getString(KEY_MODE, null) ?: "") }
            .getOrDefault(TranslateMode.Realtime)
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    /** How many pages ahead of the current one to pre-translate. */
    var aheadCount: Int
        get() = prefs.getInt(KEY_AHEAD, DEFAULT_AHEAD_COUNT).coerceIn(0, MAX_AHEAD_COUNT)
        set(value) = prefs.edit().putInt(KEY_AHEAD, value.coerceIn(0, MAX_AHEAD_COUNT)).apply()

    /** Start a fresh chatbot conversation when the chapter changes. */
    var newChatPerChapter: Boolean
        get() = prefs.getBoolean(KEY_NEW_CHAT, true)
        set(value) = prefs.edit().putBoolean(KEY_NEW_CHAT, value).apply()

    /** Prompt override for a profile; null means use the profile default. */
    fun promptFor(profile: ChatbotProfile): String =
        prefs.getString(KEY_PROMPT_PREFIX + profile.id, null) ?: profile.prompt

    fun setPrompt(profileId: String, prompt: String) {
        prefs.edit().putString(KEY_PROMPT_PREFIX + profileId, prompt).apply()
    }

    fun customProfiles(): List<ChatbotProfile> {
        val raw = prefs.getString(KEY_CUSTOM, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            List(array.length()) { i ->
                val obj = array.getJSONObject(i)
                ChatbotProfile(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    url = obj.getString("url"),
                    newChatUrl = obj.optString("newChatUrl").takeIf { it.isNotEmpty() },
                    inputSelector = obj.optString("inputSelector", GENERIC_INPUT_SELECTOR),
                    sendButtonSelector = obj.optString("sendButtonSelector", GENERIC_SEND_SELECTOR),
                    responseSelector = obj.optString("responseSelector", GENERIC_RESPONSE_SELECTOR),
                    prompt = obj.optString("prompt", DEFAULT_TRANSLATION_PROMPT),
                    isBuiltIn = false,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun addCustomProfile(name: String, url: String): ChatbotProfile {
        val profile = ChatbotProfile(
            id = "custom-" + System.currentTimeMillis(),
            name = name,
            url = url,
            newChatUrl = url,
            inputSelector = GENERIC_INPUT_SELECTOR,
            sendButtonSelector = GENERIC_SEND_SELECTOR,
            responseSelector = GENERIC_RESPONSE_SELECTOR,
            isBuiltIn = false,
        )
        saveCustomProfiles(customProfiles() + profile)
        return profile
    }

    fun removeCustomProfile(id: String) {
        saveCustomProfiles(customProfiles().filterNot { it.id == id })
    }

    private fun saveCustomProfiles(profiles: List<ChatbotProfile>) {
        val array = JSONArray()
        profiles.forEach { p ->
            array.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("url", p.url)
                    .put("newChatUrl", p.newChatUrl ?: "")
                    .put("inputSelector", p.inputSelector)
                    .put("sendButtonSelector", p.sendButtonSelector)
                    .put("responseSelector", p.responseSelector)
                    .put("prompt", p.prompt),
            )
        }
        prefs.edit().putString(KEY_CUSTOM, array.toString()).apply()
    }

    fun allProfiles(): List<ChatbotProfile> = BuiltInChatbots.all + customProfiles()

    fun selectedProfile(): ChatbotProfile =
        allProfiles().firstOrNull { it.id == selectedProfileId } ?: BuiltInChatbots.Gemini

    companion object {
        private const val PREFS_NAME = "reader_translator"
        private const val KEY_PROFILE = "selected_profile"
        private const val KEY_MODE = "mode"
        private const val KEY_AHEAD = "ahead_count"
        private const val KEY_NEW_CHAT = "new_chat_per_chapter"
        private const val KEY_CUSTOM = "custom_profiles"
        private const val KEY_PROMPT_PREFIX = "prompt_"
        const val DEFAULT_AHEAD_COUNT = 7
        const val MAX_AHEAD_COUNT = 20

        // Generic selectors for custom profiles, derived from the engine's
        // ChatbotBridge defaults (the single owner) and stored comma-joined
        // like every other profile selector.
        val GENERIC_INPUT_SELECTOR: String =
            ChatbotBridge.SiteSelectors().input.joinToString(", ")
        val GENERIC_SEND_SELECTOR: String =
            ChatbotBridge.SiteSelectors().sendButton.joinToString(", ")
        val GENERIC_RESPONSE_SELECTOR: String =
            ChatbotBridge.SiteSelectors().assistantMessage.joinToString(", ")
    }
}
