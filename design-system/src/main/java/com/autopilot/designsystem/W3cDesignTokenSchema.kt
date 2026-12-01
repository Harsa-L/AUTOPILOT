package com.autopilot.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * W3C Design Tokens Community Group (DTCG) compatible JSON theme definition.
 */
@Serializable
data class W3cTokenLeaf(
  @SerialName("\$value") val value: String,
  @SerialName("\$type") val type: String = "color",
  @SerialName("\$description") val description: String? = null,
)

@Serializable
data class W3cThemeDocument(
  val schemaVersion: String = "1.0.0",
  val id: String,
  val name: String,
  val appearance: String = "dark",
  val extendsThemeId: String? = null,
  val tokens: Map<String, W3cTokenLeaf> = emptyMap(),
)

data class ThemeValidationResult(
  val isValid: Boolean,
  val errors: List<String>,
  val document: W3cThemeDocument? = null,
)

object ThemeSchemaValidator {
  private val json = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
  }

  private val hexRegex = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

  fun parseAndValidate(rawJson: String): ThemeValidationResult {
    val doc =
      runCatching { json.decodeFromString<W3cThemeDocument>(rawJson) }
        .getOrElse { err ->
          return ThemeValidationResult(
            isValid = false,
            errors = listOf("JSON parse error: ${err.message}"),
          )
        }

    val errors = mutableListOf<String>()
    if (doc.id.isBlank()) errors.add("Theme 'id' must not be blank.")
    if (doc.name.isBlank()) errors.add("Theme 'name' must not be blank.")
    if (doc.appearance !in setOf("light", "dark", "system")) {
      errors.add("Theme 'appearance' must be 'light', 'dark', or 'system'.")
    }

    doc.tokens.forEach { (key, leaf) ->
      when (leaf.type) {
        "color" -> {
          val resolved = resolveAlias(leaf.value, doc.tokens)
          if (!hexRegex.matches(resolved)) {
            errors.add("Color token '$key' has invalid hex value '${leaf.value}'.")
          }
        }
        "dimension" -> {
          val num = leaf.value.removeSuffix("dp").toFloatOrNull()
          if (num == null || num < 0f || num > 128f) {
            errors.add("Dimension token '$key' must be 0..128dp (got '${leaf.value}').")
          }
        }
        "number" -> {
          val num = leaf.value.toFloatOrNull()
          if (num == null || num < 0f || num > 1f) {
            errors.add("Number token '$key' must be 0.0..1.0 (got '${leaf.value}').")
          }
        }
      }
    }

    return ThemeValidationResult(
      isValid = errors.isEmpty(),
      errors = errors,
      document = if (errors.isEmpty()) doc else null,
    )
  }

  fun encode(doc: W3cThemeDocument): String = json.encodeToString(W3cThemeDocument.serializer(), doc)

  internal fun resolveAlias(raw: String, table: Map<String, W3cTokenLeaf>, depth: Int = 0): String {
    if (depth > 4) return raw
    if (raw.startsWith("{") && raw.endsWith("}")) {
      val refKey = raw.substring(1, raw.length - 1)
      val target = table[refKey]?.value ?: return raw
      return resolveAlias(target, table, depth + 1)
    }
    return raw
  }

  internal fun parseHexColor(hex: String, fallback: Color): Color {
    val clean = hex.removePrefix("#")
    return runCatching {
        when (clean.length) {
          6 -> Color(clean.toLong(16) or 0xFF000000L)
          8 -> Color(clean.toLong(16))
          else -> fallback
        }
      }
      .getOrDefault(fallback)
  }
}

object BuiltInThemeDocuments {
  val minimalLight =
    W3cThemeDocument(
      id = "minimal_light",
      name = "Daylight Slate",
      appearance = "light",
      tokens =
        mapOf(
          "color.canvas" to W3cTokenLeaf("#F5F7F9", "color", "Primary viewport canvas"),
          "color.surface" to W3cTokenLeaf("#FFFFFF", "color", "Elevated panel surface"),
          "color.surfaceElevated" to W3cTokenLeaf("#EAEFF4", "color", "Subtle secondary surface"),
          "color.surfaceGlass" to W3cTokenLeaf("#E6FFFFFF", "color", "HUD translucent overlay"),
          "color.textPrimary" to W3cTokenLeaf("#161D26", "color"),
          "color.textSecondary" to W3cTokenLeaf("#5B6878", "color"),
          "color.accent" to W3cTokenLeaf("#2D6884", "color"),
          "color.onAccent" to W3cTokenLeaf("#FFFFFF", "color"),
          "color.borderSubtle" to W3cTokenLeaf("#D0D8E2", "color"),
          "color.statusNominal" to W3cTokenLeaf("#2D6884", "color"),
          "color.statusWarning" to W3cTokenLeaf("#A36B2C", "color"),
          "color.statusEmergency" to W3cTokenLeaf("#B33A3A", "color"),
          "color.statusInfo" to W3cTokenLeaf("#2D6884", "color"),
          "component.cardRadius" to W3cTokenLeaf("14dp", "dimension"),
          "component.hudAlpha" to W3cTokenLeaf("0.86", "number"),
        ),
    )

  val cockpitDark =
    W3cThemeDocument(
      id = "cockpit_dark",
      name = "Night Cockpit",
      appearance = "dark",
      tokens =
        mapOf(
          "color.canvas" to W3cTokenLeaf("#0D1117", "color", "Deep night cockpit canvas"),
          "color.surface" to W3cTokenLeaf("#141B24", "color", "Primary control surface"),
          "color.surfaceElevated" to W3cTokenLeaf("#1B2430", "color", "Nested control panel"),
          "color.surfaceGlass" to W3cTokenLeaf("#D9111821", "color", "HUD translucent overlay"),
          "color.textPrimary" to W3cTokenLeaf("#E6EDF3", "color"),
          "color.textSecondary" to W3cTokenLeaf("#8B98A9", "color"),
          "color.accent" to W3cTokenLeaf("#5A93AE", "color"),
          "color.onAccent" to W3cTokenLeaf("#0B141B", "color"),
          "color.borderSubtle" to W3cTokenLeaf("#273244", "color"),
          "color.statusNominal" to W3cTokenLeaf("#5A93AE", "color"),
          "color.statusWarning" to W3cTokenLeaf("#C68B47", "color"),
          "color.statusEmergency" to W3cTokenLeaf("#C45151", "color"),
          "color.statusInfo" to W3cTokenLeaf("#5A93AE", "color"),
          "component.cardRadius" to W3cTokenLeaf("14dp", "dimension"),
          "component.hudAlpha" to W3cTokenLeaf("0.82", "number"),
        ),
    )

  val daylightHighContrast =
    W3cThemeDocument(
      id = "daylight_contrast",
      name = "High-Contrast Field",
      appearance = "light",
      extendsThemeId = "minimal_light",
      tokens =
        mapOf(
          "color.canvas" to W3cTokenLeaf("#FFFFFF", "color"),
          "color.surface" to W3cTokenLeaf("#F6F8FA", "color"),
          "color.textPrimary" to W3cTokenLeaf("#0D1117", "color"),
          "color.accent" to W3cTokenLeaf("#22566F", "color"),
          "color.borderSubtle" to W3cTokenLeaf("#6E7B8B", "color"),
          "component.hudAlpha" to W3cTokenLeaf("0.92", "number"),
        ),
    )

  val oledTrueBlack =
    W3cThemeDocument(
      id = "oled_true_black",
      name = "OLED True Black",
      appearance = "dark",
      tokens =
        mapOf(
          "color.canvas" to W3cTokenLeaf("#000000", "color", "Zero-luminance OLED black canvas"),
          "color.surface" to W3cTokenLeaf("#05070A", "color", "Near-black OLED panel surface"),
          "color.surfaceElevated" to W3cTokenLeaf("#0B1017", "color", "Elevated OLED control card"),
          "color.surfaceGlass" to W3cTokenLeaf("#C4000000", "color", "OLED pure-black HUD backdrop"),
          "color.textPrimary" to W3cTokenLeaf("#E2E8F0", "color"),
          "color.textSecondary" to W3cTokenLeaf("#8494A7", "color"),
          "color.accent" to W3cTokenLeaf("#29D3E8", "color"),
          "color.onAccent" to W3cTokenLeaf("#001014", "color"),
          "color.borderSubtle" to W3cTokenLeaf("#19222E", "color"),
          "color.statusNominal" to W3cTokenLeaf("#2FE09B", "color"),
          "color.statusWarning" to W3cTokenLeaf("#E6A345", "color"),
          "color.statusEmergency" to W3cTokenLeaf("#F05858", "color"),
          "color.statusInfo" to W3cTokenLeaf("#29D3E8", "color"),
          "component.cardRadius" to W3cTokenLeaf("12dp", "dimension"),
          "component.hudAlpha" to W3cTokenLeaf("0.74", "number"),
        ),
    )

  val oledNightAmber =
    W3cThemeDocument(
      id = "oled_night_amber",
      name = "OLED Night Amber",
      appearance = "dark",
      tokens =
        mapOf(
          "color.canvas" to W3cTokenLeaf("#000000", "color", "True black night-ops OLED canvas"),
          "color.surface" to W3cTokenLeaf("#060504", "color", "Warm-dark OLED surface"),
          "color.surfaceElevated" to W3cTokenLeaf("#100D09", "color", "Warm-dark elevated surface"),
          "color.surfaceGlass" to W3cTokenLeaf("#C4000000", "color", "OLED night glass backdrop"),
          "color.textPrimary" to W3cTokenLeaf("#F3E5D0", "color"),
          "color.textSecondary" to W3cTokenLeaf("#A69076", "color"),
          "color.accent" to W3cTokenLeaf("#FF9E3D", "color"),
          "color.onAccent" to W3cTokenLeaf("#1A0D00", "color"),
          "color.borderSubtle" to W3cTokenLeaf("#282016", "color"),
          "color.statusNominal" to W3cTokenLeaf("#FFB347", "color"),
          "color.statusWarning" to W3cTokenLeaf("#FF8A2B", "color"),
          "color.statusEmergency" to W3cTokenLeaf("#E64A4A", "color"),
          "color.statusInfo" to W3cTokenLeaf("#FF9E3D", "color"),
          "component.cardRadius" to W3cTokenLeaf("12dp", "dimension"),
          "component.hudAlpha" to W3cTokenLeaf("0.72", "number"),
        ),
    )

  val allPresets: List<W3cThemeDocument> =
    listOf(minimalLight, cockpitDark, daylightHighContrast, oledTrueBlack, oledNightAmber)
}

object ThemeCascadeResolver {
  fun resolve(
    baseDoc: W3cThemeDocument,
    parentDoc: W3cThemeDocument?,
    isSystemDark: Boolean,
    appearanceMode: ThemeAppearanceMode,
    contextual: ContextualEffects,
    fonts: AutopilotFontSet,
  ): ResolvedTheme {
    val effectiveDark =
      when (appearanceMode) {
        ThemeAppearanceMode.SYSTEM -> isSystemDark
        ThemeAppearanceMode.DARK -> true
        ThemeAppearanceMode.LIGHT -> false
      }

    val appearanceBase =
      if (effectiveDark) BuiltInThemeDocuments.cockpitDark else BuiltInThemeDocuments.minimalLight

    // 5-layer cascade: Global -> Appearance Base -> Parent Theme -> Selected Theme -> Contextual
    val merged = LinkedHashMap<String, W3cTokenLeaf>()
    merged.putAll(appearanceBase.tokens)
    parentDoc?.tokens?.let { merged.putAll(it) }
    if (baseDoc.id != "system_adaptive") {
      merged.putAll(baseDoc.tokens)
    }

    fun colorOf(key: String, fallback: Color): Color {
      val raw = merged[key]?.value ?: return fallback
      val resolved = ThemeSchemaValidator.resolveAlias(raw, merged)
      return ThemeSchemaValidator.parseHexColor(resolved, fallback)
    }

    fun dpOf(key: String, fallback: Float): androidx.compose.ui.unit.Dp {
      val raw = merged[key]?.value?.removeSuffix("dp")?.toFloatOrNull() ?: fallback
      return raw.dp
    }

    fun floatOf(key: String, fallback: Float): Float =
      merged[key]?.value?.toFloatOrNull() ?: fallback

    val forcePureBlack =
      (contextual.oledPureBlack && effectiveDark) ||
        baseDoc.id == "oled_true_black" ||
        baseDoc.id == "oled_night_amber"

    val rawCanvas = colorOf("color.canvas", if (effectiveDark) Color(0xFF0D1117) else Color(0xFFF5F7F9))
    val rawSurface = colorOf("color.surface", if (effectiveDark) Color(0xFF141B24) else Color.White)
    val rawElevated =
      colorOf("color.surfaceElevated", if (effectiveDark) Color(0xFF1B2430) else Color(0xFFEAEFF4))
    val rawGlass =
      colorOf("color.surfaceGlass", if (effectiveDark) Color(0xD9111821) else Color(0xE6FFFFFF))
    val rawBorder =
      colorOf("color.borderSubtle", if (effectiveDark) Color(0xFF273244) else Color(0xFFD0D8E2))
    val rawTextPrimary =
      colorOf("color.textPrimary", if (effectiveDark) Color(0xFFE6EDF3) else Color(0xFF161D26))
    val rawTextSecondary =
      colorOf("color.textSecondary", if (effectiveDark) Color(0xFF8B98A9) else Color(0xFF5B6878))

    val oledCanvas = if (forcePureBlack) Color.Black else rawCanvas
    val oledSurface =
      if (forcePureBlack && contextual.oledPureBlack) Color(0xFF030508)
      else rawSurface
    val oledElevated =
      if (forcePureBlack && contextual.oledPureBlack) Color(0xFF0A0E14)
      else rawElevated
    val oledGlass =
      if (forcePureBlack) Color.Black.copy(alpha = if (contextual.oledDimChrome) 0.68f else 0.78f)
      else rawGlass
    val oledBorder =
      if (contextual.oledDimChrome && effectiveDark) rawBorder.copy(alpha = 0.55f)
      else rawBorder
    val dimTextPrimary =
      if (contextual.oledDimChrome && effectiveDark) rawTextPrimary.copy(alpha = 0.88f)
      else rawTextPrimary

    val semanticColors =
      SemanticColorTokens(
        canvas = oledCanvas,
        surface = oledSurface,
        surfaceElevated = oledElevated,
        surfaceGlass = oledGlass,
        textPrimary = dimTextPrimary,
        textSecondary = rawTextSecondary,
        accent = colorOf("color.accent", if (effectiveDark) Color(0xFF5A93AE) else Color(0xFF2D6884)),
        onAccent = colorOf("color.onAccent", if (effectiveDark) Color(0xFF0B141B) else Color.White),
        borderSubtle = oledBorder,
        statusNominal = colorOf("color.statusNominal", if (effectiveDark) Color(0xFF5A93AE) else Color(0xFF2D6884)),
        statusWarning = colorOf("color.statusWarning", if (effectiveDark) Color(0xFFC68B47) else Color(0xFFA36B2C)),
        statusEmergency = colorOf("color.statusEmergency", if (effectiveDark) Color(0xFFC45151) else Color(0xFFB33A3A)),
        statusInfo = colorOf("color.statusInfo", if (effectiveDark) Color(0xFF5A93AE) else Color(0xFF2D6884)),
        isDark = effectiveDark,
        isOledPureBlack = forcePureBlack,
      )

    val isCompact = contextual.densityMode == UiDensityMode.COMPACT
    val baseAlpha = floatOf("component.hudAlpha", 0.78f)
    val components =
      ComponentTokens(
        buttonHeight = if (isCompact) 40.dp else 44.dp,
        compactButtonHeight = if (isCompact) 34.dp else 38.dp,
        buttonRadius = if (isCompact) 10.dp else 12.dp,
        cardRadius = dpOf("component.cardRadius", if (isCompact) 12f else 14f),
        cardPadding = if (isCompact) 12.dp else 14.dp,
        hudCornerRadius = if (isCompact) 12.dp else 14.dp,
        hudBackdropAlpha =
          when {
            contextual.highContrastHud -> 0.94f
            contextual.oledDimChrome && effectiveDark -> (baseAlpha * 0.82f).coerceIn(0.45f, 0.9f)
            else -> baseAlpha
          },
        blurRadiusDp = if (contextual.thermalDegradeBlur) 0.dp else 12.dp,
        stickPadSize = if (isCompact) 132.dp else 148.dp,
        iconSizeSm = if (isCompact) 16.dp else 18.dp,
        iconSizeMd = if (isCompact) 20.dp else 22.dp,
      )

    return ResolvedTheme(
      themeId = baseDoc.id,
      themeName = baseDoc.name,
      schemaVersion = baseDoc.schemaVersion,
      primitives = PrimitiveTokens(),
      colors = semanticColors,
      components = components,
      contextual = contextual,
      fonts = fonts,
    )
  }
}
