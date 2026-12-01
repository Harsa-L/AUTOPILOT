package com.example.ui.benchmark

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.vision.DetectorAvailability
import com.autopilot.vision.NormalizedPromptBox
import com.autopilot.vision.OpenVocabPresets

@Composable
fun BenchmarkModelDiagnosticsCard(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val report by vm.inspectionReport.collectAsStateWithLifecycle()
  val availability by vm.detectorAvailability.collectAsStateWithLifecycle()
  val selectedModel by vm.selectedModel.collectAsStateWithLifecycle()

  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "Model Diagnostics Inspector",
        style = MaterialTheme.typography.titleSmall,
        color = theme.colors.textPrimary,
      )
      StatusBadge(
        label = report?.signatureKey ?: "NO SIG",
        tone = if (report?.isValidTfliteHeader == true) StatusTone.INFO else StatusTone.WARNING,
      )
    }
    Spacer(Modifier.height(6.dp))

    if (availability is DetectorAvailability.Unavailable) {
      Text(
        text = "Compile Diagnostic: ${(availability as DetectorAvailability.Unavailable).reason}",
        style = MaterialTheme.typography.bodySmall,
        color = theme.colors.statusEmergency,
      )
      Spacer(Modifier.height(6.dp))
    }

    val r = report
    if (r == null) {
      Text(
        text = selectedModel?.inspectionSummary?.ifBlank { null }
          ?: "Select or import a .tflite model to inspect FlatBuffer tensors, quantization, and operator compatibility.",
        style = MaterialTheme.typography.bodySmall,
        color = theme.colors.textSecondary,
      )
    } else {
      Text(
        text = "Schema v${r.schemaVersion} · Family: ${selectedModel?.family?.displayLabel ?: "Auto"} · Postprocess: ${selectedModel?.postprocessMode?.name ?: "AUTO"} · ZIP Meta: ${r.hasAppendedMetadataZip}",
        style = MaterialTheme.typography.labelSmall,
        color = theme.colors.textSecondary,
      )
      Spacer(Modifier.height(6.dp))
      r.inputs.forEachIndexed { idx, inp ->
        val q = if (inp.quantization.isQuantized) " q(s=${inp.quantization.primaryScale}, zp=${inp.quantization.primaryZeroPoint})" else ""
        Text(
          text = "IN[$idx] ${inp.name}: ${inp.shapeString()} ${inp.elementType.name}$q",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textPrimary,
        )
      }
      Spacer(Modifier.height(4.dp))
      r.outputs.forEachIndexed { idx, out ->
        val q = if (out.quantization.isQuantized) " q(s=${out.quantization.primaryScale}, zp=${out.quantization.primaryZeroPoint})" else ""
        Text(
          text = "OUT[$idx] ${out.name}: ${out.shapeString()} ${out.elementType.name}$q",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textPrimary,
        )
      }
      if (r.unsupportedOps.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(
          text = "Unsupported / Flex / Custom Ops detected: ${r.unsupportedOps.joinToString(", ")}. Re-export without Select TF Ops or convert via built-in .pt converter.",
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.statusEmergency,
        )
      } else if (r.operatorNames.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(
          text = "Operators (${r.operatorNames.size}): ${r.operatorNames.take(12).joinToString(", ")}${if (r.operatorNames.size > 12) "..." else ""}",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BenchmarkOpenVocabStudioCard(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val selectedModel by vm.selectedModel.collectAsStateWithLifecycle()
  val openVocab by vm.openVocabConfig.collectAsStateWithLifecycle()

  var promptDraft by remember { mutableStateOf("") }
  var showVisualRoiEditor by remember { mutableStateOf(false) }
  var roiLeft by remember { mutableFloatStateOf(0.25f) }
  var roiTop by remember { mutableFloatStateOf(0.25f) }
  var roiRight by remember { mutableFloatStateOf(0.75f) }
  var roiBottom by remember { mutableFloatStateOf(0.75f) }

  val encoderPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        vm.importCompanionEncoderUri(uri) { ok ->
          Toast.makeText(
            context,
            if (ok) "Companion text encoder .tflite linked" else "Failed importing companion encoder",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  val embeddingsPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        vm.importCompanionEmbeddingsUri(uri) { ok ->
          Toast.makeText(
            context,
            if (ok) "Embeddings (.npy/.json/.bin) linked" else "Failed importing embeddings",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "YOLOE & YOLO-WORLD Prompt Studio",
        style = MaterialTheme.typography.titleSmall,
        color = theme.colors.textPrimary,
      )
      StatusBadge(
        label = selectedModel?.family?.displayLabel ?: "No Model",
        tone = if (selectedModel?.supportsOpenVocab == true) StatusTone.NOMINAL else StatusTone.MUTED,
      )
    }
    Spacer(Modifier.height(6.dp))

    val cfg = openVocab
    if (selectedModel == null || cfg == null) {
      Text(
        text = "Load a YOLO, YOLOE (Det/Seg/Prompt-Free), or YOLO-WORLD .tflite model to configure open-vocabulary prompts, companion text encoders, pre-computed .npy/.json/.bin embeddings, or YOLOE visual ROI boxes.",
        style = MaterialTheme.typography.bodySmall,
        color = theme.colors.textSecondary,
      )
      return@AutopilotCard
    }

    Text(
      text = "Prompt Presets",
      style = MaterialTheme.typography.labelSmall,
      color = theme.colors.textSecondary,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      OpenVocabPresets.ALL.forEach { (presetName, presetList) ->
        FilterChip(
          selected = cfg.activePresetName == presetName,
          onClick = {
            vm.updateOpenVocabPromptConfig {
              it.copy(classes = presetList, activePresetName = presetName)
            }
          },
          label = { Text(presetName, style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("ov_preset_${presetName.replace(" ", "_")}"),
        )
      }
    }

    Spacer(Modifier.height(6.dp))
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      OutlinedTextField(
        value = promptDraft,
        onValueChange = { promptDraft = it },
        label = { Text("Add open-vocab class") },
        singleLine = true,
        modifier = Modifier.weight(1f).testTag("ov_prompt_input"),
      )
      AutopilotButton(
        text = "Add",
        onClick = {
          val clean = promptDraft.trim()
          if (clean.isNotEmpty()) {
            vm.updateOpenVocabPromptConfig {
              it.copy(
                classes = (it.classes + clean).distinct(),
                activePresetName = "Custom",
              )
            }
            promptDraft = ""
          }
        },
        icon = Icons.Default.Add,
        tone = AutopilotButtonTone.PRIMARY,
        compact = true,
        tag = "ov_add_class_button",
      )
    }

    if (cfg.classes.isNotEmpty()) {
      Spacer(Modifier.height(6.dp))
      Text(
        text = "Active Classes (${cfg.classes.size})",
        style = MaterialTheme.typography.labelSmall,
        color = theme.colors.textSecondary,
      )
      FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        cfg.classes.take(18).forEach { cls ->
          InputChip(
            selected = true,
            onClick = {
              vm.updateOpenVocabPromptConfig {
                it.copy(classes = it.classes.filterNot { item -> item == cls }, activePresetName = "Custom")
              }
            },
            label = { Text(cls, style = MaterialTheme.typography.labelSmall) },
            trailingIcon = { Icon(Icons.Default.Close, contentDescription = "Remove $cls", modifier = Modifier.size(14.dp)) },
          )
        }
      }
    }

    Spacer(Modifier.height(8.dp))
    HorizontalDivider()
    Spacer(Modifier.height(8.dp))
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      AutopilotButton(
        text = if (cfg.textEncoderPath != null) "Encoder Linked" else "Text Encoder .tflite",
        onClick = { encoderPicker.launch(arrayOf("*/*")) },
        icon = Icons.Default.UploadFile,
        tone = AutopilotButtonTone.SECONDARY,
        compact = true,
        modifier = Modifier.weight(1f),
        tag = "ov_link_encoder_button",
      )
      AutopilotButton(
        text = if (cfg.embeddingFilePath != null) "Embeddings Linked" else "Embeddings .npy/.json",
        onClick = { embeddingsPicker.launch(arrayOf("*/*")) },
        icon = Icons.Default.UploadFile,
        tone = AutopilotButtonTone.SECONDARY,
        compact = true,
        modifier = Modifier.weight(1f),
        tag = "ov_link_embeddings_button",
      )
    }

    Spacer(Modifier.height(8.dp))
    AutopilotButton(
      text = if (showVisualRoiEditor) "Hide YOLOE Visual ROI Boxes (${cfg.visualPromptBoxes.size})" else "Configure YOLOE Visual ROI Boxes (${cfg.visualPromptBoxes.size})",
      onClick = { showVisualRoiEditor = !showVisualRoiEditor },
      icon = Icons.Default.CropFree,
      tone = AutopilotButtonTone.SECONDARY,
      compact = true,
      modifier = Modifier.fillMaxWidth(),
      tag = "ov_toggle_visual_roi_button",
    )

    if (showVisualRoiEditor) {
      Spacer(Modifier.height(6.dp))
      Text(
        text = "ROI Box: [${"%.2f".format(roiLeft)}, ${"%.2f".format(roiTop)}, ${"%.2f".format(roiRight)}, ${"%.2f".format(roiBottom)}]",
        style = MaterialTheme.typography.labelSmall,
        color = theme.colors.textSecondary,
      )
      Slider(value = roiLeft, onValueChange = { roiLeft = it.coerceAtMost(roiRight - 0.05f) }, valueRange = 0f..0.90f)
      Slider(value = roiTop, onValueChange = { roiTop = it.coerceAtMost(roiBottom - 0.05f) }, valueRange = 0f..0.90f)
      Slider(value = roiRight, onValueChange = { roiRight = it.coerceAtLeast(roiLeft + 0.05f) }, valueRange = 0.10f..1.0f)
      Slider(value = roiBottom, onValueChange = { roiBottom = it.coerceAtLeast(roiTop + 0.05f) }, valueRange = 0.10f..1.0f)
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AutopilotButton(
          text = "Add Visual ROI",
          onClick = {
            vm.updateOpenVocabPromptConfig {
              it.copy(
                visualPromptBoxes =
                  (it.visualPromptBoxes + NormalizedPromptBox(roiLeft, roiTop, roiRight, roiBottom)).take(8)
              )
            }
          },
          tone = AutopilotButtonTone.PRIMARY,
          compact = true,
          modifier = Modifier.weight(1f),
          tag = "ov_add_roi_button",
        )
        AutopilotButton(
          text = "Clear ROIs",
          onClick = { vm.updateOpenVocabPromptConfig { it.copy(visualPromptBoxes = emptyList()) } },
          tone = AutopilotButtonTone.SECONDARY,
          compact = true,
          modifier = Modifier.weight(1f),
          tag = "ov_clear_roi_button",
        )
      }
    }
  }
}
