package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.core.common.VerificationStatus
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.designsystem.ThemeAppearanceMode
import com.autopilot.drone.protocolapi.VideoTransportType
import com.autopilot.flight.control.FlightState
import com.autopilot.flight.gravity.GravityPreset
import com.autopilot.flight.gravity.GravityResponseCurve
import com.autopilot.flight.input.StickInputProfile
import com.autopilot.flight.touch.JoystickMode
import com.autopilot.video.MvFilterPreset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  onOpenAircraft: () -> Unit,
  onOpenFlightControls: () -> Unit,
  onOpenAppearance: () -> Unit,
  onOpenLogs: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val selectedEntry by viewModel.selectedEntry.collectAsStateWithLifecycle()
  val sensitivity by viewModel.sensitivity.collectAsStateWithLifecycle()
  val themeState by viewModel.themeState.collectAsStateWithLifecycle()
  val sessions by viewModel.flightSessions.collectAsStateWithLifecycle()
  val gamepadStatus by viewModel.gamepadStatus.collectAsStateWithLifecycle()

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      SettingsTopBar(title = "Settings", onBack = onNavigateBack, backTag = "settings_back_button")
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        SettingsNavRow(
          icon = Icons.Default.Flight,
          title = "Aircraft & Link",
          subtitle = selectedEntry.descriptor.displayName,
          onClick = onOpenAircraft,
          tag = "settings_row_aircraft",
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
        )
      }
      item {
        val padSummary =
          if (gamepadStatus.connected) " · Gamepad: ${gamepadStatus.controllerName ?: "Connected"}"
          else ""
        SettingsNavRow(
          icon = Icons.Default.Tune,
          title = "Flight Controls, Gamepad & Trim",
          subtitle =
            "Deadzone ${(sensitivity.deadzone * 100).toInt()}% · Expo ${(sensitivity.expo * 100).toInt()}%$padSummary",
          onClick = onOpenFlightControls,
          tag = "settings_row_controls",
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
        )
      }
      item {
        SettingsNavRow(
          icon = Icons.Default.Palette,
          title = "Appearance & Theme",
          subtitle = "${theme.themeName} · ${themeState.appearanceMode.name.lowercase().replaceFirstChar { it.uppercase() }}",
          onClick = onOpenAppearance,
          tag = "settings_row_appearance",
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
        )
      }
      item {
        SettingsNavRow(
          icon = Icons.Default.History,
          title = "Flight History",
          subtitle = "${sessions.size} recorded sessions",
          onClick = onOpenLogs,
          tag = "settings_row_logs",
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsAircraftScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val selectedEntry by viewModel.selectedEntry.collectAsStateWithLifecycle()
  val hostIp by viewModel.customHostIp.collectAsStateWithLifecycle()
  val videoOverride by viewModel.videoTransportOverride.collectAsStateWithLifecycle()
  val wifiLink by viewModel.wifiLink.collectAsStateWithLifecycle()
  val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
  val flightState by viewModel.flightState.collectAsStateWithLifecycle()
  val diagSummary by viewModel.diagSummary.collectAsStateWithLifecycle()
  val detectedMatch = remember(wifiLink.ssid) { viewModel.detectedProtocolFromWifi() }
  val detectedMatches = remember(wifiLink.ssid) {
    wifiLink.ssid?.let { com.autopilot.drone.protocolapi.ProtocolCompatibilityRegistry.findMatchesBySsid(it) }
      .orEmpty()
  }
  var rtspPathText by remember { mutableStateOf(prefs.customRtspPath) }
  var videoPortText by remember {
    mutableStateOf(if (prefs.customVideoPort > 0) prefs.customVideoPort.toString() else "")
  }
  var passwordDigits by remember { mutableStateOf("") }
  var showServoProbeDialog by remember { mutableStateOf(false) }

  LaunchedEffect(prefs.customRtspPath, prefs.customVideoPort) {
    if (rtspPathText != prefs.customRtspPath) rtspPathText = prefs.customRtspPath
    val expectedPortStr = if (prefs.customVideoPort > 0) prefs.customVideoPort.toString() else ""
    if (videoPortText != expectedPortStr) videoPortText = expectedPortStr
  }

  LaunchedEffect(flightState, selectedEntry.descriptor.id) {
    if (flightState != FlightState.Disconnected) {
      viewModel.refreshDiagSummary()
    }
  }

  val requiredPermissions = remember {
    buildList {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
        add(Manifest.permission.POST_NOTIFICATIONS)
      } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
      }
    }
  }

  val permissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
      if (granted.values.all { it }) {
        viewModel.bindWifiApForSelectedProtocol()
      } else {
        Toast.makeText(context, "Wi-Fi permission is needed to bind directly to the aircraft AP.", Toast.LENGTH_SHORT).show()
      }
    }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      SettingsTopBar(title = "Aircraft & Link", onBack = onNavigateBack, backTag = "settings_sub_back")
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        val desc = selectedEntry.descriptor
        val caps = selectedEntry.capabilities
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(), elevated = true) {
          Text(
            text = "Connection Gateway",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(8.dp))
          OutlinedTextField(
            value = hostIp,
            onValueChange = { viewModel.updateHostIp(it) },
            label = { Text("Aircraft IP Address") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("host_ip_input"),
          )
          if (desc.alternateHostIps.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              (listOf(desc.defaultHostIp) + desc.alternateHostIps).distinct().forEach { presetIp ->
                FilterChip(
                  selected = hostIp == presetIp,
                  onClick = { viewModel.updateHostIp(presetIp) },
                  label = { Text(presetIp) },
                )
              }
            }
          }
          if (caps.supportedVideoModes.size > 1) {
            Spacer(Modifier.height(10.dp))
            Text(
              text = "Video Stream Mode",
              style = MaterialTheme.typography.labelMedium,
              color = theme.colors.textSecondary,
            )
            Spacer(Modifier.height(4.dp))
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              val activeMode = videoOverride ?: desc.videoTransport
              caps.supportedVideoModes.forEach { mode ->
                FilterChip(
                  selected = activeMode == mode,
                  onClick = { viewModel.selectVideoTransportOverride(mode) },
                  label = { Text(formatVideoModeLabel(mode)) },
                  modifier = Modifier.testTag("video_mode_${mode.name.lowercase()}"),
                )
              }
            }
          }
          Spacer(Modifier.height(10.dp))
          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            AutopilotButton(
              text = "Bind Aircraft Wi-Fi",
              onClick = {
                val allGranted =
                  requiredPermissions.all {
                    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                  }
                if (allGranted) viewModel.bindWifiApForSelectedProtocol()
                else permissionLauncher.launch(requiredPermissions.toTypedArray())
              },
              icon = Icons.Default.Wifi,
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "bind_drone_ap_button",
            )
            AutopilotButton(
              text = "System Wi-Fi",
              onClick = {
                context.startActivity(viewModel.wifiController.createOpenWifiSettingsIntent())
              },
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "open_wifi_settings_button",
            )
          }
          wifiLink.ssid?.let { ssid ->
            Spacer(Modifier.height(8.dp))
            Text(
              text = "Connected network: $ssid",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            if (detectedMatches.size > 1) {
              Spacer(Modifier.height(6.dp))
              Text(
                text = "Ambiguous SSID prefix ($ssid) — choose matching variant:",
                style = MaterialTheme.typography.labelSmall,
                color = theme.colors.statusWarning,
              )
              Spacer(Modifier.height(4.dp))
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                detectedMatches.forEach { match ->
                  FilterChip(
                    selected = match.descriptor.id == desc.id,
                    onClick = { viewModel.selectProtocol(match.descriptor.id) },
                    label = { Text(match.descriptor.displayName.substringBefore(" (")) },
                    modifier = Modifier.testTag("ssid_match_chip_${match.descriptor.id}"),
                  )
                }
              }
            } else if (detectedMatch != null && detectedMatch.descriptor.id != desc.id) {
              Spacer(Modifier.height(6.dp))
              AutopilotButton(
                text = "Match ${detectedMatch.descriptor.displayName.substringBefore(" (")}",
                onClick = { viewModel.selectProtocol(detectedMatch.descriptor.id) },
                tone = AutopilotButtonTone.PRIMARY,
                compact = true,
                tag = "auto_match_wifi_protocol_button",
              )
            }
          }
          Spacer(Modifier.height(12.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Auto RTSP UDP Fallback", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Retries UDP RTP automatically when firmware rejects TCP interleaved (461)", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.rtspAutoFallback,
              onCheckedChange = {
                viewModel.updateLinkEndpointSettings(
                  rtspAutoFallback = it,
                  customRtspPath = rtspPathText,
                  customVideoPort = videoPortText.toIntOrNull() ?: 0,
                )
              },
              modifier = Modifier.testTag("rtsp_fallback_switch"),
            )
          }
          Spacer(Modifier.height(8.dp))
          OutlinedTextField(
            value = rtspPathText,
            onValueChange = { next ->
              rtspPathText = next
              viewModel.updateLinkEndpointSettings(
                rtspAutoFallback = prefs.rtspAutoFallback,
                customRtspPath = next,
                customVideoPort = videoPortText.toIntOrNull() ?: 0,
              )
            },
            label = { Text("Manual RTSP Path (Optional)") },
            placeholder = { Text(desc.rtspPath ?: "/live/ch00_1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("custom_rtsp_path_input"),
          )
          Spacer(Modifier.height(8.dp))
          val autoResolvedPort = desc.resolvedVideoPort(videoOverride ?: desc.videoTransport)
          OutlinedTextField(
            value = videoPortText,
            onValueChange = { next ->
              val digits = next.filter { it.isDigit() }.take(5)
              videoPortText = digits
              viewModel.updateLinkEndpointSettings(
                rtspAutoFallback = prefs.rtspAutoFallback,
                customRtspPath = rtspPathText,
                customVideoPort = digits.toIntOrNull() ?: 0,
              )
            },
            label = { Text("Manual Video Port (Optional)") },
            placeholder = { Text("Auto ($autoResolvedPort)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("custom_video_port_input"),
          )
          Spacer(Modifier.height(10.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                "Allow Experimental Flight Commands",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                if (desc.verificationStatus == VerificationStatus.EXPERIMENTAL) {
                  "Required to arm/fly experimental profiles like ${desc.displayName}"
                } else {
                  "Permits arming & flight commands on experimental profiles (e.g. X69 LG)"
                },
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = prefs.allowExperimentalFlightCommands,
              onCheckedChange = { viewModel.updateExperimentalFlightAllowed(it) },
              modifier = Modifier.testTag("allow_experimental_commands_switch"),
            )
          }
        }
      }

      item {
        val caps = selectedEntry.capabilities
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Default.Videocam,
              contentDescription = null,
              tint = theme.colors.accent,
              modifier = Modifier.size(20.dp),
            )
            Text(
              text = "Camera Orientation, MV Filter & SD Capture",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
            )
          }
          Spacer(Modifier.height(10.dp))
          Text(
            text = "Video Feed Rotation",
            style = MaterialTheme.typography.labelMedium,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(4.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
              selected = prefs.videoRotationAuto,
              onClick = {
                viewModel.updateVideoTransformSettings(
                  rotationDeg = selectedEntry.descriptor.defaultAutoRotationDeg,
                  mirrorHorizontal = prefs.videoMirrorHorizontal,
                  mvFilterPreset = prefs.mvFilterPreset,
                  firmwareSdTriggerEnabled = prefs.firmwareSdTriggerEnabled,
                  videoRotationAuto = true,
                )
              },
              label = { Text("Auto (${selectedEntry.descriptor.defaultAutoRotationDeg}°)") },
              modifier = Modifier.testTag("video_rot_auto"),
            )
            listOf(0, 90, 180, 270).forEach { deg ->
              FilterChip(
                selected = !prefs.videoRotationAuto && prefs.videoRotationDeg == deg,
                onClick = {
                  viewModel.updateVideoTransformSettings(
                    rotationDeg = deg,
                    mirrorHorizontal = prefs.videoMirrorHorizontal,
                    mvFilterPreset = prefs.mvFilterPreset,
                    firmwareSdTriggerEnabled = prefs.firmwareSdTriggerEnabled,
                    videoRotationAuto = false,
                  )
                },
                label = { Text("${deg}°") },
                modifier = Modifier.testTag("video_rot_$deg"),
              )
            }
          }
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Horizontal Mirror", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Flip camera preview horizontally", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.videoMirrorHorizontal,
              onCheckedChange = {
                viewModel.updateVideoTransformSettings(
                  rotationDeg = prefs.videoRotationDeg,
                  mirrorHorizontal = it,
                  mvFilterPreset = prefs.mvFilterPreset,
                  firmwareSdTriggerEnabled = prefs.firmwareSdTriggerEnabled,
                  videoRotationAuto = prefs.videoRotationAuto,
                )
              },
              modifier = Modifier.testTag("video_mirror_switch"),
            )
          }
          Spacer(Modifier.height(8.dp))
          Text(
            text = "MV Visual Filter",
            style = MaterialTheme.typography.labelMedium,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(4.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            MvFilterPreset.entries.forEach { preset ->
              FilterChip(
                selected = prefs.mvFilterPreset == preset,
                onClick = {
                  viewModel.updateVideoTransformSettings(
                    rotationDeg = prefs.videoRotationDeg,
                    mirrorHorizontal = prefs.videoMirrorHorizontal,
                    mvFilterPreset = preset,
                    firmwareSdTriggerEnabled = prefs.firmwareSdTriggerEnabled,
                    videoRotationAuto = prefs.videoRotationAuto,
                  )
                },
                label = { Text(preset.label) },
                modifier = Modifier.testTag("settings_mv_${preset.name.lowercase()}"),
              )
            }
          }
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Firmware SD Capture Trigger", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text(
                if (caps.supportsFirmwareSdCapture) "Also send wire photo/record trigger to aircraft SD slot"
                else "Aircraft profile uses local MediaStore capture only",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = prefs.firmwareSdTriggerEnabled,
              enabled = caps.supportsFirmwareSdCapture,
              onCheckedChange = {
                viewModel.updateVideoTransformSettings(
                  rotationDeg = prefs.videoRotationDeg,
                  mirrorHorizontal = prefs.videoMirrorHorizontal,
                  mvFilterPreset = prefs.mvFilterPreset,
                  firmwareSdTriggerEnabled = it,
                  videoRotationAuto = prefs.videoRotationAuto,
                )
              },
              modifier = Modifier.testTag("firmware_sd_trigger_switch"),
            )
          }
        }
      }

      item {
        val caps = selectedEntry.capabilities
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Supported Aircraft Controls",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(8.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            if (caps.isVideoOnly) StatusBadge("Video-Only Feed", StatusTone.WARNING)
            if (caps.supportsCameraSwitch) StatusBadge("Dual Camera", StatusTone.NOMINAL)
            if (caps.supportsUnlockCommand) StatusBadge("Wire Unlock", StatusTone.NOMINAL)
            if (caps.supportsTakeoff) StatusBadge("Takeoff", StatusTone.NOMINAL)
            if (caps.supportsControlledLanding) StatusBadge("Controlled Land", StatusTone.NOMINAL)
            if (caps.supportsFlip) StatusBadge("360° Flip", StatusTone.NOMINAL)
            if (caps.supportsFastFly) StatusBadge("Fast Fly", StatusTone.NOMINAL)
            if (caps.supportsSpeedTiers) StatusBadge("Speed Tiers", StatusTone.NOMINAL)
            if (caps.supportsHeadlessMode) StatusBadge("Headless Mode", StatusTone.NOMINAL)
            if (caps.supportsGyroCalibration) StatusBadge("Gyro Cal", StatusTone.NOMINAL)
            if (caps.supportsCameraTilt) StatusBadge("Camera Tilt", StatusTone.NOMINAL)
            if (caps.supportsLightControl) StatusBadge("Lights", StatusTone.NOMINAL)
            if (caps.supportsFixedHeightFlag) StatusBadge("Alt-Hold Bit", StatusTone.NOMINAL)
            if (caps.supportsCooingdvPassword) StatusBadge("0x0A Password", StatusTone.NOMINAL)
            if (caps.supportsPhotoCapture) StatusBadge("Snapshot", StatusTone.NOMINAL)
            if (caps.supportsVideoRecording) StatusBadge("MP4 Record", StatusTone.NOMINAL)
            if (caps.supportsFirmwareSdCapture) StatusBadge("SD Trigger", StatusTone.NOMINAL)
            if (caps.supportsEmergencyMotorStop) StatusBadge("E-Stop", StatusTone.WARNING)
          }
        }
      }

      if (selectedEntry.capabilities.supportsCooingdvPassword) {
        item {
          AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
            Text(
              text = "CooingDV Wi-Fi Password (0x0A)",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
              text = "Sends 8 numeric digits (0-9) to CooingDV firmware IDs 80/81/82/85 on active connection.",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              OutlinedTextField(
                value = passwordDigits,
                onValueChange = { next -> passwordDigits = next.filter { it.isDigit() }.take(8) },
                label = { Text("8-Digit PIN") },
                placeholder = { Text("12345678") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("cooingdv_password_input"),
              )
              AutopilotButton(
                text = "Send",
                onClick = {
                  val ok = viewModel.sendCooingdvPassword(passwordDigits)
                  Toast.makeText(
                    context,
                    if (ok) "0x0A password packet transmitted" else "Connect first and enter 8 digits",
                    Toast.LENGTH_SHORT,
                  ).show()
                },
                enabled = passwordDigits.length == 8 && flightState != FlightState.Disconnected,
                compact = true,
                tag = "cooingdv_password_send",
              )
            }
          }
        }
      }

      item {
        val caps = selectedEntry.capabilities
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Link Diagnostics & Ground Probe",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
              modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            AutopilotButton(
              text = "Refresh",
              onClick = { viewModel.refreshDiagSummary() },
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "refresh_diag_button",
            )
          }
          Spacer(Modifier.height(6.dp))
          Text(
            text = diagSummary.ifBlank { "No active diagnostic capture (connect aircraft link to inspect CooingDV ID / Jieli :1234 probe)." },
            style = MaterialTheme.typography.bodySmall,
            color = theme.colors.textSecondary,
            modifier = Modifier.testTag("diag_summary_text"),
          )
          if (!caps.isVideoOnly) {
            Spacer(Modifier.height(10.dp))
            AutopilotButton(
              text = "Ground Servo / Aux Probe",
              onClick = { showServoProbeDialog = true },
              enabled = flightState != FlightState.Disconnected,
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "servo_probe_open_button",
            )
          }
        }
      }

      item {
        Text(
          text = "Compatible Aircraft Profiles",
          style = MaterialTheme.typography.titleMedium,
          color = theme.colors.textPrimary,
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
        )
      }

      items(viewModel.productionProtocols, key = { it.descriptor.id }) { entry ->
        val desc = entry.descriptor
        val selected = desc.id == selectedEntry.descriptor.id
        Surface(
          modifier =
            Modifier.widthIn(max = 720.dp)
              .fillMaxWidth()
              .testTag("protocol_card_${desc.id}")
              .clickable { viewModel.selectProtocol(desc.id) },
          shape = RoundedCornerShape(theme.components.cardRadius),
          color = if (selected) theme.colors.surfaceElevated else theme.colors.surface,
          border =
            BorderStroke(
              width = if (selected) 1.5.dp else 1.dp,
              color = if (selected) theme.colors.accent else theme.colors.borderSubtle,
            ),
        ) {
          Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = desc.displayName,
                style = MaterialTheme.typography.titleMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text = desc.knownModels.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            if (selected) {
              Icon(
                Icons.Default.Check,
                contentDescription = "Selected aircraft",
                tint = theme.colors.accent,
              )
            }
          }
        }
      }
    }
  }

  if (showServoProbeDialog) {
    ServoProbeDialog(
      onUpdateProbe = { enabled, byteIdx, hexVal ->
        viewModel.setServoProbe(enabled, byteIdx, hexVal)
      },
      onDismiss = {
        viewModel.setServoProbe(false, 9, 0)
        showServoProbeDialog = false
      },
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServoProbeDialog(
  onUpdateProbe: (enabled: Boolean, byteIndex: Int, hexValue: Int) -> Unit,
  onDismiss: () -> Unit,
) {
  var byteIndex by remember { mutableIntStateOf(9) }
  var hexValue by remember { mutableIntStateOf(0) }
  var active by remember { mutableStateOf(false) }

  DisposableEffect(Unit) {
    onDispose { onUpdateProbe(false, 9, 0) }
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Ground Servo / Aux Probe") },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = "Bench-test bytes 9..18 of the 21B FH8620/66-series TX frame (zeros flight sticks). Keep propellers clear.",
          style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          (9..18).forEach { idx ->
            FilterChip(
              selected = byteIndex == idx,
              onClick = {
                byteIndex = idx
                if (active) onUpdateProbe(true, byteIndex, hexValue)
              },
              label = { Text("B$idx") },
            )
          }
        }
        Text(
          text = "Byte $byteIndex Value: 0x${hexValue.toString(16).uppercase().padStart(2, '0')} ($hexValue)",
          style = MaterialTheme.typography.labelMedium,
        )
        Slider(
          value = hexValue.toFloat(),
          onValueChange = { next ->
            hexValue = next.roundToInt().coerceIn(0, 255)
            if (active) onUpdateProbe(true, byteIndex, hexValue)
          },
          valueRange = 0f..255f,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AutopilotButton(
            text = if (active) "Sending..." else "Send Probe",
            onClick = {
              active = true
              onUpdateProbe(true, byteIndex, hexValue)
            },
            compact = true,
            tag = "servo_probe_send_button",
          )
          AutopilotButton(
            text = "Stop / Zero",
            onClick = {
              active = false
              onUpdateProbe(false, 9, 0)
            },
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            tag = "servo_probe_stop_button",
          )
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text("Close") }
    },
  )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsFlightControlsScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val sensitivity by viewModel.sensitivity.collectAsStateWithLifecycle()
  val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()
  val gamepadStatus by viewModel.gamepadStatus.collectAsStateWithLifecycle()
  val safetyEval by viewModel.deviceSafetyEvaluation.collectAsStateWithLifecycle()

  fun pushAdvanced(
    stickInputProfile: StickInputProfile = prefs.stickInputProfile,
    atcJoystickMode: JoystickMode = prefs.atcJoystickMode,
    atcSensitivity: Float = prefs.atcSensitivity,
    atcDeadzone: Float = prefs.atcDeadzone,
    atcMaxTravelDp: Float = prefs.atcMaxTravelDp,
    atcOpacity: Float = prefs.atcOpacity,
    atcInvertThrottle: Boolean = prefs.atcInvertThrottle,
    atcInvertPitch: Boolean = prefs.atcInvertPitch,
    atcInvertRoll: Boolean = prefs.atcInvertRoll,
    atcInvertYaw: Boolean = prefs.atcInvertYaw,
    atcSwapZones: Boolean = prefs.atcSwapZones,
    gravityPreset: GravityPreset = prefs.gravityPreset,
    gravityCurve: GravityResponseCurve = prefs.gravityCurve,
    gravitySensitivityPitch: Float = prefs.gravitySensitivityPitch,
    gravitySensitivityRoll: Float = prefs.gravitySensitivityRoll,
    gravityDeadzoneDeg: Float = prefs.gravityDeadzoneDeg,
    gravitySmoothingAlpha: Float = prefs.gravitySmoothingAlpha,
    gravitySlewRatePerSec: Float = prefs.gravitySlewRatePerSec,
  ) {
    viewModel.updateAtcAndGravityAdvancedSettings(
      stickInputProfile = stickInputProfile,
      atcJoystickMode = atcJoystickMode,
      atcSensitivity = atcSensitivity,
      atcDeadzone = atcDeadzone,
      atcMaxTravelDp = atcMaxTravelDp,
      atcOpacity = atcOpacity,
      atcInvertThrottle = atcInvertThrottle,
      atcInvertPitch = atcInvertPitch,
      atcInvertRoll = atcInvertRoll,
      atcInvertYaw = atcInvertYaw,
      atcSwapZones = atcSwapZones,
      gravityPreset = gravityPreset,
      gravityCurve = gravityCurve,
      gravitySensitivityPitch = gravitySensitivityPitch,
      gravitySensitivityRoll = gravitySensitivityRoll,
      gravityDeadzoneDeg = gravityDeadzoneDeg,
      gravitySmoothingAlpha = gravitySmoothingAlpha,
      gravitySlewRatePerSec = gravitySlewRatePerSec,
    )
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      SettingsTopBar(title = "Flight Controls & Trim", onBack = onNavigateBack, backTag = "settings_sub_back")
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(), elevated = true) {
          Text(
            text = "Touch & Gravity Control Profile",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(6.dp))
          Text(
            text = safetyEval.releaseWarning,
            style = MaterialTheme.typography.bodySmall,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(10.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            StickInputProfile.entries.forEach { profile ->
              FilterChip(
                selected = prefs.stickInputProfile == profile,
                onClick = { pushAdvanced(stickInputProfile = profile) },
                leadingIcon =
                  if (prefs.stickInputProfile == profile) {
                    { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                  } else null,
                label = { Text(profile.label) },
                modifier = Modifier.testTag("stick_profile_${profile.name.lowercase()}"),
              )
            }
          }
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "ATC Floating Zone Tuning",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(8.dp))
          Text(
            text = "ATC Joystick Behavior",
            style = MaterialTheme.typography.labelMedium,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(4.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            JoystickMode.entries.forEach { mode ->
              FilterChip(
                selected = prefs.atcJoystickMode == mode,
                onClick = { pushAdvanced(atcJoystickMode = mode) },
                label = { Text(mode.label) },
                modifier = Modifier.testTag("atc_joystick_mode_${mode.name.lowercase()}"),
              )
            }
          }
          Spacer(Modifier.height(8.dp))
          TuningSlider(
            label = "ATC Sensitivity",
            valueLabel = "${(prefs.atcSensitivity * 100).toInt()}%",
            value = prefs.atcSensitivity,
            range = 0.50f..1.40f,
            onValueChange = { pushAdvanced(atcSensitivity = it) },
          )
          TuningSlider(
            label = "ATC Deadzone",
            valueLabel = "${(prefs.atcDeadzone * 100).toInt()}%",
            value = prefs.atcDeadzone,
            range = 0.0f..0.20f,
            onValueChange = { pushAdvanced(atcDeadzone = it) },
          )
          TuningSlider(
            label = "Floating Travel Radius",
            valueLabel = "${prefs.atcMaxTravelDp.toInt()} dp",
            value = prefs.atcMaxTravelDp,
            range = 40f..88f,
            onValueChange = { pushAdvanced(atcMaxTravelDp = it) },
          )
          TuningSlider(
            label = "Joystick Opacity",
            valueLabel = "${(prefs.atcOpacity * 100).toInt()}%",
            value = prefs.atcOpacity,
            range = 0.35f..1.0f,
            onValueChange = { pushAdvanced(atcOpacity = it) },
          )
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Swap Left / Right Zones", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Switches Throttle/Yaw and Roll/Pitch halves", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.atcSwapZones,
              onCheckedChange = { pushAdvanced(atcSwapZones = it) },
              modifier = Modifier.testTag("atc_swap_zones_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text("Invert Throttle Axis", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Switch(
              checked = prefs.atcInvertThrottle,
              onCheckedChange = { pushAdvanced(atcInvertThrottle = it) },
              modifier = Modifier.testTag("atc_invert_throttle_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text("Invert Pitch Axis", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Switch(
              checked = prefs.atcInvertPitch,
              onCheckedChange = { pushAdvanced(atcInvertPitch = it) },
              modifier = Modifier.testTag("atc_invert_pitch_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text("Invert Roll Axis", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Switch(
              checked = prefs.atcInvertRoll,
              onCheckedChange = { pushAdvanced(atcInvertRoll = it) },
              modifier = Modifier.testTag("atc_invert_roll_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text("Invert Yaw Axis", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Switch(
              checked = prefs.atcInvertYaw,
              onCheckedChange = { pushAdvanced(atcInvertYaw = it) },
              modifier = Modifier.testTag("atc_invert_yaw_switch"),
            )
          }
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Gravity Advanced Tuning",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
              modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            AutopilotButton(
              text = "Reset Cal",
              onClick = { viewModel.gravityHandler.processor.resetAll() },
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "gravity_reset_cal_button",
            )
          }
          Spacer(Modifier.height(8.dp))
          Text(
            text = "Preset",
            style = MaterialTheme.typography.labelMedium,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(4.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            GravityPreset.entries.forEach { preset ->
              FilterChip(
                selected = prefs.gravityPreset == preset,
                onClick = {
                  pushAdvanced(
                    gravityPreset = preset,
                    gravitySensitivityPitch = preset.sensitivity,
                    gravitySensitivityRoll = preset.sensitivity,
                    gravityDeadzoneDeg = preset.deadzoneDeg,
                    gravitySmoothingAlpha = preset.smoothingAlpha,
                    gravitySlewRatePerSec = preset.slewRatePerSec,
                  )
                },
                label = { Text(preset.label) },
                modifier = Modifier.testTag("gravity_preset_${preset.name.lowercase()}"),
              )
            }
          }
          Spacer(Modifier.height(8.dp))
          Text(
            text = "Response Curve",
            style = MaterialTheme.typography.labelMedium,
            color = theme.colors.textSecondary,
          )
          Spacer(Modifier.height(4.dp))
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            GravityResponseCurve.entries.forEach { curve ->
              FilterChip(
                selected = prefs.gravityCurve == curve,
                onClick = { pushAdvanced(gravityCurve = curve) },
                label = { Text(curve.label) },
                modifier = Modifier.testTag("gravity_curve_${curve.name.lowercase()}"),
              )
            }
          }
          Spacer(Modifier.height(8.dp))
          TuningSlider(
            label = "Pitch Sensitivity",
            valueLabel = "${(prefs.gravitySensitivityPitch * 100).toInt()}%",
            value = prefs.gravitySensitivityPitch,
            range = 0.40f..1.45f,
            onValueChange = { pushAdvanced(gravitySensitivityPitch = it) },
          )
          TuningSlider(
            label = "Roll Sensitivity",
            valueLabel = "${(prefs.gravitySensitivityRoll * 100).toInt()}%",
            value = prefs.gravitySensitivityRoll,
            range = 0.40f..1.45f,
            onValueChange = { pushAdvanced(gravitySensitivityRoll = it) },
          )
          TuningSlider(
            label = "Tilt Deadzone",
            valueLabel = "${"%.1f".format(prefs.gravityDeadzoneDeg)}°",
            value = prefs.gravityDeadzoneDeg,
            range = 1.0f..10.0f,
            onValueChange = { pushAdvanced(gravityDeadzoneDeg = it) },
          )
          TuningSlider(
            label = "IMU Smoothing Alpha",
            valueLabel = "${"%.2f".format(prefs.gravitySmoothingAlpha)}",
            value = prefs.gravitySmoothingAlpha,
            range = 0.12f..0.85f,
            onValueChange = { pushAdvanced(gravitySmoothingAlpha = it) },
          )
          TuningSlider(
            label = "Slew Rate Limit",
            valueLabel = "${"%.1f".format(prefs.gravitySlewRatePerSec)} /s",
            value = prefs.gravitySlewRatePerSec,
            range = 1.0f..7.0f,
            onValueChange = { pushAdvanced(gravitySlewRatePerSec = it) },
          )
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Stick Response",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(10.dp))

          TuningSlider(
            label = "Stick Deadzone",
            valueLabel = "${(sensitivity.deadzone * 100).toInt()}%",
            value = sensitivity.deadzone,
            range = 0f..0.20f,
            onValueChange = {
              viewModel.updateSensitivity(it, sensitivity.expo, sensitivity.maxThrottleCap)
            },
          )
          TuningSlider(
            label = "Expo Curve",
            valueLabel = "${(sensitivity.expo * 100).toInt()}%",
            value = sensitivity.expo,
            range = 0f..0.80f,
            onValueChange = {
              viewModel.updateSensitivity(sensitivity.deadzone, it, sensitivity.maxThrottleCap)
            },
          )
          TuningSlider(
            label = "Max Throttle Authority",
            valueLabel = "${(sensitivity.maxThrottleCap * 100).toInt()}%",
            value = sensitivity.maxThrottleCap,
            range = 0.30f..1.0f,
            onValueChange = {
              viewModel.updateSensitivity(sensitivity.deadzone, sensitivity.expo, it)
            },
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
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              modifier = Modifier.weight(1f),
            ) {
              Icon(
                imageVector = Icons.Default.SportsEsports,
                contentDescription = null,
                tint = theme.colors.accent,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text = "Bluetooth & USB Gamepad",
                style = MaterialTheme.typography.titleMedium,
                color = theme.colors.textPrimary,
              )
            }
            StatusBadge(
              label = if (gamepadStatus.connected) "Connected" else "None Paired",
              tone = if (gamepadStatus.connected) StatusTone.NOMINAL else StatusTone.MUTED,
            )
          }
          if (gamepadStatus.controllerName != null) {
            Spacer(Modifier.height(4.dp))
            Text(
              text = "Active device: ${gamepadStatus.controllerName}",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.accent,
            )
          }
          Spacer(Modifier.height(10.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Enable Hardware Controller", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Overrides touch sticks & Vision servoing when moved", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.gamepadEnabled,
              onCheckedChange = { viewModel.updateGamepadSettings(it, prefs.gamepadThrottleHold) },
              modifier = Modifier.testTag("gamepad_enable_switch"),
            )
          }
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Incremental Throttle Hold", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Off: Spring-center altitude hold · On: Accumulate throttle", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.gamepadThrottleHold,
              onCheckedChange = { viewModel.updateGamepadSettings(prefs.gamepadEnabled, it) },
              modifier = Modifier.testTag("gamepad_throttle_hold_switch"),
            )
          }
          Spacer(Modifier.height(10.dp))
          Text(
            text = "Mode 2 Map · L-Stick: Throttle/Yaw · R-Stick: Roll/Pitch · A: Arm/Takeoff · B: Land · X: Flip · Y: Headless · L1/R1: Snap/Record · L2: Fast Fly · R2: Stop · L2+R2: E-STOP",
            style = MaterialTheme.typography.bodySmall,
            color = theme.colors.textSecondary,
          )
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Default.Keyboard,
              contentDescription = null,
              tint = theme.colors.accent,
              modifier = Modifier.size(20.dp),
            )
            Text(
              text = "External Keyboard & KY UFO Assists",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
            )
          }
          Spacer(Modifier.height(10.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("External Keyboard Flight", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("WASD: Thr/Yaw · Arrows: Roll/Pitch · Space: Takeoff/Land · E: E-STOP", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.keyboardEnabled,
              onCheckedChange = {
                viewModel.updateAssistAndInputSettings(
                  keyboardEnabled = it,
                  softDescentAssistEnabled = prefs.softDescentAssistEnabled,
                  gravityMaxAngleDeg = prefs.gravityMaxAngleDeg,
                  spinnerSpeedRatio = prefs.spinnerSpeedRatio,
                )
              },
              modifier = Modifier.testTag("keyboard_enable_switch"),
            )
          }
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("One-Touch Soft Descent Assist", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Tapers throttle gently during Controlled Land", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.softDescentAssistEnabled,
              onCheckedChange = {
                viewModel.updateAssistAndInputSettings(
                  keyboardEnabled = prefs.keyboardEnabled,
                  softDescentAssistEnabled = it,
                  gravityMaxAngleDeg = prefs.gravityMaxAngleDeg,
                  spinnerSpeedRatio = prefs.spinnerSpeedRatio,
                )
              },
              modifier = Modifier.testTag("soft_descent_switch"),
            )
          }
          Spacer(Modifier.height(10.dp))
          TuningSlider(
            label = "Gravity Max Tilt Angle",
            valueLabel = "${prefs.gravityMaxAngleDeg.toInt()}°",
            value = prefs.gravityMaxAngleDeg,
            range = 10f..45f,
            onValueChange = {
              viewModel.updateAssistAndInputSettings(
                keyboardEnabled = prefs.keyboardEnabled,
                softDescentAssistEnabled = prefs.softDescentAssistEnabled,
                gravityMaxAngleDeg = it,
                spinnerSpeedRatio = prefs.spinnerSpeedRatio,
              )
            },
          )
          TuningSlider(
            label = "Spinner Maneuver Rate",
            valueLabel = "${(prefs.spinnerSpeedRatio * 100).toInt()}%",
            value = prefs.spinnerSpeedRatio,
            range = 0.18f..0.75f,
            onValueChange = {
              viewModel.updateAssistAndInputSettings(
                keyboardEnabled = prefs.keyboardEnabled,
                softDescentAssistEnabled = prefs.softDescentAssistEnabled,
                gravityMaxAngleDeg = prefs.gravityMaxAngleDeg,
                spinnerSpeedRatio = it,
              )
            },
          )
          Spacer(Modifier.height(6.dp))
          Text(
            text = "Built-in Timed Macros (Launch via HUD Mode Sheet): " +
              viewModel.builtInMacros.joinToString(" · ") { it.title },
            style = MaterialTheme.typography.bodySmall,
            color = theme.colors.textSecondary,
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
            Text(
              text = "Attitude Trim",
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
              modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            AutopilotButton(
              text = "Reset Trim",
              onClick = { viewModel.updateTrim(0f, 0f) },
              tone = AutopilotButtonTone.SECONDARY,
              compact = true,
              tag = "reset_trim_button",
            )
          }
          Spacer(Modifier.height(10.dp))
          TuningSlider(
            label = "Roll Trim",
            valueLabel = "${"%.2f".format(sensitivity.trimRoll)}",
            value = sensitivity.trimRoll,
            range = -0.25f..0.25f,
            onValueChange = { viewModel.updateTrim(it, sensitivity.trimPitch) },
          )
          TuningSlider(
            label = "Pitch Trim",
            valueLabel = "${"%.2f".format(sensitivity.trimPitch)}",
            value = sensitivity.trimPitch,
            range = -0.25f..0.25f,
            onValueChange = { viewModel.updateTrim(sensitivity.trimRoll, it) },
          )
        }
      }
    }
  }
}

private fun formatVideoModeLabel(mode: VideoTransportType): String =
  when (mode) {
    VideoTransportType.RAW_UDP_JPEG -> "UDP JPEG"
    VideoTransportType.RTP_JPEG -> "RTP JPEG"
    VideoTransportType.RAW_UDP_H264 -> "UDP H.264"
    VideoTransportType.RAW_UDP_H265 -> "UDP H.265"
    VideoTransportType.RTSP_H264 -> "RTSP H.264"
    VideoTransportType.RTSP_H265 -> "RTSP H.265"
    VideoTransportType.RTSP_MJPEG -> "RTSP MJPEG"
    VideoTransportType.LEWEI_TCP_H264 -> "Lewei H.264"
    VideoTransportType.SYNTHETIC_TEST_PATTERN -> "Harness"
    VideoTransportType.NONE -> "None"
  }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsAppearanceScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val themeState by viewModel.themeState.collectAsStateWithLifecycle()
  val prefs by viewModel.userPrefs.collectAsStateWithLifecycle()

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      SettingsTopBar(title = "Appearance & Theme", onBack = onNavigateBack, backTag = "settings_sub_back")
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(), elevated = true) {
          Text(
            text = "Appearance Mode",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(10.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeAppearanceMode.entries.forEach { mode ->
              FilterChip(
                selected = themeState.appearanceMode == mode,
                onClick = { viewModel.setAppearanceMode(mode) },
                label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) },
                leadingIcon =
                  if (themeState.appearanceMode == mode) {
                    { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                  } else null,
                modifier = Modifier.testTag("appearance_chip_${mode.name.lowercase()}"),
              )
            }
          }
          Spacer(Modifier.height(12.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Reduce HUD Blur",
                style = MaterialTheme.typography.bodyMedium,
                color = theme.colors.textPrimary,
              )
              Text(
                text = "Minimizes GPU compositing during extended flights",
                style = MaterialTheme.typography.bodySmall,
                color = theme.colors.textSecondary,
              )
            }
            Switch(
              checked = themeState.contextualEffects.thermalDegradeBlur,
              onCheckedChange = { viewModel.setThermalDegradeBlur(it) },
              modifier = Modifier.testTag("thermal_degrade_switch"),
            )
          }
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "OLED Display & Compact Sizing",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(8.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("True Black #000000 OLED Canvas", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Turns off OLED pixels on dark canvases to save battery & cut glare", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.oledPureBlack,
              onCheckedChange = { viewModel.setOledAndDensityOptions(pureBlack = it) },
              modifier = Modifier.testTag("oled_pure_black_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("OLED Burn-In Micro-Shift", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Subtly orbits HUD overlays by ±1 px every 45s in dark mode", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.oledBurnInShift,
              onCheckedChange = { viewModel.setOledAndDensityOptions(burnInShift = it) },
              modifier = Modifier.testTag("oled_burn_in_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Dim OLED Chrome & Borders", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Reduces hairline border intensity for night/FPV visibility", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.oledDimChrome,
              onCheckedChange = { viewModel.setOledAndDensityOptions(dimChrome = it) },
              modifier = Modifier.testTag("oled_dim_chrome_switch"),
            )
          }
          Spacer(Modifier.height(6.dp))
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text("Compact Control Sizing", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
              Text("Tighter buttons, cards & stick pads while keeping 48dp touch targets", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            }
            Switch(
              checked = prefs.uiCompactDensity,
              onCheckedChange = { viewModel.setOledAndDensityOptions(compactDensity = it) },
              modifier = Modifier.testTag("compact_density_switch"),
            )
          }
        }
      }

      item {
        AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
          Text(
            text = "Theme Presets",
            style = MaterialTheme.typography.titleMedium,
            color = theme.colors.textPrimary,
          )
          Spacer(Modifier.height(10.dp))
          Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            themeState.availableThemes.forEach { preset ->
              val selected = themeState.activeThemeId == preset.id
              Surface(
                modifier =
                  Modifier.fillMaxWidth()
                    .testTag("theme_preset_${preset.id}")
                    .clickable { viewModel.selectTheme(preset.id) },
                shape = RoundedCornerShape(12.dp),
                color = if (selected) theme.colors.surfaceElevated else theme.colors.canvas,
                border =
                  BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) theme.colors.accent else theme.colors.borderSubtle,
                  ),
              ) {
                Row(
                  modifier = Modifier.padding(14.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                  Text(
                    text = preset.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = theme.colors.textPrimary,
                  )
                  if (selected) {
                    Icon(
                      Icons.Default.Check,
                      contentDescription = "Active theme",
                      tint = theme.colors.accent,
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsLogsScreen(
  viewModel: AutopilotViewModel,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val sessions by viewModel.flightSessions.collectAsStateWithLifecycle()
  val timeFmt = remember { SimpleDateFormat("MMM d · HH:mm", Locale.US) }

  val exportLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
      if (uri != null) {
        viewModel.exportTelemetryToUri(uri) { ok ->
          Toast.makeText(
            context,
            if (ok) "Flight history exported" else "Export failed",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = theme.colors.canvas,
    topBar = {
      SettingsTopBar(title = "Flight History", onBack = onNavigateBack, backTag = "settings_sub_back")
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      item {
        Row(
          modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          AutopilotButton(
            text = "Export JSON",
            onClick = { exportLauncher.launch("autopilot-flight-history.json") },
            icon = Icons.Default.Download,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            modifier = Modifier.weight(1f),
            tag = "export_logs_button",
          )
          AutopilotButton(
            text = "Clear",
            onClick = { viewModel.clearHistory() },
            icon = Icons.Default.DeleteOutline,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            tag = "clear_logs_button",
          )
        }
      }

      if (sessions.isEmpty()) {
        item {
          AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
            Text(
              text = "No flight sessions recorded yet.",
              style = MaterialTheme.typography.bodyMedium,
              color = theme.colors.textSecondary,
            )
          }
        }
      } else {
        items(sessions, key = { it.id }) { session ->
          AutopilotCard(modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
            Text(
              text = session.protocolName,
              style = MaterialTheme.typography.titleMedium,
              color = theme.colors.textPrimary,
            )
            Spacer(Modifier.height(2.dp))
            Text(
              text = "${timeFmt.format(Date(session.startedAtMs))} · ${session.terminationReason}",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTopBar(
  title: String,
  onBack: () -> Unit,
  backTag: String,
) {
  val theme = LocalResolvedTheme.current
  TopAppBar(
    title = { Text(title) },
    navigationIcon = {
      IconButton(
        onClick = onBack,
        modifier = Modifier.size(48.dp).testTag(backTag),
      ) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
      }
    },
    colors =
      TopAppBarDefaults.topAppBarColors(
        containerColor = theme.colors.surface,
        titleContentColor = theme.colors.textPrimary,
        navigationIconContentColor = theme.colors.textPrimary,
      ),
  )
}

@Composable
private fun SettingsNavRow(
  icon: ImageVector,
  title: String,
  subtitle: String,
  onClick: () -> Unit,
  tag: String,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  Surface(
    modifier = modifier.testTag(tag).clickable(onClick = onClick),
    shape = RoundedCornerShape(theme.components.cardRadius),
    color = theme.colors.surface,
    border = BorderStroke(1.dp, theme.colors.borderSubtle),
  ) {
    Row(
      modifier = Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = theme.colors.accent,
        modifier = Modifier.size(20.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium,
          color = theme.colors.textPrimary,
        )
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
        )
      }
      Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = theme.colors.textSecondary,
      )
    }
  }
}

@Composable
private fun TuningSlider(
  label: String,
  valueLabel: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  onValueChange: (Float) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(label, style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
      Text(valueLabel, style = MaterialTheme.typography.labelMedium, color = theme.colors.textPrimary)
    }
    Slider(value = value, onValueChange = onValueChange, valueRange = range)
  }
}
