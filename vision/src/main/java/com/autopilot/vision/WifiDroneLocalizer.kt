package com.autopilot.vision

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingRequest
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.RangingResultCallback
import android.net.wifi.rtt.WifiRttManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure Kotlin mathematical utilities for offline Wi-Fi-only drone ranging, 2D trilateration
 * across moving phone baselines + anchored remote cameras, and lightweight EKF fusion.
 */
object WifiRangingMath {

  data class RangeAnchorObservation(
    val anchorX: Float,
    val anchorY: Float,
    val rangeMeters: Float,
    val sigmaMeters: Float,
  )

  /**
   * Frequency-aware log-distance path loss estimate (no internet needed).
   * Free-space 1m reference power scales with 20*log10(freq_MHz): ~-40 dBm at 2.4 GHz, ~-47 dBm at 5 GHz.
   */
  fun rssiToDistanceMeters(
    rssiDbm: Int,
    frequencyMhz: Int = 2437,
    pathLossExponent: Float = 2.65f,
    txPowerCalOffsetDb: Float = 0f,
  ): Float {
    val freqFactor =
      if (frequencyMhz >= 4900) -47.0f
      else -40.0f
    val ref1mDbm = freqFactor + txPowerCalOffsetDb
    val exp = (ref1mDbm - rssiDbm) / (10f * pathLossExponent.coerceIn(1.8f, 4.0f))
    return 10f.pow(exp).coerceIn(0.45f, 45.0f)
  }

  /**
   * Solves 2D position (x, y) from >= 2 baseline range observations using damped Gauss-Newton.
   * When only 2 anchors exist, uses [priorX, priorY] to disambiguate reflection across the baseline.
   */
  fun trilaterate2D(
    observations: List<RangeAnchorObservation>,
    priorX: Float,
    priorY: Float,
    iterations: Int = 10,
  ): Pair<Vec3F, Float>? {
    if (observations.size < 2) return null
    var x = priorX
    var y = priorY

    for (iter in 0 until iterations) {
      var h00 = 0.08f // tiny Levenberg-Marquardt regularization toward prior for collinear baselines
      var h01 = 0f
      var h11 = 0.08f
      var g0 = 0.08f * (priorX - x)
      var g1 = 0.08f * (priorY - y)

      for (obs in observations) {
        val dx = x - obs.anchorX
        val dy = y - obs.anchorY
        val dist = hypot(dx, dy).coerceAtLeast(0.15f)
        val err = obs.rangeMeters - dist
        val w = 1f / (obs.sigmaMeters.coerceAtLeast(0.25f) * obs.sigmaMeters.coerceAtLeast(0.25f))
        val jx = dx / dist
        val jy = dy / dist
        h00 += w * jx * jx
        h01 += w * jx * jy
        h11 += w * jy * jy
        g0 += w * jx * err
        g1 += w * jy * err
      }

      val det = h00 * h11 - h01 * h01
      if (abs(det) < 1e-6f) break
      val stepX = ((h11 * g0 - h01 * g1) / det).coerceIn(-1.5f, 1.5f)
      val stepY = ((-h01 * g0 + h00 * g1) / det).coerceIn(-1.5f, 1.5f)
      x += stepX
      y += stepY
      if (hypot(stepX, stepY) < 0.01f) break
    }

    var rmsSq = 0f
    for (obs in observations) {
      val r = hypot(x - obs.anchorX, y - obs.anchorY) - obs.rangeMeters
      rmsSq += r * r
    }
    val residualRms = sqrt(rmsSq / observations.size).coerceIn(0.35f, 8.0f)
    return Vec3F(x, y, 0f) to residualRms
  }

  /**
   * Intersects two 2D horizontal bearing rays (clock-wise yaw from +Y: sin(yaw), cos(yaw)).
   * Returns the intersection [Vec3F] if rays converge forward within 0.3m..45m and cross >= 7 deg apart.
   */
  fun intersectCameraRays2D(
    originA: Vec3F,
    yawDegA: Float,
    originB: Vec3F,
    yawDegB: Float,
  ): Vec3F? {
    val aRad = yawDegA * PI.toFloat() / 180f
    val bRad = yawDegB * PI.toFloat() / 180f
    val dax = sin(aRad)
    val day = cos(aRad)
    val dbx = sin(bRad)
    val dby = cos(bRad)

    // Solve originA + t * dA = originB + s * dB
    val det = -dax * dby + day * dbx
    if (abs(det) < 0.12f) return null // Parallel or <~7 deg baseline angle

    val rx = originB.x - originA.x
    val ry = originB.y - originA.y
    val t = (-dby * rx + dbx * ry) / det
    val s = (-day * rx + dax * ry) / det
    if (t !in 0.35f..45f || s !in 0.35f..45f) return null

    return Vec3F(
      x = originA.x + t * dax,
      y = originA.y + t * day,
      z = (originA.z + originB.z) * 0.5f,
    )
  }

  /**
   * Intersects a single camera horizontal bearing ray from [rayOrigin] with a range circle centered
   * at [anchorOrigin] of radius [rangeMeters], selecting the root nearest ([priorX], [priorY]).
   */
  fun intersectRayWithRangeCircle2D(
    rayOrigin: Vec3F,
    rayYawDeg: Float,
    anchorOrigin: Vec3F,
    rangeMeters: Float,
    priorX: Float,
    priorY: Float,
  ): Vec3F? {
    val rad = rayYawDeg * PI.toFloat() / 180f
    val dx = sin(rad)
    val dy = cos(rad)
    val ox = rayOrigin.x - anchorOrigin.x
    val oy = rayOrigin.y - anchorOrigin.y
    val b = 2f * (ox * dx + oy * dy)
    val c = ox * ox + oy * oy - rangeMeters * rangeMeters
    val disc = b * b - 4f * c
    if (disc < 0f) return null
    val sqrtD = sqrt(disc)
    val roots = listOf((-b - sqrtD) * 0.5f, (-b + sqrtD) * 0.5f).filter { it in 0.3f..45f }
    if (roots.isEmpty()) return null
    val chosenT =
      roots.minBy { t ->
        val px = rayOrigin.x + t * dx
        val py = rayOrigin.y + t * dy
        hypot(px - priorX, py - priorY)
      }
    return Vec3F(
      x = rayOrigin.x + chosenT * dx,
      y = rayOrigin.y + chosenT * dy,
      z = rayOrigin.z,
    )
  }

  /** Computes clockwise bearing in degrees relative to +Y (Forward/North): 0 = +Y, +90 = +X. */
  fun bearingDeg(from: Vec3F, to: Vec3F): Float {
    val dx = to.x - from.x
    val dy = to.y - from.y
    val rad = atan2(dx, dy)
    return normalizeAngleDeg(rad * 180f / PI.toFloat())
  }

  fun normalizeAngleDeg(deg: Float): Float {
    var d = deg % 360f
    if (d > 180f) d -= 360f
    if (d <= -180f) d += 360f
    return d
  }

  fun wrapHeadingDeg(deg: Float): Float {
    val d = deg % 360f
    return if (d < 0f) d + 360f else d
  }
}

/**
 * Offline Wi-Fi-only Drone Geolocation Engine (No Internet, No Drone GPS required).
 *
 * Combines:
 * 1. IEEE 802.11mc/az [WifiRttManager] fine two-way timing ranging (when phone + AP support it).
 * 2. Continuous [WifiManager] RSSI + frequency log-distance path-loss observations on the drone link
 *    and any optional remote Wi-Fi cameras with known [NamedAnchor3D] poses.
 * 3. Phone [SensorManager] rotation-vector heading + linear-acceleration step baseline tracking so
 *    user movement creates a synthetic spatial baseline for 2D trilateration.
 * 4. Drone stick command dead-reckoning & optical-flow velocity prediction between Wi-Fi updates.
 */
class WifiDroneLocalizer(private val context: Context) : AutoCloseable {

  private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  private val wifiRttManager =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      context.applicationContext.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as? WifiRttManager
    } else null
  private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
  private val rttExecutor = Executors.newSingleThreadExecutor()

  private val _poseEstimate = MutableStateFlow(WifiDronePoseEstimate())
  val poseEstimate: StateFlow<WifiDronePoseEstimate> = _poseEstimate.asStateFlow()

  private val baselines = ArrayDeque<WifiRangingMath.RangeAnchorObservation>(12)
  private var remoteAnchors: Map<String, Pair<NamedAnchor3D, String>> = emptyMap() // id -> (anchor, bssidOrSsidHint)

  @Volatile private var phonePos = Vec3F(0f, 0f, 1.45f)
  @Volatile private var phoneVx = 0f
  @Volatile private var phoneVy = 0f
  @Volatile private var phoneHeadingDeg = 0f
  private var initialPhoneAzimuthDeg: Float? = null
  @Volatile private var lastAccelNs = 0L

  @Volatile private var estPos = Vec3F(0f, 3.2f, 1.1f)
  @Volatile private var estHeadingDeg = 0f
  @Volatile private var estConfidenceM = 4.5f
  @Volatile private var smoothedRssi: Float? = null
  @Volatile private var lastRttDistM: Float? = null
  @Volatile private var lastRttStdM: Float? = null
  @Volatile private var lastRttTimestampMs: Long = 0L
  @Volatile private var lastScanAttemptMs: Long = 0L
  @Volatile private var lastRttAttemptMs: Long = 0L
  @Volatile private var lastBaselineRecordPos = Vec3F(0f, 0f, 1.45f)
  @Volatile private var sensorsRegistered = false
  @Volatile private var lastStepTimeMs = 0L
  @Volatile private var lastFrequencyMhz: Int = 2437
  @Volatile private var txPowerCalOffsetDb: Float = 0f
  @Volatile private var pathLossExponent: Float = 2.65f
  @Volatile private var lastVisualFixMs: Long = 0L
  @Volatile private var hasStepDetector: Boolean = false

  val isRttHardwareSupported: Boolean
    get() =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT) &&
        wifiRttManager != null

  private val sensorListener =
    object : SensorEventListener {
      override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
          Sensor.TYPE_ROTATION_VECTOR,
          Sensor.TYPE_GAME_ROTATION_VECTOR -> {
            val rotMat = FloatArray(9)
            val orientation = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(rotMat, event.values)
            SensorManager.getOrientation(rotMat, orientation)
            val azDeg = (orientation[0] * 180f / PI.toFloat())
            if (initialPhoneAzimuthDeg == null) {
              initialPhoneAzimuthDeg = azDeg
            }
            phoneHeadingDeg = WifiRangingMath.normalizeAngleDeg(azDeg - (initialPhoneAzimuthDeg ?: 0f))
          }

          Sensor.TYPE_STEP_DETECTOR -> {
            val hRad = phoneHeadingDeg * PI.toFloat() / 180f
            val strideM = 0.68f
            phonePos =
              Vec3F(
                x = (phonePos.x + sin(hRad) * strideM).coerceIn(-30f, 30f),
                y = (phonePos.y + cos(hRad) * strideM).coerceIn(-30f, 30f),
                z = phonePos.z,
              )
          }

          Sensor.TYPE_LINEAR_ACCELERATION -> {
            // Skip drift-prone accel integration if hardware step detector is active
            if (hasStepDetector) return
            val nowNs = event.timestamp
            if (lastAccelNs == 0L) {
              lastAccelNs = nowNs
              return
            }
            val dt = ((nowNs - lastAccelNs) / 1_000_000_000f).coerceIn(0f, 0.08f)
            lastAccelNs = nowNs
            if (dt <= 0f) return

            val mag = hypot(event.values[0], event.values[1])
            if (mag < 0.34f) {
              phoneVx *= 0.80f
              phoneVy *= 0.80f
              return
            }
            val hRad = phoneHeadingDeg * PI.toFloat() / 180f
            val axWorld = event.values[0] * cos(hRad) + event.values[1] * sin(hRad)
            val ayWorld = -event.values[0] * sin(hRad) + event.values[1] * cos(hRad)
            phoneVx = (phoneVx * 0.90f + axWorld * dt).coerceIn(-1.8f, 1.8f)
            phoneVy = (phoneVy * 0.90f + ayWorld * dt).coerceIn(-1.8f, 1.8f)
            phonePos =
              Vec3F(
                x = (phonePos.x + phoneVx * dt).coerceIn(-25f, 25f),
                y = (phonePos.y + phoneVy * dt).coerceIn(-25f, 25f),
                z = phonePos.z,
              )
          }
        }
      }

      override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

  fun setEnabled(active: Boolean) {
    val mgr = sensorManager
    if (active && !sensorsRegistered && mgr != null) {
      val rot =
        mgr.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
          ?: mgr.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
      val step = mgr.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
      val linAcc = mgr.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
      hasStepDetector = step != null
      rot?.let { mgr.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
      step?.let { mgr.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
      if (!hasStepDetector) {
        linAcc?.let { mgr.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
      }
      sensorsRegistered = true
    } else if (!active && sensorsRegistered) {
      mgr?.unregisterListener(sensorListener)
      sensorsRegistered = false
      _poseEstimate.value =
        WifiDronePoseEstimate(
          rttHardwareSupported = isRttHardwareSupported,
          calOffsetDb = txPowerCalOffsetDb,
          pathLossExponent = pathLossExponent,
          source = WifiLocalizationSource.UNAVAILABLE,
          statusMessage = "Wi-Fi Geolocation Inactive",
          timestampMs = System.currentTimeMillis(),
        )
    }
  }

  fun configureCalibration(txOffsetDb: Float, pathLossExp: Float) {
    txPowerCalOffsetDb = txOffsetDb.coerceIn(-25f, 25f)
    pathLossExponent = pathLossExp.coerceIn(1.8f, 4.0f)
  }

  /**
   * Solves exact 1m TX reference offset so current smoothed RSSI maps to [knownDistanceM].
   * Returns (calOffsetDb, pathLossExponent) if a live Wi-Fi RSSI sample is present, else null.
   */
  fun calibrateAtKnownDistance(
    knownDistanceM: Float,
    overridePathLossExp: Float? = null,
  ): Pair<Float, Float>? {
    val rssi = smoothedRssi ?: return null
    val exp = (overridePathLossExp ?: pathLossExponent).coerceIn(1.8f, 4.0f)
    val freqBase = if (lastFrequencyMhz >= 4900) -47.0f else -40.0f
    val neededRef1m = rssi + 10f * exp * kotlin.math.log10(knownDistanceM.coerceIn(0.4f, 15f))
    val offset = (neededRef1m - freqBase).coerceIn(-25f, 25f)
    txPowerCalOffsetDb = offset
    pathLossExponent = exp
    return offset to exp
  }

  /**
   * Fuses a cross-camera visual triangulation or optical-sighting fix into the drone EKF pose.
   */
  fun assimilateVisualTriangulationFix(
    worldPos: Vec3F,
    sigmaMeters: Float = 0.85f,
    nowMs: Long = System.currentTimeMillis(),
  ) {
    val alpha = (1f / (1f + sigmaMeters.coerceIn(0.25f, 4.0f))).coerceIn(0.18f, 0.55f)
    estPos =
      Vec3F(
        x = (estPos.x * (1f - alpha) + worldPos.x * alpha).coerceIn(-60f, 60f),
        y = (estPos.y * (1f - alpha) + worldPos.y * alpha).coerceIn(-60f, 60f),
        z = (estPos.z * (1f - alpha * 0.6f) + worldPos.z * (alpha * 0.6f)).coerceIn(0.25f, 25f),
      )
    estConfidenceM = minOf(estConfidenceM, sigmaMeters.coerceIn(0.4f, 3.5f))
    lastVisualFixMs = nowMs
  }

  fun resetOrigin() {
    initialPhoneAzimuthDeg = null
    phonePos = Vec3F(0f, 0f, 1.45f)
    phoneVx = 0f
    phoneVy = 0f
    phoneHeadingDeg = 0f
    lastBaselineRecordPos = phonePos
    baselines.clear()
    estPos = Vec3F(0f, 3.2f, 1.1f)
    estHeadingDeg = 0f
    estConfidenceM = 4.5f
    smoothedRssi = null
    lastRttDistM = null
    lastRttStdM = null
  }

  fun updateRemoteCameraAnchors(anchors: List<Pair<NamedAnchor3D, String>>) {
    remoteAnchors = anchors.associate { (anchor, hint) -> anchor.id to (anchor to hint) }
  }

  fun hasWifiLocationPermission(): Boolean {
    val fineOk =
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val nearbyOk =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
          PackageManager.PERMISSION_GRANTED
      } else {
        true
      }
    return fineOk && nearbyOk
  }

  /**
   * Executes one EKF predict + Wi-Fi RSSI / 802.11mc RTT measurement update.
   */
  @SuppressLint("MissingPermission")
  fun stepUpdate(
    droneConnected: Boolean,
    isFlying: Boolean,
    cmdRoll: Float,
    cmdPitch: Float,
    cmdThrottle: Float,
    cmdYaw: Float,
    opticalFlowDxNorm: Float = 0f,
    opticalFlowDyNorm: Float = 0f,
    droneSsidHint: String? = null,
    droneBssidHint: String? = null,
    nowMs: Long = System.currentTimeMillis(),
  ): WifiDronePoseEstimate {
    val dtSec =
      if (lastStepTimeMs == 0L) 0.05f
      else ((nowMs - lastStepTimeMs) / 1000f).coerceIn(0.01f, 0.40f)
    lastStepTimeMs = nowMs

    // 1. EKF Prediction Step from drone flight commands & optical flow
    if (droneConnected && isFlying) {
      estHeadingDeg = WifiRangingMath.wrapHeadingDeg(estHeadingDeg + cmdYaw * 95f * dtSec)
      val hRad = estHeadingDeg * PI.toFloat() / 180f
      // Pitch forward (+pitch -> drone frame forward), Roll right (+roll -> drone frame right)
      val vxBody = cmdRoll * 2.4f - opticalFlowDxNorm * 1.4f
      val vyBody = cmdPitch * 2.6f - opticalFlowDyNorm * 1.1f
      val vxWorld = vyBody * sin(hRad) + vxBody * cos(hRad)
      val vyWorld = vyBody * cos(hRad) - vxBody * sin(hRad)
      val nextZ = (estPos.z + cmdThrottle * 1.2f * dtSec).coerceIn(0.25f, 25f)
      estPos =
        Vec3F(
          x = (estPos.x + vxWorld * dtSec).coerceIn(-60f, 60f),
          y = (estPos.y + vyWorld * dtSec).coerceIn(-60f, 60f),
          z = nextZ,
        )
      estConfidenceM = (estConfidenceM + 0.15f * dtSec).coerceAtMost(8.0f)
    }

    val permsGranted = hasWifiLocationPermission()
    if (!permsGranted) {
      val estimate =
        WifiDronePoseEstimate(
          position = estPos,
          headingDeg = estHeadingDeg,
          horizontalConfidenceRadiusM = estConfidenceM,
          phoneObserverPos = phonePos,
          phoneHeadingDeg = phoneHeadingDeg,
          rttHardwareSupported = isRttHardwareSupported,
          source =
            if (droneConnected) WifiLocalizationSource.TELEMETRY_DEAD_RECKONING
            else WifiLocalizationSource.UNAVAILABLE,
          statusMessage = "Grant Location & Nearby Wi-Fi permission for Wi-Fi RTT/RSSI ranging",
          timestampMs = nowMs,
        )
      _poseEstimate.value = estimate
      return estimate
    }

    // 2. Read live Wi-Fi link info + throttled scanResults
    @Suppress("DEPRECATION")
    val connInfo = runCatching { wifiManager?.connectionInfo }.getOrNull()
    val rawRssi = connInfo?.rssi?.takeIf { it in -105..-10 }
    val rawFreq = connInfo?.frequency?.takeIf { it > 2000 } ?: 2437
    val activeBssid = connInfo?.bssid?.takeIf { it != "02:00:00:00:00:00" } ?: droneBssidHint
    val activeSsid = connInfo?.ssid?.trim('"')?.takeIf { it != "<unknown ssid>" } ?: droneSsidHint

    val scanResults: List<ScanResult> =
      runCatching { wifiManager?.scanResults }.getOrNull().orEmpty()

    if (nowMs - lastScanAttemptMs > 8500L) {
      lastScanAttemptMs = nowMs
      @Suppress("DEPRECATION")
      runCatching { wifiManager?.startScan() }
    }

    // Match drone scanResult (if any) for 802.11mc RTT responder capability
    val matchedDroneScan =
      scanResults.firstOrNull { sr ->
        (!activeBssid.isNullOrBlank() && sr.BSSID.equals(activeBssid, ignoreCase = true)) ||
          (!activeSsid.isNullOrBlank() && sr.SSID == activeSsid)
      }
    val rttResponder =
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        matchedDroneScan?.is80211mcResponder == true

    // Trigger periodic 802.11mc RTT ranging when supported & responder detected
    if (rttResponder && isRttHardwareSupported && nowMs - lastRttAttemptMs > 450L) {
      lastRttAttemptMs = nowMs
      matchedDroneScan?.let { triggerWifiRttRanging(it) }
    }

    lastFrequencyMhz = rawFreq
    val rttFresh =
      lastRttDistM != null && (nowMs - lastRttTimestampMs) < 1600L

    if (rawRssi != null) {
      smoothedRssi =
        smoothedRssi?.let { it * 0.72f + rawRssi * 0.28f } ?: rawRssi.toFloat()
    }

    val primaryRangeM =
      when {
        rttFresh -> lastRttDistM
        smoothedRssi != null ->
          WifiRangingMath.rssiToDistanceMeters(
            rssiDbm = smoothedRssi!!.toInt(),
            frequencyMhz = rawFreq,
            pathLossExponent = pathLossExponent,
            txPowerCalOffsetDb = txPowerCalOffsetDb,
          )
        else -> null
      }
    val primarySigmaM =
      when {
        rttFresh -> (lastRttStdM ?: 0.55f).coerceIn(0.30f, 1.5f)
        else -> 2.1f
      }

    // Record spatial baseline when phone moves >= 0.45 m or initially
    if (primaryRangeM != null) {
      val movedFromLastAnchor =
        hypot(phonePos.x - lastBaselineRecordPos.x, phonePos.y - lastBaselineRecordPos.y)
      if (baselines.isEmpty() || movedFromLastAnchor >= 0.45f) {
        if (baselines.size >= 8) baselines.removeFirst()
        baselines.addLast(
          WifiRangingMath.RangeAnchorObservation(
            anchorX = phonePos.x,
            anchorY = phonePos.y,
            rangeMeters = primaryRangeM,
            sigmaMeters = primarySigmaM,
          )
        )
        lastBaselineRecordPos = phonePos
      } else {
        // Refresh the latest anchor range reading
        baselines.removeLast()
        baselines.addLast(
          WifiRangingMath.RangeAnchorObservation(
            anchorX = phonePos.x,
            anchorY = phonePos.y,
            rangeMeters = primaryRangeM,
            sigmaMeters = primarySigmaM,
          )
        )
      }
    }

    // Add observations from any remote Wi-Fi cameras whose BSSID/SSID is visible in scanResults
    val combinedObs = ArrayList<WifiRangingMath.RangeAnchorObservation>(baselines.size + remoteAnchors.size)
    combinedObs.addAll(baselines)
    for ((_, pair) in remoteAnchors) {
      val (anchor, hint) = pair
      if (hint.isBlank()) continue
      val camScan =
        scanResults.firstOrNull { sr ->
          sr.BSSID.equals(hint, ignoreCase = true) || sr.SSID.equals(hint, ignoreCase = true)
        }
      if (camScan != null) {
        val d = WifiRangingMath.rssiToDistanceMeters(camScan.level, camScan.frequency)
        combinedObs.add(
          WifiRangingMath.RangeAnchorObservation(
            anchorX = anchor.position.x,
            anchorY = anchor.position.y,
            rangeMeters = d,
            sigmaMeters = 2.6f,
          )
        )
      }
    }

    // 3. EKF Measurement Update
    if (combinedObs.size >= 2) {
      WifiRangingMath.trilaterate2D(combinedObs, estPos.x, estPos.y)?.let { (solved, rms) ->
        val blendAlpha = if (rttFresh) 0.45f else 0.24f
        estPos =
          Vec3F(
            x = estPos.x * (1f - blendAlpha) + solved.x * blendAlpha,
            y = estPos.y * (1f - blendAlpha) + solved.y * blendAlpha,
            z = estPos.z,
          )
        estConfidenceM = rms
      }
    } else if (primaryRangeM != null) {
      // Single-range radial constraint relative to phone observer
      val dx = estPos.x - phonePos.x
      val dy = estPos.y - phonePos.y
      val curD = hypot(dx, dy).coerceAtLeast(0.25f)
      val radialAlpha = if (rttFresh) 0.42f else 0.22f
      val targetD = curD * (1f - radialAlpha) + primaryRangeM * radialAlpha
      val ux = dx / curD
      val uy = dy / curD
      estPos = Vec3F(phonePos.x + ux * targetD, phonePos.y + uy * targetD, estPos.z)
      estConfidenceM = if (rttFresh) 1.2f else 3.2f
    }

    val srcMode =
      when {
        rttFresh -> WifiLocalizationSource.WIFI_RTT_80211MC
        primaryRangeM != null -> WifiLocalizationSource.WIFI_RSSI_TRILATERATION
        droneConnected -> WifiLocalizationSource.TELEMETRY_DEAD_RECKONING
        else -> WifiLocalizationSource.UNAVAILABLE
      }

    val visualFixFresh = (nowMs - lastVisualFixMs) < 1800L
    val statusText =
      when (srcMode) {
        WifiLocalizationSource.WIFI_RTT_80211MC ->
          "RTT ${"%.1f".format(lastRttDistM)}m (±${"%.1f".format(estConfidenceM)}m) · ${combinedObs.size} anchors"
        WifiLocalizationSource.WIFI_RSSI_TRILATERATION ->
          "Wi-Fi ${rawRssi ?: "--"} dBm -> ~${"%.1f".format(primaryRangeM)}m" +
            (if (visualFixFresh) " + VisFix" else " · ${combinedObs.size} anc")
        WifiLocalizationSource.TELEMETRY_DEAD_RECKONING ->
          if (visualFixFresh) "Visual Triangulation + Stick EKF"
          else "Stick Dead-Reckoning (connect drone Wi-Fi AP for RSSI/RTT)"
        WifiLocalizationSource.UNAVAILABLE -> "Awaiting Wi-Fi link or scan"
      }

    val estimate =
      WifiDronePoseEstimate(
        position = estPos,
        headingDeg = estHeadingDeg,
        horizontalConfidenceRadiusM = estConfidenceM,
        estimatedRangeFromPhoneM = primaryRangeM,
        rssiDbm = rawRssi,
        frequencyMhz = rawFreq,
        rttDistanceMeters = if (rttFresh) lastRttDistM else null,
        rttStdDevMeters = if (rttFresh) lastRttStdM else null,
        rttHardwareSupported = isRttHardwareSupported,
        rttResponderDetected = rttResponder,
        anchorCount = combinedObs.size,
        phoneObserverPos = phonePos,
        phoneHeadingDeg = phoneHeadingDeg,
        calOffsetDb = txPowerCalOffsetDb,
        pathLossExponent = pathLossExponent,
        visualTriangulationFixActive = visualFixFresh,
        source = srcMode,
        statusMessage = statusText,
        timestampMs = nowMs,
      )
    _poseEstimate.value = estimate
    return estimate
  }

  @SuppressLint("MissingPermission")
  private fun triggerWifiRttRanging(scanResult: ScanResult) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
    val rtt = wifiRttManager ?: return
    if (!rtt.isAvailable) return
    runCatching {
      val req = RangingRequest.Builder().addAccessPoint(scanResult).build()
      rtt.startRanging(
        req,
        rttExecutor,
        object : RangingResultCallback() {
          override fun onRangingFailure(code: Int) = Unit

          override fun onRangingResults(results: MutableList<RangingResult>) {
            val ok = results.firstOrNull { it.status == RangingResult.STATUS_SUCCESS } ?: return
            lastRttDistM = (ok.distanceMm / 1000f).coerceIn(0.2f, 80f)
            lastRttStdM = (ok.distanceStdDevMm / 1000f).coerceIn(0.15f, 3.0f)
            lastRttTimestampMs = System.currentTimeMillis()
          }
        },
      )
    }
  }

  override fun close() {
    setEnabled(false)
    rttExecutor.shutdown()
  }
}
