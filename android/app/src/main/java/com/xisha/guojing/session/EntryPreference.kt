package com.xisha.guojing.session

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only the visibility choice. No goals, application names or credentials. */
interface EntryPreference {
    suspend fun isEnabled(): Boolean
    fun setEnabled(enabled: Boolean)
}

internal class LocalEntryPreference(context: Context) : EntryPreference {
    private val settings = context.getSharedPreferences("guidance-preferences", Context.MODE_PRIVATE)

    override suspend fun isEnabled() = withContext(Dispatchers.IO) {
        settings.getBoolean(ENTRY_ENABLED, true)
    }

    override fun setEnabled(enabled: Boolean) {
        settings.edit { putBoolean(ENTRY_ENABLED, enabled) }
    }

    private companion object {
        const val ENTRY_ENABLED = "entry_enabled"
    }
}
