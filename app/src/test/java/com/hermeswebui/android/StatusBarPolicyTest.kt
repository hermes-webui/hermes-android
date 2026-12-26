package com.hermeswebui.android

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import com.hermeswebui.android.ui.StatusBarPolicy
import org.junit.Test

class StatusBarPolicyTest {
    @Test
    fun `dark status bars use light icons`() {
        assertThat(StatusBarPolicy.shouldUseLightStatusBarIcons(Color(0xFF0D0D1A))).isTrue()
    }

    @Test
    fun `light status bars use dark icons`() {
        assertThat(StatusBarPolicy.shouldUseLightStatusBarIcons(Color(0xFFFFFBF0))).isFalse()
    }

    @Test
    fun `mid tone gray uses the higher contrast icon set`() {
        assertThat(StatusBarPolicy.shouldUseLightStatusBarIcons(Color(0xFF777777))).isFalse()
    }
}
