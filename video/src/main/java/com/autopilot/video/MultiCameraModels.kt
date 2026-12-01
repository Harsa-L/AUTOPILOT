package com.autopilot.video

import org.json.JSONArray
import org.json.JSONObject

enum class CameraFeedKind(val shortLabel: String) {
  DRONE_ONBOARD("Drone"),
  PHONE_REAR("Phone Rear"),
  PHONE_FRONT("Phone Front"),
  REMOTE_IP_WIFI("Remote IP/Wi-Fi"),
}

enum class CameraFeedRole {
  DRONE,
  SCOUT,
}

enum class MultiCamLayoutMode(val label: String) {
  SINGLE_PRIMARY("Single"),
  DUAL_PIP_SCOUT_PRIMARY("Scout + Drone PiP"),
  DUAL_PIP_DRONE_PRIMARY("Drone + Scout PiP"),
  BLENDED_OVERLAY("Blend Dual Feed"),
}

enum class RemoteCameraProtocolHint(val label: String) {
  AUTO("Auto Detect"),
  RTSP("RTSP (H.264/H.265/MJPEG)"),
  HTTP_MJPEG("HTTP MJPEG / Snapshot"),
  UDP_STREAM("Raw UDP / RTP"),
}

/**
 * 3D pose offset of an external camera relative to the Phone observer origin (meters, local ENU-like frame:
 * +Right, +Forward, +Up, clockwise yaw offset in degrees).
 */
data class CameraAnchorPose3D(
  val offsetRightM: Float = 0f,
  val offsetForwardM: Float = 0f,
  val offsetUpM: Float = 1.45f,
  val yawOffsetDeg: Float = 0f,
  val pitchDeg: Float = -5f,
)

data class CameraSourceProfile(
  val id: String,
  val displayName: String,
  val kind: CameraFeedKind,
  val remoteUrl: String = "",
  val protocolHint: RemoteCameraProtocolHint = RemoteCameraProtocolHint.AUTO,
  val camera2IdHint: String = "",
  val anchorPose: CameraAnchorPose3D = CameraAnchorPose3D(),
  val fovHorizontalDeg: Float = 66f,
  val bssidOrSsidHint: String = "",
) {
  val isScoutCamera: Boolean
    get() = kind != CameraFeedKind.DRONE_ONBOARD
}

data class PhoneCameraDescriptor(
  val cameraId: String,
  val label: String,
  val isFront: Boolean,
  val sensorOrientationDeg: Int,
  val horizontalFovDeg: Float,
)

object CameraSourceProfilesCodec {

  const val DRONE_PROFILE_ID = "drone_onboard"
  const val PHONE_REAR_PROFILE_ID = "phone_rear"
  const val PHONE_FRONT_PROFILE_ID = "phone_front"

  fun defaultDroneProfile(): CameraSourceProfile =
    CameraSourceProfile(
      id = DRONE_PROFILE_ID,
      displayName = "Drone Onboard Camera",
      kind = CameraFeedKind.DRONE_ONBOARD,
      anchorPose = CameraAnchorPose3D(0f, 0f, 0f, 0f, -8f),
      fovHorizontalDeg = 72f,
    )

  fun builtInPhoneProfiles(): List<CameraSourceProfile> =
    listOf(
      CameraSourceProfile(
        id = PHONE_REAR_PROFILE_ID,
        displayName = "Phone Rear Camera",
        kind = CameraFeedKind.PHONE_REAR,
        anchorPose = CameraAnchorPose3D(0f, 0f, 1.45f, 0f, -4f),
        fovHorizontalDeg = 68f,
      ),
      CameraSourceProfile(
        id = PHONE_FRONT_PROFILE_ID,
        displayName = "Phone Front Camera",
        kind = CameraFeedKind.PHONE_FRONT,
        anchorPose = CameraAnchorPose3D(0f, 0f, 1.45f, 180f, 0f),
        fovHorizontalDeg = 74f,
      ),
    )

  fun encodeRemoteProfiles(profiles: List<CameraSourceProfile>): String {
    val arr = JSONArray()
    profiles.filter { it.kind == CameraFeedKind.REMOTE_IP_WIFI }.forEach { p ->
      val obj = JSONObject()
      obj.put("id", p.id)
      obj.put("displayName", p.displayName)
      obj.put("remoteUrl", p.remoteUrl)
      obj.put("protocolHint", p.protocolHint.name)
      obj.put("fovHorizontalDeg", p.fovHorizontalDeg.toDouble())
      obj.put("bssidOrSsidHint", p.bssidOrSsidHint)
      obj.put("offsetRightM", p.anchorPose.offsetRightM.toDouble())
      obj.put("offsetForwardM", p.anchorPose.offsetForwardM.toDouble())
      obj.put("offsetUpM", p.anchorPose.offsetUpM.toDouble())
      obj.put("yawOffsetDeg", p.anchorPose.yawOffsetDeg.toDouble())
      obj.put("pitchDeg", p.anchorPose.pitchDeg.toDouble())
      arr.put(obj)
    }
    return arr.toString()
  }

  fun decodeRemoteProfiles(rawJson: String): List<CameraSourceProfile> {
    if (rawJson.isBlank()) return emptyList()
    return runCatching {
      val arr = JSONArray(rawJson)
      buildList {
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val url = obj.optString("remoteUrl", "").trim()
          val id = obj.optString("id", "").trim()
          if (id.isBlank() || url.isBlank()) continue
          val hintName = obj.optString("protocolHint", RemoteCameraProtocolHint.AUTO.name)
          val hint =
            runCatching { RemoteCameraProtocolHint.valueOf(hintName) }
              .getOrDefault(RemoteCameraProtocolHint.AUTO)
          add(
            CameraSourceProfile(
              id = id,
              displayName = obj.optString("displayName", "IP Camera ${i + 1}").ifBlank { "IP Camera" },
              kind = CameraFeedKind.REMOTE_IP_WIFI,
              remoteUrl = url,
              protocolHint = hint,
              fovHorizontalDeg = obj.optDouble("fovHorizontalDeg", 72.0).toFloat().coerceIn(30f, 150f),
              bssidOrSsidHint = obj.optString("bssidOrSsidHint", ""),
              anchorPose =
                CameraAnchorPose3D(
                  offsetRightM = obj.optDouble("offsetRightM", 0.0).toFloat(),
                  offsetForwardM = obj.optDouble("offsetForwardM", 2.0).toFloat(),
                  offsetUpM = obj.optDouble("offsetUpM", 2.0).toFloat(),
                  yawOffsetDeg = obj.optDouble("yawOffsetDeg", 0.0).toFloat(),
                  pitchDeg = obj.optDouble("pitchDeg", -10.0).toFloat(),
                ),
            )
          )
        }
      }
    }.getOrDefault(emptyList())
  }
}
