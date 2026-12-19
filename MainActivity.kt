package com.taskreminder.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var btAdapter: BluetoothAdapter? = null
    private var serverSocket: BluetoothServerSocket? = null
    private var activeSocket: BluetoothSocket? = null
    private var writer: OutputStreamWriter? = null

    private var voiceServerSocket: BluetoothServerSocket? = null
    private var voiceSocket: BluetoothSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val inVoiceCall = AtomicBoolean(false)
    private val micMuted = AtomicBoolean(false)
    private var lastConnectedAddress: String = ""

    // Wi-Fi / Hotspot LAN auto-discovery + TCP chat/signaling
    private val LAN_UDP_PORT = 45678
    private val LAN_TCP_PORT = 45679
    private var lanUdpSocket: DatagramSocket? = null
    private var lanServerSocket: ServerSocket? = null
    private var lanClientSocket: Socket? = null
    private var lanWriter: OutputStreamWriter? = null
    private var myLanName: String = "جهاز أندرويد"
    private val foundLanDevices = linkedMapOf<String, String>() // ip -> name
    private val lanRunning = AtomicBoolean(true)

    private val executor = Executors.newCachedThreadPool()

    private val appUuid: UUID = UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a66")
    private val voiceUuid: UUID = UUID.fromString("fa87c0d0-afac-11de-8a39-0800200c9a77")
    private val foundDevices = linkedMapOf<String, String>() // address -> name

    private val REQ_PERMS = 101
    private val REQ_ENABLE_BT = 102
    private val REQ_DISCOVERABLE = 103

    private val discoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothDevice.ACTION_FOUND) {
                val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                device?.let {
                    val name = it.name ?: "جهاز بلوتوث"
                    foundDevices[it.address] = name
                    pushDevicesToWeb()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        btAdapter = btManager.adapter
        myLanName = Build.MODEL ?: "جهاز أندرويد"

        webView = WebView(this)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = true

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                runOnUiThread {
                    request?.grant(request.resources)
                }
            }
        }
        webView.addJavascriptInterface(BluetoothBridge(), "AndroidBT")
        webView.addJavascriptInterface(LanBridge(), "AndroidLAN")
        setContentView(webView)

        registerReceiver(discoveryReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND))
        startLanServers()
        requestNeededPermissions()
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun getLocalIpAddresses(): Set<String> {
        val ips = mutableSetOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (!a.isLoopbackAddress && a is Inet4Address) {
                        a.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        } catch (_: Exception) { }
        return ips
    }

    private fun startLanServers() {
        // UDP discovery listener (works on Wi-Fi, Router, and Hotspot!)
        executor.execute {
            try {
                val sock = DatagramSocket(LAN_UDP_PORT).apply { broadcast = true }
                lanUdpSocket = sock
                val buf = ByteArray(1024)
                while (lanRunning.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val senderIp = pkt.address.hostAddress ?: continue
                    if (getLocalIpAddresses().contains(senderIp)) continue

                    if (msg.startsWith("TR_PING:")) {
                        val remoteName = msg.removePrefix("TR_PING:").ifBlank { "جهاز على الواي فاي" }
                        foundLanDevices[senderIp] = remoteName
                        pushLanDevicesToWeb()
                        val pong = "TR_PONG:$myLanName".toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(pong, pong.size, pkt.address, LAN_UDP_PORT))
                    } else if (msg.startsWith("TR_PONG:")) {
                        val remoteName = msg.removePrefix("TR_PONG:").ifBlank { "جهاز على الواي فاي" }
                        foundLanDevices[senderIp] = remoteName
                        pushLanDevicesToWeb()
                    }
                }
            } catch (_: Exception) { }
        }

        // TCP LAN server for incoming messages
        executor.execute {
            try {
                val srv = ServerSocket(LAN_TCP_PORT)
                lanServerSocket = srv
                while (lanRunning.get()) {
                    val client = srv.accept()
                    handleLanSocket(client)
                }
            } catch (_: Exception) { }
        }
    }

    private fun handleLanSocket(socket: Socket) {
        try {
            lanClientSocket?.close()
            lanClientSocket = socket
            lanWriter = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            emitJs("if(window.onAndroidLANStatus) window.onAndroidLANStatus('connected');")
            while (lanRunning.get()) {
                val line = reader.readLine() ?: break
                val escaped = JSONObject.quote(line)
                emitJs("if(window.onAndroidLANMessage) window.onAndroidLANMessage($escaped);")
            }
        } catch (_: Exception) {
            emitJs("if(window.onAndroidLANStatus) window.onAndroidLANStatus('disconnected');")
        }
    }

    private fun pushLanDevicesToWeb() {
        val arr = JSONArray()
        for ((ip, name) in foundLanDevices) {
            arr.put(JSONObject().put("ip", ip).put("name", name))
        }
        val json = JSONObject.quote(arr.toString())
        emitJs("if(window.onAndroidLANDevices) window.onAndroidLANDevices(JSON.parse($json));")
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        perms += Manifest.permission.RECORD_AUDIO
        perms += Manifest.permission.CAMERA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = perms.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
        } else {
            ensureBluetoothEnabledAndStartServers()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            ensureBluetoothEnabledAndStartServers()
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureBluetoothEnabledAndStartServers() {
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled) {
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('bt_disabled');")
            val enableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            startActivityForResult(enableIntent, REQ_ENABLE_BT)
        } else {
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('bt_enabled');")
            startRfcommServers()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT) {
            if (resultCode == Activity.RESULT_OK) {
                emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('bt_enabled');")
                startRfcommServers()
            } else {
                emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('bt_disabled');")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRfcommServers() {
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled) return

        if (serverSocket == null) {
            executor.execute {
                try {
                    serverSocket = adapter.listenUsingRfcommWithServiceRecord("TaskReminderBT", appUuid)
                    while (true) {
                        val socket = serverSocket?.accept() ?: break
                        handleConnectedSocket(socket)
                    }
                } catch (_: Exception) {
                    serverSocket = null
                }
            }
        }

        if (voiceServerSocket == null) {
            executor.execute {
                try {
                    voiceServerSocket = adapter.listenUsingRfcommWithServiceRecord("TaskReminderVoiceBT", voiceUuid)
                    while (true) {
                        val socket = voiceServerSocket?.accept() ?: break
                        handleVoiceSocket(socket)
                    }
                } catch (_: Exception) {
                    voiceServerSocket = null
                }
            }
        }
    }

    private fun handleConnectedSocket(socket: BluetoothSocket) {
        try {
            activeSocket?.close()
            activeSocket = socket
            lastConnectedAddress = socket.remoteDevice?.address ?: lastConnectedAddress
            writer = OutputStreamWriter(socket.outputStream, Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('connected');")
            while (true) {
                val line = reader.readLine() ?: break
                val escaped = JSONObject.quote(line)
                emitJs("if(window.onAndroidBTMessage) window.onAndroidBTMessage($escaped);")
            }
        } catch (_: Exception) {
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('disconnected');")
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleVoiceSocket(socket: BluetoothSocket) {
        stopVoiceStreaming()
        try {
            voiceSocket = socket
            inVoiceCall.set(true)
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('voice_connected');")

            val sampleRate = 8000
            val minRecBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val minPlayBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minRecBuf, 1024)
            )
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minPlayBuf, 1024))
                .build()

            audioRecord?.startRecording()
            audioTrack?.play()

            val outStream = socket.outputStream
            val inStream = socket.inputStream

            executor.execute {
                val buf = ByteArray(1024)
                val silent = ByteArray(1024)
                try {
                    while (inVoiceCall.get()) {
                        val read = audioRecord?.read(buf, 0, buf.size) ?: 0
                        if (read > 0) {
                            outStream.write(if (micMuted.get()) silent else buf, 0, read)
                            outStream.flush()
                        }
                    }
                } catch (_: Exception) {
                    stopVoiceStreaming()
                }
            }

            val rxBuf = ByteArray(1024)
            while (inVoiceCall.get()) {
                val n = inStream.read(rxBuf)
                if (n <= 0) break
                audioTrack?.write(rxBuf, 0, n)
            }
        } catch (_: Exception) {
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('voice_error');")
        } finally {
            stopVoiceStreaming()
        }
    }

    private fun stopVoiceStreaming() {
        inVoiceCall.set(false)
        try { audioRecord?.stop() } catch (_: Exception) { }
        try { audioRecord?.release() } catch (_: Exception) { }
        audioRecord = null
        try { audioTrack?.stop() } catch (_: Exception) { }
        try { audioTrack?.release() } catch (_: Exception) { }
        audioTrack = null
        try { voiceSocket?.close() } catch (_: Exception) { }
        voiceSocket = null
    }

    private fun pushDevicesToWeb() {
        val arr = JSONArray()
        for ((addr, name) in foundDevices) {
            arr.put(JSONObject().put("address", addr).put("name", name))
        }
        val json = JSONObject.quote(arr.toString())
        emitJs("if(window.onAndroidBTDevices) window.onAndroidBTDevices(JSON.parse($json));")
    }

    private fun emitJs(code: String) {
        runOnUiThread {
            webView.evaluateJavascript(code, null)
        }
    }

    inner class LanBridge {
        @JavascriptInterface
        fun startScan(deviceName: String) {
            if (deviceName.isNotBlank()) myLanName = deviceName
            foundLanDevices.clear()
            pushLanDevicesToWeb()
            executor.execute {
                try {
                    val data = "TR_PING:$myLanName".toByteArray(Charsets.UTF_8)
                    val sock = DatagramSocket().apply { broadcast = true }
                    sock.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), LAN_UDP_PORT))
                    // Also send to subnet broadcast for hotspots
                    for (ip in getLocalIpAddresses()) {
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            val bcast = "${parts[0]}.${parts[1]}.${parts[2]}.255"
                            try {
                                sock.send(DatagramPacket(data, data.size, InetAddress.getByName(bcast), LAN_UDP_PORT))
                            } catch (_: Exception) { }
                        }
                    }
                    sock.close()
                } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun connect(ip: String) {
            executor.execute {
                try {
                    val sock = Socket(ip, LAN_TCP_PORT)
                    handleLanSocket(sock)
                } catch (_: Exception) {
                    emitJs("if(window.onAndroidLANStatus) window.onAndroidLANStatus('error');")
                }
            }
        }

        @JavascriptInterface
        fun send(message: String) {
            executor.execute {
                try {
                    lanWriter?.apply {
                        write(message.replace("\n", " ") + "\n")
                        flush()
                    }
                } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun disconnect() {
            try { lanClientSocket?.close() } catch (_: Exception) { }
            lanClientSocket = null
            lanWriter = null
            emitJs("if(window.onAndroidLANStatus) window.onAndroidLANStatus('disconnected');")
        }
    }

    inner class BluetoothBridge {
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun enableBluetooth() {
            runOnUiThread {
                val adapter = btAdapter ?: return@runOnUiThread
                if (!adapter.isEnabled) {
                    startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
                } else {
                    emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('bt_enabled');")
                    startRfcommServers()
                }
            }
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun makeDiscoverable() {
            runOnUiThread {
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                startActivityForResult(intent, REQ_DISCOVERABLE)
            }
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun startScan() {
            val adapter = btAdapter ?: return
            if (!adapter.isEnabled) {
                enableBluetooth()
                return
            }
            foundDevices.clear()
            adapter.bondedDevices?.forEach { dev ->
                foundDevices[dev.address] = dev.name ?: "جهاز مقترن"
            }
            pushDevicesToWeb()
            if (adapter.isDiscovering) adapter.cancelDiscovery()
            adapter.startDiscovery()
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun connect(address: String) {
            val adapter = btAdapter ?: return
            executor.execute {
                try {
                    adapter.cancelDiscovery()
                    val device = adapter.getRemoteDevice(address)
                    val socket = device.createRfcommSocketToServiceRecord(appUuid)
                    socket.connect()
                    handleConnectedSocket(socket)
                } catch (_: Exception) {
                    emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('error');")
                }
            }
        }

        @JavascriptInterface
        fun send(message: String) {
            executor.execute {
                try {
                    writer?.apply {
                        write(message.replace("\n", " ") + "\n")
                        flush()
                    }
                } catch (_: Exception) { }
            }
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun startVoiceCall(address: String) {
            val adapter = btAdapter ?: return
            val targetAddr = if (address.isNotBlank()) address else lastConnectedAddress
            if (targetAddr.isBlank()) {
                emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('voice_error');")
                return
            }
            executor.execute {
                try {
                    adapter.cancelDiscovery()
                    val device = adapter.getRemoteDevice(targetAddr)
                    val socket = device.createRfcommSocketToServiceRecord(voiceUuid)
                    socket.connect()
                    handleVoiceSocket(socket)
                } catch (_: Exception) {
                    emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('voice_error');")
                }
            }
        }

        @JavascriptInterface
        fun stopVoiceCall() {
            stopVoiceStreaming()
        }

        @JavascriptInterface
        fun setMicMuted(muted: Boolean) {
            micMuted.set(muted)
        }

        @JavascriptInterface
        fun disconnect() {
            stopVoiceStreaming()
            try { activeSocket?.close() } catch (_: Exception) { }
            activeSocket = null
            writer = null
            emitJs("if(window.onAndroidBTStatus) window.onAndroidBTStatus('disconnected');")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        lanRunning.set(false)
        stopVoiceStreaming()
        try { unregisterReceiver(discoveryReceiver) } catch (_: Exception) { }
        try { activeSocket?.close() } catch (_: Exception) { }
        try { serverSocket?.close() } catch (_: Exception) { }
        try { voiceServerSocket?.close() } catch (_: Exception) { }
        try { lanUdpSocket?.close() } catch (_: Exception) { }
        try { lanClientSocket?.close() } catch (_: Exception) { }
        try { lanServerSocket?.close() } catch (_: Exception) { }
    }
}
