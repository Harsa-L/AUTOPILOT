package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.SwitchVideo
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.video.CameraFeedKind
import com.autopilot.video.CameraSourceProfile
import com.autopilot.vision.DetectorAvailability
import com.example.ui.components.CameraSourceManagerSheet
import com.example.ui.components.MultiModelBlendCard
import com.example.ui.components.OpenVocabQuickPromptDock

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VisionScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  onOpenBenchmarkStudio: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val visionEnabled by viewModel.visionOverlayEnabled.collectAsStateWithLifecycle()
  val targetSelectionEnabled by viewModel.targetSelectionEnabled.collectAsStateWithLifecycle()
  val hoverAssistEnabled by viewModel.hoverAssistEnabled.collectAsStateWithLifecycle()
  val arSpatialEnabled by viewModel.arSpatialAssistEnabled.collectAsStateWithLifecycle()
  val visionResult by viewModel.visionResult.collectAsStateWithLifecycle()
  val availability by viewModel.detectorAvailability.collectAsStateWithLifecycle()
  val availableModels by viewModel.availableVisionModels.collectAsStateWithLifecycle()
  val blendConfig by viewModel.visionBlendConfig.collectAsStateWithLifecycle()
  val slotStatuses by viewModel.visionSlotStatuses.collectAsStateWithLifecycle()
  val delegateBenchmarks by viewModel.visionDelegateBenchmarks.collectAsStateWithLifecycle()
  val isBenchmarkingDelegates by viewModel.isBenchmarkingDelegates.collectAsStateWithLifecycle()
  val openVocabConfig by viewModel.visionOpenVocabConfig.collectAsStateWithLifecycle()
  val activeCameraProfile by viewModel.activeCameraProfile.collectAsStateWithLifecycle()
  val multiCamLayoutMode by viewModel.multiCamLayoutMode.collectAsStateWithLifecycle()
  val multiCamBlendAlpha by viewModel.multiCamBlendAlpha.collectAsStateWithLifecycle()
  val savedRemoteProfiles by viewModel.savedRemoteCameraProfiles.collectAsStateWithLifecycle()
  val detectedPhoneCameras by viewModel.detectedPhoneCameras.collectAsStateWithLifecycle()
  val discoveredLanCameras by viewModel.discoveredLanCameras.collectAsStateWithLifecycle()
  val isScanningLanCameras by viewModel.isScanningLanCameras.collectAsStateWithLifecycle()
  val auxRemoteProfile by viewModel.auxRemoteProfile.collectAsStateWithLifecycle()
  val dualFeedConcurrentCvEnabled by viewModel.dualFeedConcurrentCvEnabled.collectAsStateWithLifecycle()
  val wifiGeoEnabled by viewModel.wifiGeolocationEnabled.collectAsStateWithLifecycle()
  val reconstruction3DEnabled by viewModel.reconstruction3DEnabled.collectAsStateWithLifecycle()
  val spatialRadarVisible by viewModel.spatialRadarVisible.collectAsStateWithLifecycle()
  val wifiDronePose by viewModel.wifiDronePose.collectAsStateWithLifecycle()
  val reconstruction3D by viewModel.reconstruction3D.collectAsStateWithLifecycle()
  val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
  val selectedEntry by viewModel.selectedEntry.collectAsStateWithLifecycle()
  val caps = selectedEntry.capabilities
  var roiDrawInfoPending by remember { mutableStateOf(false) }
  var showCameraSheet by remember { mutableStateOf(false) }
  var pendingCamAfterPerm by remember { mutableStateOf<CameraSourceProfile?>(null) }
  var pendingSpatialType by remember { mutableStateOf(0) }

  val camPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      val p = pendingCamAfterPerm
      pendingCamAfterPerm = null
      if (granted && p != null) viewModel.selectProductionCameraProfile(p)
    }

  val wifiPermLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
      val ok = res.values.all { it }
      val t = pendingSpatialType
      pendingSpatialType = 0
      if (ok) {
        if (t == 1) viewModel.setWifiGeolocationEnabled(true)
        else if (t == 2) viewModel.setReconstruction3DEnabled(true)
      } else {
        Toast.makeText(context, "Location / Nearby Wi-Fi permission required for Wi-Fi RTT/RSSI", Toast.LENGTH_SHORT).show()
      }
    }

  fun requestSpatialEnable(type: Int) {
    val req =
      buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.NEARBY_WIFI_DEVICES)
      }
    val missing = req.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
    if (missing.isEmpty()) {
      if (type == 1) viewModel.setWifiGeolocationEnabled(true)
      else viewModel.setReconstruction3DEnabled(true)
    } else {
      pendingSpatialType = type
      wifiPermLauncher.launch(missing.toTypedArray())
    }
  }

  val modelPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        viewModel.importYoloModelUri(uri) { ok ->
          Toast.makeText(
            context,
            if (ok) "Detection model loaded" else "Unable to load selected .tflite file",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      TopAppBar(
        title = { Text("Computer Vision") },
        navigationIcon = {
          IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.size(48.dp).testTag("vision_back_button"),
          ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Flight")
          }
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = theme.colors.surface,
            titleContentColor = theme.colors.textPrimary,
            navigationIconContentColor = theme.colors.textPrimary,
          ),
      )
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(), elevated = true) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Object Detection & Tracking",
                style = MaterialTheme.typography.titleMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text =
                  when (val a = availability) {
                    is DetectorAvailability.Ready -> "${a.modelLabel} active (${a.acceleratorLabel})"
                    is DetectorAvailability.ModelNotProvisioned ->
                      "Import a .tflite YOLO / YOLOE / YOLO-WORLD model to enable detections"
                    is DetectorAvailability.Unavailable -> a.reason
                  },
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            StatusBadge(
              label =
                when (availability) {
                  is DetectorAvailability.Ready -> "READY"
                  is DetectorAvailability.ModelNotProvisioned -> "NO MODEL"
                  is DetectorAvailability.Unavailable -> "OFFLINE"
                },
              tone =
                when (availability) {
                  is DetectorAvailability.Ready -> StatusTone.NOMINAL
                  is DetectorAvailability.ModelNotProvisioned -> StatusTone.WARNING
                  is DetectorAvailability.Unavailable -> StatusTone.EMERGENCY
                },
            )
          }

          Spacer(Modifier.height(10.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Enable Vision Overlay",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text = "Display boxes, OBB, Pose, Masks, SemSeg & motion vectors on flight video",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = visionEnabled,
              onCheckedChange = { viewModel.toggleVisionOverlay(it) },
              modifier = Modifier.testTag("vision_overlay_switch"),
            )
          }

          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Interactive Target Selection",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text = "Tap any tracked object from any model to lock; long-press for flight actions",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = targetSelectionEnabled,
              onCheckedChange = { viewModel.toggleTargetSelection(it) },
              modifier = Modifier.testTag("vision_target_select_switch"),
            )
          }

          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "AR Depth & Surface Recognition",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              val spatialText = visionResult?.arSpatialResult?.statusLabel
              Text(
                text =
                  if (arSpatialEnabled) {
                    spatialText ?: "Active (ML Depth + OpenCV ground/obstacle plane estimation)"
                  } else {
                    "Optional floor/obstacle surface detection & depth-assisted target ranging"
                  },
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = arSpatialEnabled,
              onCheckedChange = { viewModel.setProductionArSpatialEnabled(it) },
              modifier = Modifier.testTag("vision_ar_spatial_switch"),
            )
          }

          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "Optical-Flow Hover Assist (Exp)",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              val flowCount = visionResult?.validFlowCount ?: 0
              Text(
                text =
                  if (hoverAssistEnabled) {
                    "Active while flying (±20% lat / ±15% yaw · 600ms manual holdoff · $flowCount vec)"
                  } else {
                    "Visual PD drift damping using Lucas-Kanade optical flow (yields immediately to pilot)"
                  },
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = hoverAssistEnabled,
              enabled = !caps.isVideoOnly,
              onCheckedChange = { viewModel.toggleHoverAssist(it) },
              modifier = Modifier.testTag("vision_hover_assist_switch"),
            )
          }

          Spacer(Modifier.height(10.dp))
          AutopilotButton(
            text = "Import Detection Model (.tflite)",
            onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
            icon = Icons.Default.UploadFile,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            modifier = Modifier.fillMaxWidth(),
            tag = "import_yolo_model_button",
          )
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "Multi-Camera Feeds & Wi-Fi 3D Geolocation",
                style = MaterialTheme.typography.titleMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text = "Active: ${activeCameraProfile.displayName} (${multiCamLayoutMode.label})",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.accent,
              )
            }
            StatusBadge(
              label = if (wifiDronePose.rttHardwareSupported) "RTT CAPABLE" else "WIFI EKF",
              tone = if (wifiGeoEnabled) StatusTone.NOMINAL else StatusTone.INFO,
            )
          }
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Offline Wi-Fi + RTT Geolocation", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text(wifiDronePose.statusMessage, style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = wifiGeoEnabled,
              onCheckedChange = { enabled ->
                if (enabled) requestSpatialEnable(1)
                else viewModel.setWifiGeolocationEnabled(false)
              },
              modifier = Modifier.testTag("vision_wifi_geo_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Real-Time 3D Voxel Reconstruction", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              val clearStr =
                if (reconstruction3D.clearance.minClearanceM.isFinite()) "Min Clear ${"%.1f".format(reconstruction3D.clearance.minClearanceM)}m"
                else "No close obstacles"
              Text("${reconstruction3D.activeVoxelCount} voxels · $clearStr", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = reconstruction3DEnabled,
              onCheckedChange = { enabled ->
                if (enabled) requestSpatialEnable(2)
                else viewModel.setReconstruction3DEnabled(false)
              },
              modifier = Modifier.testTag("vision_3d_recon_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("3D Tactical Radar HUD", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Show phone, Wi-Fi drone pose & 3D voxels on cockpit", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = spatialRadarVisible,
              onCheckedChange = { viewModel.setSpatialRadarVisible(it) },
              modifier = Modifier.testTag("vision_spatial_radar_switch"),
            )
          }
          Spacer(Modifier.height(10.dp))
          AutopilotButton(
            text = "Manage Cameras & Remote Feeds",
            onClick = { showCameraSheet = true },
            icon = Icons.Default.SwitchVideo,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            modifier = Modifier.fillMaxWidth(),
            tag = "open_camera_source_manager_button",
          )
        }
      }

      item {
        val activeModel =
          availableModels.firstOrNull { it.id == prefs.visionSelectedModelId } ?: availableModels.firstOrNull()
        MultiModelBlendCard(
          models = availableModels,
          selectedModel = activeModel,
          blendConfig = blendConfig,
          slotStatuses = slotStatuses,
          onRefreshModels = { viewModel.refreshProductionModels() },
          onSelectPrimary = { viewModel.selectProductionVisionModel(it) },
          onToggleAuxiliary = { spec, enabled -> viewModel.toggleProductionAuxModel(spec, enabled) },
          onSelectBlendMode = { viewModel.setProductionBlendMode(it) },
          onAuxWeightChange = { id, weight -> viewModel.setProductionSlotWeight(id, weight) },
          onUpdateEnabledTasks = { viewModel.setProductionEnabledTasks(it) },
          delegateBenchmarks = delegateBenchmarks,
          isBenchmarkingDelegates = isBenchmarkingDelegates,
          onBenchmarkDelegates = { viewModel.benchmarkProductionDelegates() },
          onSelectSlotDelegatePolicy = { modelId, isPrimary, policy ->
            viewModel.setProductionSlotDelegatePolicy(modelId, isPrimary, policy)
          },
          modifier = Modifier.widthIn(max = 720.dp),
        )
      }

      item {
        OpenVocabQuickPromptDock(
          config = openVocabConfig,
          visualRoiDrawActive = roiDrawInfoPending,
          onToggleVisualRoiDraw = {
            roiDrawInfoPending = !roiDrawInfoPending
            Toast.makeText(
              context,
              "Open Flight Cockpit CV drawer -> Select ROI on Feed to drag a box over live video",
              Toast.LENGTH_SHORT,
            ).show()
          },
          onUpdateConfig = { viewModel.updateProductionOpenVocabPrompt(it) },
          modifier = Modifier.widthIn(max = 720.dp),
          compactMode = false,
        )
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(
                text = "Vision Benchmark Studio",
                style = MaterialTheme.typography.titleMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text =
                  "Test LiteRT YOLO, YOLOE & YOLO-WORLD models offline with phone camera or video files, OpenCV native processing, sandboxed .pt converter, and full AR Drone Simulation. Completely isolated from flight control.",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            StatusBadge(label = "ISOLATED", tone = StatusTone.INFO)
          }
          Spacer(Modifier.height(10.dp))
          AutopilotButton(
            text = "Open Vision Benchmark Studio",
            onClick = onOpenBenchmarkStudio,
            icon = Icons.Default.Science,
            tone = AutopilotButtonTone.PRIMARY,
            compact = true,
            modifier = Modifier.fillMaxWidth(),
            tag = "open_vision_benchmark_button",
          )
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Tracking & Standoff Defaults",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(10.dp))

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Minimum Tracking Distance",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            Text(
              text = "${"%.1f".format(prefs.visionDefaultMinDistanceM)} m",
              style = MaterialTheme.typography.labelMedium,
              color = theme.colors.textPrimary,
            )
          }
          Slider(
            value = prefs.visionDefaultMinDistanceM,
            onValueChange = {
              viewModel.updateVisionTrackingDefaults(it, prefs.visionTrackingAuthority)
            },
            valueRange = 1.0f..8.0f,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Tracking Stick Authority",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            Text(
              text = "${(prefs.visionTrackingAuthority * 100).toInt()}%",
              style = MaterialTheme.typography.labelMedium,
              color = theme.colors.textPrimary,
            )
          }
          Slider(
            value = prefs.visionTrackingAuthority,
            onValueChange = {
              viewModel.updateVisionTrackingDefaults(prefs.visionDefaultMinDistanceM, it)
            },
            valueRange = 0.15f..0.60f,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Detection Confidence",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            Text(
              text = "${(prefs.visionConfidenceThreshold * 100).toInt()}%",
              style = MaterialTheme.typography.labelMedium,
              color = theme.colors.textPrimary,
            )
          }
          Slider(
            value = prefs.visionConfidenceThreshold,
            onValueChange = { viewModel.updateVisionConfidence(it) },
            valueRange = 0.20f..0.85f,
          )
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Camera Distance Calibration",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Lens Focal Length",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            Text(
              text = "${prefs.calibrationFocalLengthPx.toInt()} px",
              style = MaterialTheme.typography.labelMedium,
              color = theme.colors.textPrimary,
            )
          }
          Slider(
            value = prefs.calibrationFocalLengthPx,
            onValueChange = { viewModel.updateVisionCalibration(it, prefs.calibrationVerified) },
            valueRange = 200f..1600f,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Calibrated Intrinsics",
              style = MaterialTheme.typography.bodyMedium,
              color = theme.colors.textPrimary,
            )
            Switch(
              checked = prefs.calibrationVerified,
              onCheckedChange = {
                viewModel.updateVisionCalibration(prefs.calibrationFocalLengthPx, it)
              },
              modifier = Modifier.testTag("calibration_verified_switch"),
            )
          }
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Supported Vision Actions (${selectedEntry.descriptor.displayName})",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(8.dp))
          CapabilityRow("Visual Target Lock", caps.supportsVideoStream)
          CapabilityRow("Horizontal Yaw Centering & Follow", caps.supportsVideoStream)
          CapabilityRow("Distance Maintenance (Pitch)", caps.supportsVideoStream)
          CapabilityRow("Vertical Camera Tilt Tracking", caps.supportsCameraTilt)
          CapabilityRow("Autonomous Position / Altitude Hold", caps.supportsAltitudeHold || caps.reportsGps)
        }
      }
    }

    if (showCameraSheet) {
      CameraSourceManagerSheet(
        activeProfile = activeCameraProfile,
        layoutMode = multiCamLayoutMode,
        blendAlpha = multiCamBlendAlpha,
        savedRemoteProfiles = savedRemoteProfiles,
        detectedPhoneCameras = detectedPhoneCameras,
        wifiGeoEnabled = wifiGeoEnabled,
        reconstruction3DEnabled = reconstruction3DEnabled,
        radarVisible = spatialRadarVisible,
        wifiPose = wifiDronePose,
        reconstruction = reconstruction3D,
        onSelectProfile = { profile ->
          if (profile.kind == CameraFeedKind.PHONE_REAR || profile.kind == CameraFeedKind.PHONE_FRONT) {
            val granted =
              ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
              pendingCamAfterPerm = profile
              camPermLauncher.launch(Manifest.permission.CAMERA)
              return@CameraSourceManagerSheet
            }
          }
          viewModel.selectProductionCameraProfile(profile)
        },
        onSelectLayoutMode = { viewModel.setMultiCamLayoutMode(it) },
        onBlendAlphaChange = { viewModel.setMultiCamBlendAlpha(it) },
        onSaveRemoteProfile = { viewModel.saveRemoteCameraProfile(it, selectAfterSave = true) },
        onDeleteRemoteProfile = { viewModel.removeRemoteCameraProfile(it) },
        onToggleWifiGeo = { enabled ->
          if (enabled) requestSpatialEnable(1) else viewModel.setWifiGeolocationEnabled(false)
        },
        onToggleReconstruction3D = { enabled ->
          if (enabled) requestSpatialEnable(2) else viewModel.setReconstruction3DEnabled(false)
        },
        onToggleRadarVisible = { viewModel.setSpatialRadarVisible(it) },
        onResetOrigin = { viewModel.resetSpatialGeolocationOrigin() },
        onRefreshPhoneCameras = { viewModel.refreshDetectedPhoneCameras() },
        onDismiss = {
          viewModel.stopLanCameraDiscovery()
          showCameraSheet = false
        },
        discoveredLanCameras = discoveredLanCameras,
        isScanningLanCameras = isScanningLanCameras,
        onStartLanDiscovery = { viewModel.startLanCameraDiscovery() },
        onAddDiscoveredLanCamera = { viewModel.addDiscoveredLanCamera(it, selectAfterSave = true) },
        auxRemoteProfile = auxRemoteProfile,
        onSelectAuxRemoteProfile = { viewModel.selectAuxRemoteProfile(it) },
        dualFeedConcurrentCvEnabled = dualFeedConcurrentCvEnabled,
        onToggleDualFeedConcurrentCv = { viewModel.setDualFeedConcurrentCvEnabled(it) },
        onCalibrateWifiAtMeters = { viewModel.calibrateWifiRangingAtDistance(it) },
        onSetWifiPathLossEnvironment = { viewModel.setWifiPathLossEnvironment(it) },
      )
    }
  }
}

@Composable
private fun CapabilityRow(label: String, supported: Boolean) {
  val theme = LocalResolvedTheme.current
  Row(
    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = theme.colors.textPrimary,
      modifier = Modifier.weight(1f).padding(end = 12.dp),
    )
    Text(
      text = if (supported) "Supported" else "Unsupported",
      style = MaterialTheme.typography.labelSmall,
      color = if (supported) theme.colors.accent else theme.colors.textSecondary,
    )
  }
}
