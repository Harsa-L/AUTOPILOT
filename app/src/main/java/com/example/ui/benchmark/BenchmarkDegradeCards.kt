package com.example.ui.benchmark

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.visionbenchmark.ManualDegradationConfig

@Composable
internal fun ToyDroneOpticsCard(
  cfg: ManualDegradationConfig,
  onUpdate: ((ManualDegradationConfig) -> ManualDegradationConfig) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Text(
      text = "Toy-Drone Optics, Rolling Shutter & UDP Slice Defects",
      style = MaterialTheme.typography.titleSmall,
      color = theme.colors.textPrimary,
    )
    Spacer(Modifier.height(2.dp))
    Text(
      text =
        "Simulates cheap plastic wide-angle lenses, CMOS prop jello, row banding, H.264 P-frame smear, and BL60x/Jieli partial UDP slice glitches.",
      style = MaterialTheme.typography.labelSmall,
      color = theme.colors.textSecondary,
    )
    BenchmarkLabeledSlider(
      label = "Lens Barrel Distortion",
      valueText = "${(cfg.lensDistortion * 100).toInt()}%",
      value = cfg.lensDistortion,
      range = 0f..1f,
      onValueChange = { v -> onUpdate { it.copy(lensDistortion = v) } },
    )
    BenchmarkLabeledSlider(
      label = "Corner Vignette",
      valueText = "${(cfg.vignetteStrength * 100).toInt()}%",
      value = cfg.vignetteStrength,
      range = 0f..1f,
      onValueChange = { v -> onUpdate { it.copy(vignetteStrength = v) } },
    )
    BenchmarkLabeledSlider(
      label = "Chromatic Aberration",
      valueText = "${"%.1f".format(cfg.chromaticAberrationPx)} px",
      value = cfg.chromaticAberrationPx,
      range = 0f..5f,
      onValueChange = { v -> onUpdate { it.copy(chromaticAberrationPx = v) } },
    )
    BenchmarkLabeledSlider(
      label = "Rolling-Shutter Motor Jello",
      valueText = "${(cfg.rollingShutterWobble * 100).toInt()}%",
      value = cfg.rollingShutterWobble,
      range = 0f..1f,
      onValueChange = { v -> onUpdate { it.copy(rollingShutterWobble = v) } },
    )
    BenchmarkLabeledSlider(
      label = "UDP Slice / Fragment Glitch",
      valueText = "${(cfg.sliceCorruptionPct * 100).toInt()}%",
      value = cfg.sliceCorruptionPct,
      range = 0f..0.6f,
      onValueChange = { v -> onUpdate { it.copy(sliceCorruptionPct = v) } },
    )
    BenchmarkLabeledSlider(
      label = "H.264 P-Frame Temporal Smear",
      valueText = "${(cfg.temporalSmearStrength * 100).toInt()}%",
      value = cfg.temporalSmearStrength,
      range = 0f..1f,
      onValueChange = { v -> onUpdate { it.copy(temporalSmearStrength = v) } },
    )
    BenchmarkLabeledSlider(
      label = "CMOS Horizontal Row Banding",
      valueText = "${(cfg.sensorBandingStrength * 100).toInt()}%",
      value = cfg.sensorBandingStrength,
      range = 0f..1f,
      onValueChange = { v -> onUpdate { it.copy(sensorBandingStrength = v) } },
    )
    BenchmarkLabeledSlider(
      label = "Sensor Color Cast (Cool <-> Warm/Red)",
      valueText = "${"%.2f".format(cfg.colorCastWarmth)}",
      value = cfg.colorCastWarmth,
      range = -1f..1f,
      onValueChange = { v -> onUpdate { it.copy(colorCastWarmth = v) } },
    )
  }
}

@Composable
internal fun BenchmarkLabeledSlider(
  label: String,
  valueText: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  onValueChange: (Float) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  Spacer(Modifier.height(4.dp))
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(text = label, style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
    Text(text = valueText, style = MaterialTheme.typography.labelMedium, color = theme.colors.textPrimary)
  }
  Slider(
    value = value.coerceIn(range.start, range.endInclusive),
    onValueChange = onValueChange,
    valueRange = range,
  )
}
