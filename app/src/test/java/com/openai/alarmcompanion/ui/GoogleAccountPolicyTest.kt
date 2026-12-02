package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.BuildConfig
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class GoogleAccountPolicyTest {
    @Test fun onlyExplicitProductIdentityIsAccepted(){
        val configured = BuildConfig.INSTANCE_GOOGLE_EMAIL
        assertEquals(configured.isNotBlank(), GoogleAccountPolicy.accepts(configured))
        assertEquals(configured.isNotBlank(), GoogleAccountPolicy.accepts("  ${configured.uppercase(Locale.ROOT)}  "))
        assertFalse(GoogleAccountPolicy.accepts("unrelated-account@example.invalid"))
        assertFalse(GoogleAccountPolicy.accepts(null))
        assertFalse(GoogleAccountPolicy.accepts(""))
    }
}
