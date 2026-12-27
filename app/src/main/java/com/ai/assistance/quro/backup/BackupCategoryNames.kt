package com.ai.assistance.quro.backup

import com.ai.assistance.quro.R

/** Localized display name per backup category. Restore progress and the settings screens share this. */
fun categoryNameRes(cat: BackupCategory): Int = when (cat) {
    BackupCategory.CHATS -> R.string.backup_category_chats
    BackupCategory.SHARED_FILES -> R.string.backup_category_shared_files
    BackupCategory.SKILLS -> R.string.backup_category_skills
    BackupCategory.MEMORY -> R.string.backup_category_memory
    BackupCategory.PROVIDERS -> R.string.backup_category_providers
    BackupCategory.MCP_SERVERS -> R.string.backup_category_mcp
    BackupCategory.ENVIRONMENT_VARIABLES -> R.string.backup_category_env_vars
    BackupCategory.VOICE_CORRECTIONS -> R.string.backup_category_voice
}
