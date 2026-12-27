package com.ai.assistance.quro.prefs

/**
 * [T-layer-decouple] Appearance SharedPreferences names and keys.
 *
 * These used to live on the Appearance screen, so config, locale and speech
 * had to import UI just to read the same store. The screen still exposes the
 * same `ui.settings` names for existing call sites; this object is the copy
 * non-UI layers bind to. A unit test checks the two stay identical.
 */
object AppearanceKeys {
    const val PREF_APPEARANCE = "appearance_prefs"
    const val KEY_THEME_MODE = "theme_mode"
    const val KEY_LAUNCH_SESSION = "launch_session"
    const val KEY_RETURN_KEY_BEHAVIOR = "returnKeyBehavior"
    const val KEY_KEEP_SCREEN_AWAKE = "keepScreenAwakeDuringTasks"
    const val KEY_TOOL_PREVIEW = "tool_preview"
    const val KEY_FOLD_TOOLS = "fold_consecutive_tools"
    const val FOLD_TOOLS_DEFAULT = true
    const val KEY_AUTO_FOCUS_AFTER_REPLY = "chat.autoFocusAfterReply"
    const val KEY_SHOW_CHAT_TITLE = "appearance.show_chat_title"
    const val KEY_AUTO_EXPAND_THINKING = "chat.autoExpandThinking"
    const val KEY_AUTO_GROUPING = "autoGroupingEnabled"
    const val KEY_FONT_CHAT_INPUT = "font_chat_input"
    const val KEY_FONT_MESSAGE = "font_message"
    const val KEY_FONT_APP_BASE = "font_app_base"
    const val KEY_LANGUAGE = "app_language"
    const val KEY_CONFIRM_BEFORE_STOPPING = "chat.confirmBeforeStopping"
    const val CONFIRM_BEFORE_STOPPING_DEFAULT = false
}
