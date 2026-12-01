package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.LinkedCamera
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.video.CameraAnchorPose3D
import com.autopilot.video.CameraFeedKind
import com.autopilot.video.CameraSourceProfile
import com.autopilot.video.CameraSourceProfilesCodec
import com.autopilot.video.DiscoveredLanCamera
import com.autopilot.video.MultiCamLayoutMode
import com.autopilot.video.PhoneCameraDescriptor
import com.autopilot.video.RemoteCameraProtocolHint
import com.autopilot.video.VideoStreamState
import com.autopilot.vision.Reconstruction3DSnapshot
import com.autopilot.vision.RemoteTargetHandoffState
import com.autopilot.vision.VisionFrameResult
import com.autopilot.vision.WifiDronePoseEstimate
import com.autopilot.vision.WifiLocalizationSource
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun DualCameraPipCard(
  streamState: VideoStreamState,
  titleLabel: String,
  onSwap: () -> Unit,
  modifier: Modifier = Modifier,
  compact: Boolean = false,
  secondaryVisionResult: VisionFrameResult? = null,
) {
  val theme = LocalResolvedTheme.current
  val w = if (compact) 118.dp else 148.dp
  val h = if (compact) 76.dp else 94.dp
  Surface(
    modifier =
      modifier
        .width(w)
        .height(h)
        .testTag("dual_camera_pip_card")
        .clickable(onClick = onSwap),
    shape = RoundedCornerShape(10.dp),
    color = Color.Black.copy(alpha = 0.82f),
    border = BorderStroke(1.dp, theme.colors.accent.copy(alpha = 0.72f)),
  ) {
    Box(modifier = Modifier.fillMaxSize()) {
      when (streamState) {
        is VideoStreamState.ActiveFrame -> {
          Image(
            bitmap = streamState.bitmap.asImageBitmap(),
            contentDescription = "Secondary camera preview ($titleLabel)",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
          )
          val secTargets = secondaryVisionResult?.trackedTargets.orEmpty()
          if (secTargets.isNotEmpty()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
              secTargets.take(6).forEach { target ->
                val b = target.boxNormalized
                val left = (b.left * size.width).coerceIn(0f, size.width)
                val top = (b.top * size.height).coerceIn(0f, size.height)
                val right = (b.right * size.width).coerceIn(left, size.width)
                val bottom = (b.bottom * size.height).coerceIn(top, size.height)
                drawRect(
                  color = Color(0xFF00E676),
                  topLeft = Offset(left, top),
                  size = Size(right - left, bottom - top),
                  style = Stroke(width = 2f),
                )
              }
            }
          }
        }
        is VideoStreamState.WaitingForKeyframe -> {
          Text(
            text = "Connecting...",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.72f),
            modifier = Modifier.align(Alignment.Center),
          )
        }
        is VideoStreamState.Error -> {
          Text(
            text = "Feed Offline",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.statusWarning,
            modifier = Modifier.align(Alignment.Center),
          )
        }
        VideoStreamState.Idle -> {
          Text(
            text = "Idle",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.55f),
            modifier = Modifier.align(Alignment.Center),
          )
        }
      }

      Row(
        modifier =
          Modifier.align(Alignment.TopStart)
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.54f))
            .padding(horizontal = 5.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = titleLabel,
          style = MaterialTheme.typography.labelSmall,
          color = Color.White,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Icon(
          imageVector = Icons.Default.SwapHoriz,
          contentDescription = "Swap primary and PiP feeds",
          tint = theme.colors.accent,
          modifier = Modifier.size(14.dp).testTag("pip_swap_icon"),
        )
      }
    }
  }
}

@Composable
fun Spatial3DRadarOverlay(
  wifiPose: WifiDronePoseEstimate,
  reconstruction: Reconstruction3DSnapshot,
  handoffState: RemoteTargetHandoffState,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val warning = reconstruction.clearance.hasWarning
  var isOrbit3DMode by remember { mutableStateOf(false) }
  var orbitYawDeg by remember { mutableFloatStateOf(-28f) }
  var orbitPitchDeg by remember { mutableFloatStateOf(36f) }

  val borderColor =
    if (warning) theme.colors.statusWarning.copy(alpha = 0.85f)
    else Color.White.copy(alpha = 0.22f)

  Surface(
    modifier =
      modifier
        .width(if (isOrbit3DMode) 144.dp else 128.dp)
        .testTag("spatial_3d_radar"),
    shape = RoundedCornerShape(12.dp),
    color = Color.Black.copy(alpha = 0.72f),
    border = BorderStroke(0.85.dp, borderColor),
  ) {
    Column(
      modifier = Modifier.padding(6.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          shape = RoundedCornerShape(6.dp),
          color =
            if (isOrbit3DMode) theme.colors.accent.copy(alpha = 0.22f)
            else Color.White.copy(alpha = 0.10f),
          modifier =
            Modifier.clickable { isOrbit3DMode = !isOrbit3DMode }
              .testTag("spatial_radar_view_toggle"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
          ) {
            Icon(
              imageVector = if (isOrbit3DMode) Icons.Default.Explore else Icons.Default.Radar,
              contentDescription = "Toggle 2D Radar and 3D Orbit",
              tint = if (isOrbit3DMode) theme.colors.accent else Color.White.copy(alpha = 0.78f),
              modifier = Modifier.size(11.dp),
            )
            Text(
              text = if (isOrbit3DMode) "3D" else "2D",
              style = MaterialTheme.typography.labelSmall,
              color = if (isOrbit3DMode) theme.colors.accent else Color.White.copy(alpha = 0.85f),
            )
          }
        }
        Text(
          text = "Setup",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.accent,
          modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 3.dp, vertical = 1.dp),
        )
      }

      Canvas(
        modifier =
          Modifier.size(if (isOrbit3DMode) 118.dp else 102.dp)
            .pointerInput(isOrbit3DMode) {
              if (!isOrbit3DMode) return@pointerInput
              detectDragGestures { change, dragAmount ->
                change.consume()
                orbitYawDeg = (orbitYawDeg + dragAmount.x * 0.55f) % 360f
                orbitPitchDeg = (orbitPitchDeg + dragAmount.y * 0.45f).coerceIn(10f, 82f)
              }
            }
            .clickable(onClick = onClick),
      ) {
        val radius = size.minDimension * 0.46f
        val center = Offset(size.width * 0.5f, size.height * 0.56f)
        val rangeMeters = 9.5f
        val scale = radius / rangeMeters

        fun projectPoint(wx: Float, wy: Float, wz: Float): Offset {
          val relX = wx - wifiPose.phoneObserverPos.x
          val relY = wy - wifiPose.phoneObserverPos.y
          val relZ = wz - reconstruction.groundElevationM
          if (!isOrbit3DMode) {
            return Offset(center.x + relX * scale, center.y - relY * scale)
          }
          val yr = orbitYawDeg * PI.toFloat() / 180f
          val pr = orbitPitchDeg * PI.toFloat() / 180f
          val rx = relX * cos(yr) - relY * sin(yr)
          val ry = relX * sin(yr) + relY * cos(yr)
          val screenX = center.x + rx * scale * 0.92f
          val screenY = center.y - (ry * sin(pr) + relZ * cos(pr)) * scale * 0.92f
          return Offset(screenX, screenY)
        }

        if (!isOrbit3DMode) {
          drawCircle(color = Color.White.copy(alpha = 0.14f), radius = radius * 0.35f, center = center, style = Stroke(width = 1f))
          drawCircle(color = Color.White.copy(alpha = 0.18f), radius = radius * 0.70f, center = center, style = Stroke(width = 1f))
          drawCircle(color = Color.White.copy(alpha = 0.24f), radius = radius, center = center, style = Stroke(width = 1f))
        } else {
          // 3D ground reference wireframe grid (-6m..+6m)
          for (g in -6..6 step 3) {
            val a1 = projectPoint(wifiPose.phoneObserverPos.x + g, wifiPose.phoneObserverPos.y - 6f, reconstruction.groundElevationM)
            val b1 = projectPoint(wifiPose.phoneObserverPos.x + g, wifiPose.phoneObserverPos.y + 6f, reconstruction.groundElevationM)
            drawLine(Color.White.copy(alpha = 0.14f), a1, b1, strokeWidth = 1f)
            val a2 = projectPoint(wifiPose.phoneObserverPos.x - 6f, wifiPose.phoneObserverPos.y + g, reconstruction.groundElevationM)
            val b2 = projectPoint(wifiPose.phoneObserverPos.x + 6f, wifiPose.phoneObserverPos.y + g, reconstruction.groundElevationM)
            drawLine(Color.White.copy(alpha = 0.14f), a2, b2, strokeWidth = 1f)
          }
        }

        // Reconstructed 3D voxels
        val droneZ = wifiPose.position.z
        reconstruction.voxels.forEach { v ->
          val p = projectPoint(v.x, v.y, v.z)
          if (p.x in 2f..(size.width - 2f) && p.y in 2f..(size.height - 2f)) {
            val dz = kotlin.math.abs(v.z - droneZ)
            val voxColor =
              when {
                dz < 0.75f -> Color(0xFFFF6E40).copy(alpha = (0.48f + v.confidence * 0.4f).coerceAtMost(0.92f))
                v.z > droneZ + 0.75f -> Color(0xFFFFD54F).copy(alpha = 0.48f)
                else -> Color(0xFF40C4FF).copy(alpha = 0.40f)
              }
            if (isOrbit3DMode && v.z > reconstruction.groundElevationM + 0.35f) {
              val gnd = projectPoint(v.x, v.y, reconstruction.groundElevationM)
              drawLine(voxColor.copy(alpha = 0.22f), gnd, p, strokeWidth = 0.8f)
            }
            drawCircle(color = voxColor, radius = if (isOrbit3DMode) 2.3f else 2.0f, center = p)
          }
        }

        // Anchored remote IP cameras
        reconstruction.cameraAnchors.forEach { anchor ->
          val ap = projectPoint(anchor.position.x, anchor.position.y, anchor.position.z)
          val diamond =
            Path().apply {
              moveTo(ap.x, ap.y - 4f)
              lineTo(ap.x + 4f, ap.y)
              lineTo(ap.x, ap.y + 4f)
              lineTo(ap.x - 4f, ap.y)
              close()
            }
          drawPath(diamond, color = Color(0xFFE040FB))
        }

        // Phone Observer
        val phonePt = projectPoint(wifiPose.phoneObserverPos.x, wifiPose.phoneObserverPos.y, wifiPose.phoneObserverPos.z)
        drawCircle(color = Color(0xFF448AFF), radius = 4f, center = phonePt)

        // Wi-Fi Localized Drone Pose + altitude stalk in 3D + confidence circle
        val dronePt = projectPoint(wifiPose.position.x, wifiPose.position.y, wifiPose.position.z)
        val confRadiusPx = (wifiPose.horizontalConfidenceRadiusM * scale).coerceIn(5f, radius * 0.65f)
        if (!isOrbit3DMode) {
          drawCircle(color = theme.colors.accent.copy(alpha = 0.16f), radius = confRadiusPx, center = dronePt)
          drawCircle(color = theme.colors.accent.copy(alpha = 0.45f), radius = confRadiusPx, center = dronePt, style = Stroke(width = 1f))
          val hRad = wifiPose.headingDeg * PI.toFloat() / 180f
          val tip = Offset(dronePt.x + sin(hRad) * 8f, dronePt.y - cos(hRad) * 8f)
          val leftWing = Offset(dronePt.x + sin(hRad - 2.3f) * 6f, dronePt.y - cos(hRad - 2.3f) * 6f)
          val rightWing = Offset(dronePt.x + sin(hRad + 2.3f) * 6f, dronePt.y - cos(hRad + 2.3f) * 6f)
          drawPath(
            Path().apply {
              moveTo(tip.x, tip.y); lineTo(leftWing.x, leftWing.y); lineTo(rightWing.x, rightWing.y); close()
            },
            color = theme.colors.accent,
          )
        } else {
          val droneGround = projectPoint(wifiPose.position.x, wifiPose.position.y, reconstruction.groundElevationM)
          drawLine(theme.colors.accent.copy(alpha = 0.65f), droneGround, dronePt, strokeWidth = 1.4f)
          drawCircle(color = theme.colors.accent, radius = 5f, center = dronePt)
        }

        // Locked 3D Handoff Target Beacon
        val sig = handoffState.signature
        if (handoffState.isActive && sig != null) {
          val tPt = projectPoint(sig.worldPosition3D.x, sig.worldPosition3D.y, sig.worldPosition3D.z)
          drawLine(Color(0xFF00E676).copy(alpha = 0.72f), dronePt, tPt, strokeWidth = 1.6f)
          drawCircle(color = Color(0xFF00E676), radius = 4.6f, center = tPt)
        } else {
          reconstruction.targetGeos.take(4).forEach { geo ->
            val tPt = projectPoint(geo.worldPosition.x, geo.worldPosition.y, geo.worldPosition.z)
            drawCircle(color = Color(0xFF00E676), radius = 3.2f, center = tPt)
          }
        }
      }

      val rangeStr = wifiPose.estimatedRangeFromPhoneM?.let { "~${"%.1f".format(it)}m" } ?: "--"
      val bottomLabel =
        if (warning && reconstruction.clearance.minClearanceM.isFinite()) {
          "OBS ${"%.1f".format(reconstruction.clearance.minClearanceM)}m · ${reconstruction.activeVoxelCount}v"
        } else {
          val srcTag =
            when (wifiPose.source) {
              WifiLocalizationSource.WIFI_RTT_80211MC -> "RTT"
              WifiLocalizationSource.WIFI_RSSI_TRILATERATION -> "WiFi"
              WifiLocalizationSource.TELEMETRY_DEAD_RECKONING -> "DR"
              WifiLocalizationSource.UNAVAILABLE -> "Off"
            }
          val visBadge = if (wifiPose.visualTriangulationFixActive) "+V" else ""
          "$srcTag$visBadge $rangeStr · ${reconstruction.activeVoxelCount}v"
        }
      Text(
        text = bottomLabel,
        style = MaterialTheme.typography.labelSmall,
        color = if (warning) theme.colors.statusWarning else Color.White.copy(alpha = 0.85f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CameraSourceManagerSheet(
  activeProfile: CameraSourceProfile,
  layoutMode: MultiCamLayoutMode,
  blendAlpha: Float,
  savedRemoteProfiles: List<CameraSourceProfile>,
  detectedPhoneCameras: List<PhoneCameraDescriptor>,
  wifiGeoEnabled: Boolean,
  reconstruction3DEnabled: Boolean,
  radarVisible: Boolean,
  wifiPose: WifiDronePoseEstimate,
  reconstruction: Reconstruction3DSnapshot,
  onSelectProfile: (CameraSourceProfile) -> Unit,
  onSelectLayoutMode: (MultiCamLayoutMode) -> Unit,
  onBlendAlphaChange: (Float) -> Unit,
  onSaveRemoteProfile: (CameraSourceProfile) -> Unit,
  onDeleteRemoteProfile: (String) -> Unit,
  onToggleWifiGeo: (Boolean) -> Unit,
  onToggleReconstruction3D: (Boolean) -> Unit,
  onToggleRadarVisible: (Boolean) -> Unit,
  onResetOrigin: () -> Unit,
  onRefreshPhoneCameras: () -> Unit,
  onDismiss: () -> Unit,
  discoveredLanCameras: List<DiscoveredLanCamera> = emptyList(),
  isScanningLanCameras: Boolean = false,
  onStartLanDiscovery: () -> Unit = {},
  onAddDiscoveredLanCamera: (DiscoveredLanCamera) -> Unit = {},
  auxRemoteProfile: CameraSourceProfile? = null,
  onSelectAuxRemoteProfile: (CameraSourceProfile?) -> Unit = {},
  dualFeedConcurrentCvEnabled: Boolean = false,
  onToggleDualFeedConcurrentCv: (Boolean) -> Unit = {},
  onCalibrateWifiAtMeters: (Float) -> Boolean = { false },
  onSetWifiPathLossEnvironment: (Boolean) -> Unit = {},
) {
  val theme = LocalResolvedTheme.current
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var showAddRemote by remember { mutableStateOf(false) }

  var draftName by remember { mutableStateOf("Perimeter IP Cam") }
  var draftUrl by remember { mutableStateOf("rtsp://192.168.1.50:554/stream1") }
  var draftProto by remember { mutableStateOf(RemoteCameraProtocolHint.AUTO) }
  var draftBssidHint by remember { mutableStateOf("") }
  var draftRightM by remember { mutableFloatStateOf(0f) }
  var draftFwdM by remember { mutableFloatStateOf(2.5f) }
  var draftUpM by remember { mutableFloatStateOf(2.0f) }
  var draftYawDeg by remember { mutableFloatStateOf(0f) }
  var draftFovDeg by remember { mutableFloatStateOf(72f) }
  var calNotice by remember { mutableStateOf<String?>(null) }

  val allBuiltIn =
    remember {
      listOf(CameraSourceProfilesCodec.defaultDroneProfile()) +
        CameraSourceProfilesCodec.builtInPhoneProfiles()
    }

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = theme.colors.surface,
    contentColor = theme.colors.textPrimary,
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .verticalScroll(rememberScrollState())
          .padding(horizontal = 18.dp)
          .padding(bottom = 24.dp)
          .testTag("camera_source_sheet"),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text("Multi-Camera & Spatial Setup", style = MaterialTheme.typography.titleMedium, color = theme.colors.textPrimary)
          Text(
            text = "Switch CV video feeds, scan LAN cameras & calibrate Wi-Fi 3D pose",
            style = MaterialTheme.typography.bodySmall,
            color = theme.colors.textSecondary,
          )
        }
        IconButton(
          onClick = onRefreshPhoneCameras,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("refresh_phone_cams_button"),
        ) {
          Icon(Icons.Default.Refresh, contentDescription = "Refresh device cameras")
        }
        IconButton(
          onClick = onDismiss,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("close_camera_sheet_button"),
        ) {
          Icon(Icons.Default.Close, contentDescription = "Close camera manager")
        }
      }

      Text("Active Video Source", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)

      allBuiltIn.forEach { profile ->
        val selected = activeProfile.id == profile.id
        val sub =
          when (profile.kind) {
            CameraFeedKind.DRONE_ONBOARD -> "Primary aircraft link · FOV ${profile.fovHorizontalDeg.toInt()}°"
            CameraFeedKind.PHONE_REAR -> {
              val desc = detectedPhoneCameras.firstOrNull { !it.isFront }
              desc?.let { "${it.label} · FOV ${it.horizontalFovDeg.toInt()}°" } ?: "Device rear camera (Scout)"
            }
            CameraFeedKind.PHONE_FRONT -> {
              val desc = detectedPhoneCameras.firstOrNull { it.isFront }
              desc?.let { "${it.label} · FOV ${it.horizontalFovDeg.toInt()}°" } ?: "Device front camera (Scout)"
            }
            CameraFeedKind.REMOTE_IP_WIFI -> profile.remoteUrl
          }
        CameraProfileRow(
          profile = profile,
          subtitle = sub,
          selected = selected,
          icon =
            when (profile.kind) {
              CameraFeedKind.DRONE_ONBOARD -> Icons.Default.Videocam
              CameraFeedKind.PHONE_REAR,
              CameraFeedKind.PHONE_FRONT -> Icons.Default.PhoneAndroid
              CameraFeedKind.REMOTE_IP_WIFI -> Icons.Default.LinkedCamera
            },
          onClick = { onSelectProfile(profile) },
          onDelete = null,
        )
      }

      savedRemoteProfiles.forEach { profile ->
        val selected = activeProfile.id == profile.id
        CameraProfileRow(
          profile = profile,
          subtitle = "${profile.remoteUrl} · (${profile.anchorPose.offsetRightM.toInt()},${profile.anchorPose.offsetForwardM.toInt()},${profile.anchorPose.offsetUpM.toInt()}m)",
          selected = selected,
          icon = Icons.Default.LinkedCamera,
          onClick = { onSelectProfile(profile) },
          onDelete = { onDeleteRemoteProfile(profile.id) },
        )
      }

      if (savedRemoteProfiles.isNotEmpty()) {
        Text("Simultaneous Aux Triangulation Camera", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          FilterChip(
            selected = auxRemoteProfile == null,
            onClick = { onSelectAuxRemoteProfile(null) },
            label = { Text("None", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("aux_remote_none_chip"),
          )
          savedRemoteProfiles.filter { it.id != activeProfile.id }.forEach { remote ->
            FilterChip(
              selected = auxRemoteProfile?.id == remote.id,
              onClick = { onSelectAuxRemoteProfile(remote) },
              label = { Text(remote.displayName, style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("aux_remote_${remote.id}"),
            )
          }
        }
      }

      if (activeProfile.isScoutCamera || auxRemoteProfile != null) {
        HorizontalDivider(color = theme.colors.borderSubtle)
        Text("Dual-Feed Layout & Concurrent CV", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          MultiCamLayoutMode.entries.forEach { mode ->
            FilterChip(
              selected = layoutMode == mode,
              onClick = { onSelectLayoutMode(mode) },
              label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("layout_mode_${mode.name.lowercase()}"),
            )
          }
        }
        if (layoutMode == MultiCamLayoutMode.BLENDED_OVERLAY) {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Overlay Blend Alpha", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
            Text("${(blendAlpha * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = theme.colors.textPrimary)
          }
          Slider(value = blendAlpha, onValueChange = onBlendAlphaChange, valueRange = 0.15f..0.85f)
        }
        CompactSwitchRow(
          icon = Icons.Default.Videocam,
          title = "Always-On Dual-Feed CV & Stereo Triangulation",
          subtitle = "Run CV on both Primary + PiP feeds simultaneously outside handoff",
          checked = dualFeedConcurrentCvEnabled,
          testTag = "sheet_dual_feed_cv_switch",
          onCheckedChange = onToggleDualFeedConcurrentCv,
        )
      }

      HorizontalDivider(color = theme.colors.borderSubtle)
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("Offline LAN Discovery & Remote URLs", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
        TextButton(
          onClick = { showAddRemote = !showAddRemote },
          modifier = Modifier.testTag("toggle_add_remote_cam_button"),
        ) {
          Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(Modifier.width(4.dp))
          Text(if (showAddRemote) "Hide Form" else "Add Manual")
        }
      }

      OutlinedButton(
        onClick = onStartLanDiscovery,
        modifier = Modifier.fillMaxWidth().testTag("scan_lan_cameras_button"),
      ) {
        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
          if (isScanningLanCameras) "Scanning LAN (mDNS / ONVIF / SSDP)..."
          else "Scan Local Wi-Fi for IP Cameras",
        )
      }

      discoveredLanCameras.forEach { cam ->
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = theme.colors.canvas,
          border = BorderStroke(1.dp, theme.colors.accent.copy(alpha = 0.45f)),
          modifier =
            Modifier.fillMaxWidth()
              .clickable { onAddDiscoveredLanCamera(cam) }
              .testTag("discovered_cam_${cam.id}"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(cam.displayName, style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
              Text("${cam.streamUrl} · ${cam.discoveryMethod}", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
            }
            Text("Add & Use", style = MaterialTheme.typography.labelSmall, color = theme.colors.accent)
          }
        }
      }

      if (showAddRemote) {
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = theme.colors.canvas,
          border = BorderStroke(1.dp, theme.colors.borderSubtle),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedTextField(
              value = draftName,
              onValueChange = { draftName = it },
              label = { Text("Camera Name") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("remote_cam_name_input"),
            )
            OutlinedTextField(
              value = draftUrl,
              onValueChange = { draftUrl = it },
              label = { Text("Stream URL (rtsp://user:pass@..., http://, udp://)") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("remote_cam_url_input"),
            )
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(6.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              RemoteCameraProtocolHint.entries.forEach { hint ->
                FilterChip(
                  selected = draftProto == hint,
                  onClick = { draftProto = hint },
                  label = { Text(hint.label, style = MaterialTheme.typography.labelSmall) },
                )
              }
            }
            OutlinedTextField(
              value = draftBssidHint,
              onValueChange = { draftBssidHint = it },
              label = { Text("Optional Wi-Fi SSID/BSSID Anchor Hint") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth(),
            )
            CompactSlider("3D Offset Right", "${"%.1f".format(draftRightM)} m", draftRightM, -15f..15f) { draftRightM = it }
            CompactSlider("3D Offset Forward", "${"%.1f".format(draftFwdM)} m", draftFwdM, -15f..15f) { draftFwdM = it }
            CompactSlider("3D Height Up", "${"%.1f".format(draftUpM)} m", draftUpM, 0f..10f) { draftUpM = it }
            CompactSlider("Camera Heading Yaw", "${draftYawDeg.toInt()}°", draftYawDeg, -180f..180f) { draftYawDeg = it }
            CompactSlider("Horizontal FOV", "${draftFovDeg.toInt()}°", draftFovDeg, 40f..130f) { draftFovDeg = it }

            AutopilotButton(
              text = "Save & Activate Remote Camera",
              onClick = {
                val url = draftUrl.trim()
                if (url.isNotEmpty()) {
                  val created =
                    CameraSourceProfile(
                      id = "remote_${UUID.randomUUID().toString().take(8)}",
                      displayName = draftName.trim().ifBlank { "Remote IP Cam" },
                      kind = CameraFeedKind.REMOTE_IP_WIFI,
                      remoteUrl = url,
                      protocolHint = draftProto,
                      fovHorizontalDeg = draftFovDeg,
                      bssidOrSsidHint = draftBssidHint.trim(),
                      anchorPose =
                        CameraAnchorPose3D(
                          offsetRightM = draftRightM,
                          offsetForwardM = draftFwdM,
                          offsetUpM = draftUpM,
                          yawOffsetDeg = draftYawDeg,
                          pitchDeg = -8f,
                        ),
                    )
                  onSaveRemoteProfile(created)
                  showAddRemote = false
                }
              },
              tone = AutopilotButtonTone.PRIMARY,
              compact = true,
              modifier = Modifier.fillMaxWidth(),
              tag = "save_remote_camera_button",
            )
          }
        }
      }

      HorizontalDivider(color = theme.colors.borderSubtle)
      Text("Offline Wi-Fi Geolocation & 3D Map", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)

      CompactSwitchRow(
        icon = Icons.Default.Wifi,
        title = "Offline Wi-Fi + RTT Geolocation",
        subtitle = wifiPose.statusMessage,
        checked = wifiGeoEnabled,
        testTag = "sheet_wifi_geo_switch",
        onCheckedChange = onToggleWifiGeo,
      )

      if (wifiGeoEnabled) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(Icons.Default.Tune, contentDescription = null, tint = theme.colors.accent, modifier = Modifier.size(16.dp))
          Text(
            text = "RF Cal ${"%.1f".format(wifiPose.calOffsetDb)}dB · n=${"%.2f".format(wifiPose.pathLossExponent)}",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.textSecondary,
          )
        }
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          FilterChip(
            selected = false,
            onClick = {
              val ok = onCalibrateWifiAtMeters(1.0f)
              calNotice = if (ok) "Calibrated @ 1.0m" else "Need active drone Wi-Fi RSSI first"
            },
            label = { Text("Calibrate @ 1m", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("wifi_cal_1m_chip"),
          )
          FilterChip(
            selected = false,
            onClick = {
              val ok = onCalibrateWifiAtMeters(3.0f)
              calNotice = if (ok) "Calibrated @ 3.0m" else "Need active drone Wi-Fi RSSI first"
            },
            label = { Text("Calibrate @ 3m", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("wifi_cal_3m_chip"),
          )
          FilterChip(
            selected = wifiPose.pathLossExponent > 2.5f,
            onClick = { onSetWifiPathLossEnvironment(false) },
            label = { Text("Indoor RF", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("wifi_env_indoor_chip"),
          )
          FilterChip(
            selected = wifiPose.pathLossExponent <= 2.5f,
            onClick = { onSetWifiPathLossEnvironment(true) },
            label = { Text("Open Field RF", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("wifi_env_outdoor_chip"),
          )
        }
        calNotice?.let { msg ->
          Text(msg, style = MaterialTheme.typography.labelSmall, color = theme.colors.accent)
        }
      }

      CompactSwitchRow(
        icon = Icons.Default.Radar,
        title = "Real-Time 3D Voxel Reconstruction",
        subtitle = "${reconstruction.activeVoxelCount} voxels · ${"%.1f".format(reconstruction.lastUpdateDurationMs)} ms/frame",
        checked = reconstruction3DEnabled,
        testTag = "sheet_3d_recon_switch",
        onCheckedChange = onToggleReconstruction3D,
      )
      CompactSwitchRow(
        icon = Icons.Default.Radar,
        title = "Show 3D Tactical Radar Mini-Map",
        subtitle = "Supports 2D top-down & interactive 3D orbit voxel cloud",
        checked = radarVisible,
        testTag = "sheet_spatial_radar_switch",
        onCheckedChange = onToggleRadarVisible,
      )

      TextButton(
        onClick = onResetOrigin,
        modifier = Modifier.testTag("reset_spatial_origin_button"),
      ) {
        Text("Recenter Local 3D Origin at Current Position", color = theme.colors.accent)
      }
    }
  }
}

@Composable
private fun CameraProfileRow(
  profile: CameraSourceProfile,
  subtitle: String,
  selected: Boolean,
  icon: ImageVector,
  onClick: () -> Unit,
  onDelete: (() -> Unit)?,
) {
  val theme = LocalResolvedTheme.current
  Surface(
    modifier =
      Modifier.fillMaxWidth()
        .testTag("cam_profile_${profile.id}")
        .clickable(onClick = onClick),
    shape = RoundedCornerShape(10.dp),
    color = if (selected) theme.colors.surfaceElevated else theme.colors.canvas,
    border =
      BorderStroke(
        width = if (selected) 1.5.dp else 1.dp,
        color = if (selected) theme.colors.accent else theme.colors.borderSubtle,
      ),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = if (selected) theme.colors.accent else theme.colors.textSecondary,
        modifier = Modifier.size(19.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = profile.displayName,
          style = MaterialTheme.typography.bodyMedium,
          color = theme.colors.textPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (onDelete != null) {
        IconButton(
          onClick = onDelete,
          modifier = Modifier.minimumInteractiveComponentSize().testTag("delete_cam_${profile.id}"),
        ) {
          Icon(
            imageVector = Icons.Default.DeleteOutline,
            contentDescription = "Delete remote camera ${profile.displayName}",
            tint = theme.colors.statusWarning,
          )
        }
      }
    }
  }
}

@Composable
private fun CompactSlider(
  label: String,
  valueLabel: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  onValueChange: (Float) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      Text(label, style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
      Text(valueLabel, style = MaterialTheme.typography.labelSmall, color = theme.colors.textPrimary)
    }
    Slider(value = value, onValueChange = onValueChange, valueRange = range)
  }
}

@Composable
private fun CompactSwitchRow(
  icon: ImageVector,
  title: String,
  subtitle: String,
  checked: Boolean,
  testTag: String,
  onCheckedChange: (Boolean) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Row(
      modifier = Modifier.weight(1f).padding(end = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(icon, contentDescription = null, tint = theme.colors.accent, modifier = Modifier.size(18.dp))
      Column {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
        Text(
          subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    Switch(
      checked = checked,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.testTag(testTag),
    )
  }
}
