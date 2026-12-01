package com.autopilot.designsystem

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OledThemeTest {

  @Test
  fun `oled presets resolve pure black canvas and mark oled flag`() {
    val trueBlack =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.oledTrueBlack,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(oledPureBlack = false),
        fonts = AutopilotFontSet(),
      )
    assertEquals(Color.Black, trueBlack.colors.canvas)
    assertTrue(trueBlack.colors.isOledPureBlack)
    assertTrue(trueBlack.colors.isDark)

    val nightAmber =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.oledNightAmber,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(oledPureBlack = false),
        fonts = AutopilotFontSet(),
      )
    assertEquals(Color.Black, nightAmber.colors.canvas)
    assertTrue(nightAmber.colors.isOledPureBlack)
    assertEquals(Color(0xFFFF9E3D), nightAmber.colors.accent)
  }

  @Test
  fun `contextual oledPureBlack and oledDimChrome adapt cockpit dark for oled`() {
    val normal =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.cockpitDark,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(oledPureBlack = false, oledDimChrome = false),
        fonts = AutopilotFontSet(),
      )
    assertFalse(normal.colors.isOledPureBlack)

    val oledAdapted =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.cockpitDark,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(oledPureBlack = true, oledDimChrome = true),
        fonts = AutopilotFontSet(),
      )
    assertEquals(Color.Black, oledAdapted.colors.canvas)
    assertTrue(oledAdapted.colors.isOledPureBlack)
    assertTrue(oledAdapted.colors.borderSubtle.alpha < 1f)
    assertTrue(oledAdapted.colors.textPrimary.alpha < 1f)
    assertTrue(oledAdapted.components.hudBackdropAlpha < normal.components.hudBackdropAlpha)
  }

  @Test
  fun `compact density tightens component sizing tokens compared to standard`() {
    val compact =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.cockpitDark,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(densityMode = UiDensityMode.COMPACT),
        fonts = AutopilotFontSet(),
      )
    val standard =
      ThemeCascadeResolver.resolve(
        baseDoc = BuiltInThemeDocuments.cockpitDark,
        parentDoc = null,
        isSystemDark = true,
        appearanceMode = ThemeAppearanceMode.DARK,
        contextual = ContextualEffects(densityMode = UiDensityMode.STANDARD),
        fonts = AutopilotFontSet(),
      )

    assertTrue(compact.components.buttonHeight < standard.components.buttonHeight)
    assertTrue(compact.components.compactButtonHeight < standard.components.compactButtonHeight)
    assertTrue(compact.components.stickPadSize < standard.components.stickPadSize)
    assertTrue(compact.components.cardPadding < standard.components.cardPadding)
  }
}
