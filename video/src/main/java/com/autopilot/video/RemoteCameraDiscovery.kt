package com.autopilot.video

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.autopilot.core.common.AutopilotDispatchers
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DiscoveredLanCamera(
  val id: String,
  val displayName: String,
  val streamUrl: String,
  val host: String,
  val port: Int,
  val protocolHint: RemoteCameraProtocolHint,
  val discoveryMethod: String,
)

/**
 * 100% offline LAN camera auto-discovery combining:
 * 1. Android [NsdManager] mDNS discovery for `_rtsp._tcp.`, `_onvif._tcp.`, and `_http._tcp.`
 * 2. ONVIF WS-Discovery UDP multicast probe (`239.255.255.250:3702`)
 * 3. SSDP M-SEARCH UDP multicast probe (`239.255.255.250:1900`)
 */
class RemoteCameraDiscovery(
  private val context: Context,
  private val scope: CoroutineScope,
  private val dispatchers: AutopilotDispatchers,
) : AutoCloseable {

  private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
  private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

  private val _discovered = MutableStateFlow<List<DiscoveredLanCamera>>(emptyList())
  val discovered: StateFlow<List<DiscoveredLanCamera>> = _discovered.asStateFlow()

  private val _isScanning = MutableStateFlow(false)
  val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

  private val foundMap = ConcurrentHashMap<String, DiscoveredLanCamera>()
  private val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
  private var scanJob: Job? = null

  fun startDiscovery(durationMs: Long = 5500L) {
    stopDiscovery()
    foundMap.clear()
    _discovered.value = emptyList()
    _isScanning.value = true

    startNsdServiceType("_rtsp._tcp.", RemoteCameraProtocolHint.RTSP, "mDNS-RTSP")
    startNsdServiceType("_onvif._tcp.", RemoteCameraProtocolHint.RTSP, "mDNS-ONVIF")
    startNsdServiceType("_http._tcp.", RemoteCameraProtocolHint.HTTP_MJPEG, "mDNS-HTTP")

    scanJob =
      scope.launch(dispatchers.io) {
        val multicastLock =
          runCatching {
            wifiManager?.createMulticastLock("autopilot_lan_cam_scan")?.apply {
              setReferenceCounted(false)
              acquire()
            }
          }.getOrNull()
        try {
          val wsJob = launch { probeOnvifWsDiscovery() }
          val ssdpJob = launch { probeSsdp() }
          delay(durationMs)
          wsJob.cancel()
          ssdpJob.cancel()
        } finally {
          runCatching { multicastLock?.release() }
          stopNsdListeners()
          _isScanning.value = false
        }
      }
  }

  fun stopDiscovery() {
    scanJob?.cancel()
    scanJob = null
    stopNsdListeners()
    _isScanning.value = false
  }

  private fun record(cam: DiscoveredLanCamera) {
    foundMap[cam.streamUrl] = cam
    _discovered.value = foundMap.values.sortedBy { it.displayName.lowercase() }
  }

  private fun startNsdServiceType(
    serviceType: String,
    hint: RemoteCameraProtocolHint,
    sourceLabel: String,
  ) {
    val mgr = nsdManager ?: return
    val listener =
      object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) = Unit

        @Suppress("DEPRECATION")
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
          val name = serviceInfo.serviceName.orEmpty()
          // For generic _http._tcp only keep likely cameras unless explicitly RTSP/ONVIF
          val isLikelyCam =
            hint != RemoteCameraProtocolHint.HTTP_MJPEG ||
              listOf("cam", "mjpeg", "ipcam", "esp32", "axis", "stream", "video", "dvr", "nvr")
                .any { name.contains(it, ignoreCase = true) }
          if (!isLikelyCam) return

          runCatching {
            mgr.resolveService(
              serviceInfo,
              object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                  val host = resolved.host?.hostAddress ?: return
                  val port = resolved.port.takeIf { it > 0 } ?: if (hint == RemoteCameraProtocolHint.RTSP) 554 else 80
                  val url =
                    if (hint == RemoteCameraProtocolHint.RTSP) "rtsp://$host:$port/stream1"
                    else "http://$host:$port/video"
                  record(
                    DiscoveredLanCamera(
                      id = "lan_${host}_$port",
                      displayName = resolved.serviceName.ifBlank { "$sourceLabel $host" },
                      streamUrl = url,
                      host = host,
                      port = port,
                      protocolHint = hint,
                      discoveryMethod = sourceLabel,
                    )
                  )
                }
              },
            )
          }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
      }
    synchronized(activeListeners) {
      activeListeners.add(listener)
    }
    runCatching { mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
  }

  private fun stopNsdListeners() {
    val mgr = nsdManager ?: return
    val snapshot =
      synchronized(activeListeners) {
        activeListeners.toList().also { activeListeners.clear() }
      }
    snapshot.forEach { l -> runCatching { mgr.stopServiceDiscovery(l) } }
  }

  private fun probeOnvifWsDiscovery() {
    val msgId = UUID.randomUUID().toString()
    val probeXml =
      """<?xml version="1.0" encoding="utf-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
  <e:Header>
    <w:MessageID>uuid:$msgId</w:MessageID>
    <w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>
    <w:Action a:mustUnderstand="true" xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>
  </e:Header>
  <e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
</e:Envelope>"""
    var sock: DatagramSocket? = null
    try {
      sock = DatagramSocket(0).apply { soTimeout = 1400; broadcast = true }
      val payload = probeXml.toByteArray(StandardCharsets.UTF_8)
      val dst = InetAddress.getByName("239.255.255.250")
      sock.send(DatagramPacket(payload, payload.size, dst, 3702))

      val buf = ByteArray(8192)
      val pkt = DatagramPacket(buf, buf.size)
      repeat(24) {
        runCatching { sock.receive(pkt) }.onSuccess {
          val xml = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
          val senderIp = pkt.address?.hostAddress ?: return@onSuccess
          val xAddrs = extractTagValue(xml, "XAddrs")
          val firstUri = xAddrs?.split(" ")?.firstOrNull { it.startsWith("http") }
          val host = runCatching { URI(firstUri ?: "").host }.getOrNull() ?: senderIp
          record(
            DiscoveredLanCamera(
              id = "onvif_${host}_554",
              displayName = "ONVIF Cam ($host)",
              streamUrl = "rtsp://$host:554/stream1",
              host = host,
              port = 554,
              protocolHint = RemoteCameraProtocolHint.RTSP,
              discoveryMethod = "ONVIF WS-Discovery",
            )
          )
        }
      }
    } catch (_: Throwable) {
    } finally {
      runCatching { sock?.close() }
    }
  }

  private fun probeSsdp() {
    val search =
      "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n"
    var sock: DatagramSocket? = null
    try {
      sock = DatagramSocket(0).apply { soTimeout = 1200; broadcast = true }
      val payload = search.toByteArray(StandardCharsets.UTF_8)
      sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName("239.255.255.250"), 1900))
      val buf = ByteArray(4096)
      val pkt = DatagramPacket(buf, buf.size)
      repeat(24) {
        runCatching { sock.receive(pkt) }.onSuccess {
          val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
          if (!listOf("camera", "ipcam", "onvif", "mjpeg", "rtsp", "video").any { text.contains(it, ignoreCase = true) }) {
            return@onSuccess
          }
          val location =
            text.lines().firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
              ?.substringAfter(":")?.trim()
          val uri = runCatching { URI(location ?: "") }.getOrNull()
          val host = uri?.host ?: pkt.address?.hostAddress ?: return@onSuccess
          val port = uri?.port?.takeIf { it > 0 } ?: 80
          record(
            DiscoveredLanCamera(
              id = "ssdp_${host}_$port",
              displayName = "LAN Camera ($host)",
              streamUrl = "http://$host:$port/video",
              host = host,
              port = port,
              protocolHint = RemoteCameraProtocolHint.HTTP_MJPEG,
              discoveryMethod = "SSDP",
            )
          )
        }
      }
    } catch (_: Throwable) {
    } finally {
      runCatching { sock?.close() }
    }
  }

  private fun extractTagValue(xml: String, tagName: String): String? {
    val openRegex = Regex("<(?:[a-zA-Z0-9_]+:)?$tagName(?:\\s[^>]*)?>")
    val match = openRegex.find(xml) ?: return null
    val start = match.range.last + 1
    val closeRegex = Regex("</(?:[a-zA-Z0-9_]+:)?$tagName>")
    val closeMatch = closeRegex.find(xml, start) ?: return null
    return xml.substring(start, closeMatch.range.first).trim()
  }

  override fun close() = stopDiscovery()
}
