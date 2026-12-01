package com.example.ui.benchmark

import android.net.Uri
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.autopilot.ptconverter.PtConversionConfig
import com.autopilot.ptconverter.PtConversionStage
import com.autopilot.ptconverter.PtPrecision

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BenchmarkPtConverterCard(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current

  val ptInspection by vm.ptInspection.collectAsStateWithLifecycle()
  val ptProgress by vm.ptProgress.collectAsStateWithLifecycle()
  val ptResult by vm.ptResult.collectAsStateWithLifecycle()

  var selectedPtUri by remember { mutableStateOf<Uri?>(null) }
  var precision by remember { mutableStateOf(PtPrecision.FP32) }
  var inputRes by remember { mutableIntStateOf(640) }
  var verifyLiteRt by remember { mutableStateOf(true) }

  val ptPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        selectedPtUri = uri
        vm.inspectPtUri(uri)
      }
    }

  val exportTfliteLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
      if (uri != null) {
        vm.exportConvertedTflite(uri) { res ->
          Toast.makeText(
            context,
            if (res.isSuccess) "Exported .tflite (${res.getOrNull()?.div(1024) ?: 0} KB)"
            else "Export failed: ${res.exceptionOrNull()?.message}",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  val isBusy =
    ptProgress.stage != PtConversionStage.IDLE &&
      ptProgress.stage != PtConversionStage.COMPLETED &&
      ptProgress.stage != PtConversionStage.FAILED

  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "Experimental Sandboxed .pt → .tflite Converter",
          style = MaterialTheme.typography.titleSmall,
          color = theme.colors.textPrimary,
        )
        Text(
          text = "Safe Pickle VM + Conv/BN Folding + LiteRT Verify (App Isolated)",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
      StatusBadge(
        label = ptProgress.stage.label.uppercase(),
        tone =
          when (ptProgress.stage) {
            PtConversionStage.COMPLETED -> StatusTone.NOMINAL
            PtConversionStage.FAILED -> StatusTone.EMERGENCY
            PtConversionStage.IDLE -> StatusTone.INFO
            else -> StatusTone.WARNING
          },
      )
    }

    Spacer(Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      AutopilotButton(
        text = if (selectedPtUri != null) "Pick Another .pt" else "Select PyTorch .pt",
        onClick = { ptPicker.launch(arrayOf("*/*")) },
        enabled = !isBusy,
        icon = Icons.Default.UploadFile,
        tone = AutopilotButtonTone.SECONDARY,
        compact = true,
        modifier = Modifier.weight(1f),
        tag = "pt_select_file_button",
      )
      AutopilotButton(
        text = "Clear Sandbox",
        onClick = {
          selectedPtUri = null
          vm.clearPtSandbox()
        },
        enabled = !isBusy,
        icon = Icons.Default.Delete,
        tone = AutopilotButtonTone.SECONDARY,
        compact = true,
        tag = "pt_clear_sandbox_button",
      )
    }

    ptInspection?.let { insp ->
      Spacer(Modifier.height(8.dp))
      HorizontalDivider()
      Spacer(Modifier.height(6.dp))
      Text(
        text = "${insp.fileName} (${insp.fileSizeBytes / 1024} KB) · ${insp.detectedFormat}",
        style = MaterialTheme.typography.labelMedium,
        color = theme.colors.textPrimary,
      )
      Text(
        text = "Architecture: ${insp.familyHint} · Tensors: ${insp.tensorCount} · Params: ${insp.parameterCount / 1000}K · TorchScript: ${insp.hasTorchScriptCode}",
        style = MaterialTheme.typography.labelSmall,
        color = theme.colors.textSecondary,
      )
      if (insp.classNames.isNotEmpty()) {
        Text(
          text = "Extracted Labels (${insp.classNames.size}): ${insp.classNames.values.take(6).joinToString(", ")}${if (insp.classNames.size > 6) "..." else ""}",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.accent,
        )
      }
      insp.sampleTensors.take(4).forEach { t ->
        Text(
          text = "  • ${t.name} ${t.shapeString()} (${t.dtype})",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
      insp.issues.forEach { issue ->
        Text(
          text = "Note: $issue",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.statusWarning,
        )
      }
    }

    Spacer(Modifier.height(8.dp))
    Text("Export Options", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      PtPrecision.entries.forEach { p ->
        FilterChip(
          selected = precision == p,
          onClick = { precision = p },
          label = { Text(p.name, style = MaterialTheme.typography.labelSmall) },
        )
      }
      listOf(320, 640).forEach { sz ->
        FilterChip(
          selected = inputRes == sz,
          onClick = { inputRes = sz },
          label = { Text("${sz}×${sz}", style = MaterialTheme.typography.labelSmall) },
        )
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text("Verify Compile in Ephemeral LiteRT", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
      Switch(checked = verifyLiteRt, onCheckedChange = { verifyLiteRt = it })
    }

    Spacer(Modifier.height(6.dp))
    AutopilotButton(
      text = if (isBusy) ptProgress.stage.label else "Convert .pt → .tflite (Sandboxed)",
      onClick = {
        val uri = selectedPtUri ?: return@AutopilotButton
        vm.convertPtUri(
          uri,
          PtConversionConfig(
            precision = precision,
            inputWidth = inputRes,
            inputHeight = inputRes,
            verifyWithLiteRt = verifyLiteRt,
          ),
        )
      },
      enabled = !isBusy && selectedPtUri != null,
      icon = Icons.Default.Build,
      tone = AutopilotButtonTone.PRIMARY,
      modifier = Modifier.fillMaxWidth(),
      tag = "pt_convert_button",
    )

    if (ptProgress.stage != PtConversionStage.IDLE) {
      Spacer(Modifier.height(8.dp))
      LinearProgressIndicator(
        progress = { ptProgress.progressFraction.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(4.dp))
      Text(
        text = ptProgress.statusMessage,
        style = MaterialTheme.typography.labelSmall,
        color = if (ptProgress.stage == PtConversionStage.FAILED) theme.colors.statusEmergency else theme.colors.textSecondary,
      )
      ptProgress.auditLogs.takeLast(5).forEach { logLine ->
        Text(
          text = logLine,
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
    }

    ptResult?.takeIf { it.success }?.let { res ->
      Spacer(Modifier.height(8.dp))
      HorizontalDivider()
      Spacer(Modifier.height(6.dp))
      Text(
        text = "Output: ${res.outputFileName} (${res.outputSizeBytes / 1024} KB) · LiteRT: ${res.liteRtAccelerator ?: "Skipped"}",
        style = MaterialTheme.typography.labelMedium,
        color = theme.colors.statusNominal,
      )
      Spacer(Modifier.height(6.dp))
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AutopilotButton(
          text = "Export .tflite",
          onClick = { exportTfliteLauncher.launch(res.outputFileName ?: "converted_model.tflite") },
          icon = Icons.Default.Download,
          tone = AutopilotButtonTone.SECONDARY,
          compact = true,
          modifier = Modifier.weight(1f),
          tag = "pt_export_tflite_button",
        )
        AutopilotButton(
          text = "Load into Vision",
          onClick = {
            vm.importConvertedToRegistry { spec ->
              Toast.makeText(
                context,
                if (spec != null) "Imported ${spec.displayName} into Vision Registry"
                else "Import failed",
                Toast.LENGTH_SHORT,
              ).show()
            }
          },
          icon = Icons.Default.Science,
          tone = AutopilotButtonTone.PRIMARY,
          compact = true,
          modifier = Modifier.weight(1f),
          tag = "pt_import_registry_button",
        )
      }
    }
  }
}
