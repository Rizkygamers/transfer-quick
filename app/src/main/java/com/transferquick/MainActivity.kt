package com.transferquick

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * Transfer Quick: device-to-device file transfer over Wi-Fi Direct (no router / internet).
 * One side picks files and taps the other device; after the P2P group forms, the group owner
 * hosts a raw TCP server on PORT and the two phones stream files in a simple framed protocol.
 */
class MainActivity : Activity() {

    private enum class Role { SENDER, RECEIVER }

    private data class OutFile(val name: String, val size: Long, val uri: Uri?, val tmp: File?)
    private data class InFile(val name: String, val size: Long)

    companion object {
        private const val PORT = 8988
        private const val BUFFER = 1 shl 16
        private const val REQ_PERM_SEND = 101
        private const val REQ_PERM_RECV = 102
        private const val REQ_PICK = 201
    }

    private lateinit var p2p: WifiP2pManager
    private lateinit var wifi: WifiManager
    private var channel: WifiP2pManager.Channel? = null

    private lateinit var btnSend: TextView
    private lateinit var btnReceive: TextView
    private lateinit var btnCancel: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvDevicesLabel: TextView
    private lateinit var progress: ProgressBar
    private lateinit var listDevices: ListView
    private lateinit var adapter: DeviceAdapter

    private val main = Handler(Looper.getMainLooper())
    private val peers = ArrayList<WifiP2pDevice>()

    @Volatile private var role: Role? = null
    @Volatile private var sessionActive = false
    @Volatile private var busy = false
    @Volatile private var sessionToken = 0
    @Volatile private var selected: List<Uri> = emptyList()
    private var connectionHandled = false

    private var statusText = "Siap transfer"
    private var detailText = "Pasang aplikasi ini di kedua HP, lalu pilih Kirim atau Terima."
    private var progressPercent = -1

    private var worker: Thread? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    private var receiverRegistered = false

    private val connectTimeout = Runnable {
        if (sessionActive && busy && !connectionHandled) {
            onConnectFailed("Waktu habis menghubungkan ke perangkat")
        }
    }

    private val discoveryTick = object : Runnable {
        override fun run() {
            if (!sessionActive || busy) return
            val c = channel ?: return
            try {
                p2p.discoverPeers(c, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) {
                        if (!sessionActive || busy) return
                        if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                            detailText = "Wi-Fi Direct tidak didukung perangkat ini."
                            render()
                        }
                    }
                })
            } catch (ignored: SecurityException) {
            }
            main.postDelayed(this, 4000)
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION ->
                    if (sessionActive && role == Role.SENDER && !busy) requestPeersNow()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION ->
                    if (sessionActive && !connectionHandled && !busy) requestConnectionNow()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        btnSend = findViewById(R.id.btnSend)
        btnReceive = findViewById(R.id.btnReceive)
        btnCancel = findViewById(R.id.btnCancel)
        tvStatus = findViewById(R.id.tvStatus)
        tvDetail = findViewById(R.id.tvDetail)
        tvDevicesLabel = findViewById(R.id.tvDevicesLabel)
        progress = findViewById(R.id.progress)
        listDevices = findViewById(R.id.listDevices)

        adapter = DeviceAdapter()
        listDevices.adapter = adapter
        listDevices.setOnItemClickListener { _, _, position, _ ->
            val device = peers.getOrNull(position) ?: return@setOnItemClickListener
            if (sessionActive && !busy && role == Role.SENDER) connectTo(device)
        }
        btnSend.setOnClickListener { onSendClicked() }
        btnReceive.setOnClickListener { onReceiveClicked() }
        btnCancel.setOnClickListener { cancelSession() }

        p2p = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        channel = p2p.initialize(this, mainLooper, null)
        if (channel == null) {
            statusText = "Wi-Fi Direct tidak tersedia"
            detailText = "Perangkat ini tidak mendukung Wi-Fi Direct."
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        }
        if (sessionActive && !busy && channel != null) {
            startDiscoveryLoop()
            requestConnectionNow()
        }
    }

    override fun onPause() {
        super.onPause()
        if (receiverRegistered) {
            unregisterReceiver(p2pReceiver)
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        sessionToken++
        if (sessionActive) endSession()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- permissions & preflight

    private fun requiredPermissions(): Array<String> {
        val list = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT <= 28) list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return list.toTypedArray()
    }

    private fun missingPermissions(): Array<String> =
        requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()

    private fun preflight(): Boolean {
        if (channel == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            statusText = "Wi-Fi Direct tidak tersedia"
            detailText = "Perangkat ini tidak mendukung Wi-Fi Direct."
            render()
            return false
        }
        if (!wifi.isWifiEnabled) {
            statusText = "Wi-Fi belum aktif"
            detailText = "Aktifkan Wi-Fi terlebih dahulu, lalu coba lagi."
            render()
            try {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } catch (ignored: Exception) {
            }
            return false
        }
        if (Build.VERSION.SDK_INT < 33 && !isLocationOn()) {
            statusText = "Lokasi (GPS) belum aktif"
            detailText = "Di Android 12 ke bawah, Wi-Fi Direct butuh layanan lokasi aktif. Aktifkan lalu coba lagi."
            render()
            try {
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            } catch (ignored: Exception) {
            }
            return false
        }
        return true
    }

    private fun isLocationOn(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= 28) {
            lm.isLocationEnabled
        } else {
            Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF
        }
    }

    private fun showPermissionDenied() {
        statusText = "Izin diperlukan"
        detailText = "Transfer Quick butuh izin Perangkat di sekitar (Wi-Fi) untuk Wi-Fi Direct. Berikan izin lewat Setelan Aplikasi."
        render()
        toast("Izin diperlukan untuk Wi-Fi Direct")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQ_PERM_SEND -> if (granted) launchPicker() else showPermissionDenied()
            REQ_PERM_RECV -> if (granted) startSession(Role.RECEIVER) else showPermissionDenied()
        }
    }

    // ---------------------------------------------------------------- user actions

    private fun onSendClicked() {
        if (sessionActive || !preflight()) return
        val miss = missingPermissions()
        if (miss.isNotEmpty()) {
            requestPermissions(miss, REQ_PERM_SEND)
            return
        }
        launchPicker()
    }

    private fun onReceiveClicked() {
        if (sessionActive || !preflight()) return
        val miss = missingPermissions()
        if (miss.isNotEmpty()) {
            requestPermissions(miss, REQ_PERM_RECV)
            return
        }
        startSession(Role.RECEIVER)
    }

    private fun launchPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, REQ_PICK)
        } catch (ignored: Exception) {
            toast("Tidak ada aplikasi pengelola file")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        selected = uris
        startSession(Role.SENDER)
    }

    private fun startSession(newRole: Role) {
        if (channel == null) return
        sessionToken++
        role = newRole
        sessionActive = true
        busy = false
        connectionHandled = false
        progressPercent = -1
        peers.clear()
        adapter.notifyDataSetChanged()
        if (newRole == Role.SENDER) {
            statusText = "Mencari perangkat..."
            detailText = "Pastikan HP tujuan membuka Transfer Quick lalu menekan \"Terima File\"."
        } else {
            statusText = "Menunggu pengirim..."
            detailText = "Minta pengirim memilih HP Anda dari daftar perangkat. Jangan tutup aplikasi ini."
        }
        render()
        startDiscoveryLoop()
    }

    private fun cancelSession() {
        if (!sessionActive) return
        sessionToken++
        endSession()
        statusText = "Dibatalkan"
        detailText = "Pilih Kirim atau Terima untuk memulai lagi."
        progressPercent = -1
        render()
    }

    /** Main thread only. */
    private fun endSession() {
        main.removeCallbacks(connectTimeout)
        sessionActive = false
        busy = false
        role = null
        connectionHandled = false
        selected = emptyList()
        stopDiscoveryLoop()
        closeQuietly(socket)
        socket = null
        closeQuietly(serverSocket)
        serverSocket = null
        worker?.interrupt()
        worker = null
        peers.clear()
        adapter.notifyDataSetChanged()
        val c = channel
        if (c != null) {
            try {
                p2p.removeGroup(c, null)
            } catch (ignored: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- Wi-Fi Direct

    private fun startDiscoveryLoop() {
        main.removeCallbacks(discoveryTick)
        main.post(discoveryTick)
    }

    private fun stopDiscoveryLoop() {
        main.removeCallbacks(discoveryTick)
    }

    private fun requestPeersNow() {
        val c = channel ?: return
        try {
            p2p.requestPeers(c) { list ->
                if (!sessionActive || busy) return@requestPeers
                peers.clear()
                list?.deviceList
                    ?.filter { it.status == WifiP2pDevice.AVAILABLE }
                    ?.sortedBy { it.deviceName }
                    ?.let { peers.addAll(it) }
                adapter.notifyDataSetChanged()
                if (peers.isNotEmpty()) {
                    detailText = "${peers.size} perangkat ditemukan — ketuk nama perangkat untuk mengirim."
                }
                render()
            }
        } catch (ignored: SecurityException) {
        }
    }

    private fun connectTo(device: WifiP2pDevice) {
        val c = channel ?: return
        stopDiscoveryLoop()
        busy = true
        connectionHandled = false
        progressPercent = -1
        statusText = "Menghubungkan ke ${device.deviceName.ifBlank { "perangkat" }}..."
        detailText = "Menyiapkan koneksi Wi-Fi Direct..."
        render()
        main.removeCallbacks(connectTimeout)
        main.postDelayed(connectTimeout, 25000)
        try {
            p2p.stopPeerDiscovery(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = doConnect(device, 0)
                override fun onFailure(reason: Int) = doConnect(device, 0)
            })
        } catch (ignored: SecurityException) {
            onConnectFailed("Izin Wi-Fi Direct ditolak")
        }
    }

    private fun doConnect(device: WifiP2pDevice, attempt: Int) {
        val c = channel ?: return
        try {
            val config = WifiP2pConfig().apply {
                deviceAddress = device.deviceAddress
                wps.setup = WpsInfo.PBC
                groupOwnerIntent = 0
            }
            p2p.connect(c, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {
                    main.post {
                        if (!sessionActive || !busy) return@post
                        if (reason == WifiP2pManager.BUSY && attempt < 2) {
                            doConnect(device, attempt + 1)
                        } else {
                            onConnectFailed("Gagal terhubung (kode $reason)")
                        }
                    }
                }
            })
        } catch (ignored: SecurityException) {
            onConnectFailed("Izin Wi-Fi Direct ditolak")
        }
    }

    private fun onConnectFailed(message: String) {
        if (!sessionActive) return
        main.removeCallbacks(connectTimeout)
        busy = false
        connectionHandled = false
        progressPercent = -1
        statusText = "Koneksi gagal"
        detailText = "$message — coba ketuk perangkat lagi."
        val c = channel
        if (c != null) {
            try {
                p2p.removeGroup(c, null)
            } catch (ignored: Exception) {
            }
        }
        render()
        startDiscoveryLoop()
    }

    private fun requestConnectionNow() {
        val c = channel ?: return
        try {
            p2p.requestConnectionInfo(c) { info ->
                if (!sessionActive || connectionHandled || info == null || !info.groupFormed) {
                    return@requestConnectionInfo
                }
                connectionHandled = true
                main.removeCallbacks(connectTimeout)
                busy = true
                progressPercent = -1
                statusText = "Terhubung — menyiapkan transfer..."
                detailText = "Membuka jalur data langsung antar HP."
                render()
                stopDiscoveryLoop()
                if (info.isGroupOwner) {
                    startServer()
                } else {
                    val host = info.groupOwnerAddress?.hostAddress
                    if (host.isNullOrBlank()) {
                        failSession(sessionToken, "Alamat perangkat tidak ditemukan.")
                    } else {
                        startClient(host)
                    }
                }
            }
        } catch (ignored: SecurityException) {
        }
    }

    // ---------------------------------------------------------------- TCP transport

    private fun runWorker(token: Int, block: () -> Unit) {
        worker?.interrupt()
        worker = Thread({
            try {
                block()
            } catch (ignored: InterruptedException) {
            }
        }, "transfer-worker").also { it.start() }
    }

    private fun startServer() {
        val token = sessionToken
        runWorker(token) {
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                serverSocket = ss
                ss.soTimeout = 10000
                val deadline = SystemClock.elapsedRealtime() + 60000
                var accepted: Socket? = null
                while (accepted == null && token == sessionToken && SystemClock.elapsedRealtime() < deadline) {
                    try {
                        accepted = ss.accept()
                    } catch (ignored: SocketTimeoutException) {
                    }
                }
                if (accepted == null) {
                    failSession(token, "Waktu habis menunggu koneksi perangkat lawan.")
                    return@runWorker
                }
                socket = accepted
                onSocketReady(token, accepted)
            } catch (e: Exception) {
                failSession(token, "Koneksi gagal: ${e.message ?: "tidak diketahui"}")
            } finally {
                closeQuietly(ss)
            }
        }
    }

    private fun startClient(host: String) {
        val token = sessionToken
        runWorker(token) {
            var connected: Socket? = null
            val deadline = SystemClock.elapsedRealtime() + 45000
            while (connected == null && token == sessionToken && SystemClock.elapsedRealtime() < deadline) {
                var candidate: Socket? = null
                try {
                    candidate = Socket()
                    candidate.connect(InetSocketAddress(host, PORT), 2500)
                    connected = candidate
                } catch (ignored: Exception) {
                    closeQuietly(candidate)
                    try {
                        Thread.sleep(400)
                    } catch (ignored: InterruptedException) {
                        return@runWorker
                    }
                }
            }
            if (connected == null) {
                failSession(token, "Tidak bisa terhubung ke perangkat lawan.")
                return@runWorker
            }
            socket = connected
            onSocketReady(token, connected)
        }
    }

    private fun onSocketReady(token: Int, s: Socket) {
        if (token != sessionToken) {
            closeQuietly(s)
            return
        }
        when (role) {
            Role.SENDER -> sendFiles(token, s)
            Role.RECEIVER -> receiveFiles(token, s)
            null -> closeQuietly(s)
        }
    }

    private fun metaOf(uri: Uri): OutFile {
        var name = "file_${System.currentTimeMillis()}"
        var size = -1L
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni) ?: name
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (ignored: Exception) {
        }
        if (size < 0) {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) size = afd.length
                }
            } catch (ignored: Exception) {
            }
        }
        var tmp: File? = null
        if (size < 0) {
            // Provider tidak melaporkan ukuran: salin dulu ke cache agar ukurannya diketahui.
            val f = File(cacheDir, "spool_${System.nanoTime()}")
            val opened = contentResolver.openInputStream(uri)?.use { ins ->
                f.outputStream().use { ins.copyTo(it) }
                true
            } ?: false
            if (!opened) throw IOException("Tidak bisa membaca $name")
            tmp = f
            size = f.length()
        }
        if (name.isBlank()) name = "file"
        return OutFile(name, size, uri, tmp)
    }

    private fun sendFiles(token: Int, s: Socket) {
        val tmpFiles = ArrayList<File>()
        try {
            val uris = selected
            if (uris.isEmpty()) {
                failSession(token, "Tidak ada file yang dipilih.")
                return
            }
            val files = uris.map { uri ->
                metaOf(uri).also { m -> m.tmp?.let { tmpFiles.add(it) } }
            }
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), BUFFER))
            out.writeInt(files.size)
            var total = 0L
            for (f in files) {
                out.writeUTF(f.name)
                out.writeLong(f.size)
                total += f.size
            }
            out.flush()

            val started = SystemClock.elapsedRealtime()
            var sent = 0L
            var lastPost = 0L
            for ((idx, f) in files.withIndex()) {
                if (token != sessionToken) throw IOException("Dibatalkan")
                val input = if (f.tmp != null) FileInputStream(f.tmp) else contentResolver.openInputStream(f.uri!!)
                if (input == null) throw IOException("Tidak bisa membuka ${f.name}")
                input.use { ins ->
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        if (token != sessionToken) throw IOException("Dibatalkan")
                        val r = ins.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        sent += r
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPost >= 120) {
                            lastPost = now
                            postProgress(token, sent, total, started, idx, files.size, f.name, true)
                        }
                    }
                }
            }
            out.flush()
            postProgress(token, total, total, started, files.size - 1, files.size, "", true, doneAll = true)
            succeedSession(token, "${files.size} file terkirim ke perangkat tujuan.")
        } catch (e: Exception) {
            failSession(token, "Gagal mengirim: ${e.message ?: "koneksi terputus"}")
        } finally {
            closeQuietly(s)
            for (f in tmpFiles) f.delete()
        }
    }

    private fun receiveFiles(token: Int, s: Socket) {
        try {
            s.soTimeout = 60000
            val input = DataInputStream(BufferedInputStream(s.getInputStream(), BUFFER))
            val count = input.readInt()
            if (count <= 0 || count > 10000) throw IOException("Data tidak valid")
            val files = ArrayList<InFile>(count)
            var total = 0L
            repeat(count) {
                val name = input.readUTF()
                val size = input.readLong()
                if (size < 0) throw IOException("Ukuran file tidak valid")
                files.add(InFile(name, size))
                total += size
            }

            val started = SystemClock.elapsedRealtime()
            var got = 0L
            var lastPost = 0L
            for ((idx, f) in files.withIndex()) {
                if (token != sessionToken) throw IOException("Dibatalkan")
                val sink = TransferStore.openSink(this, f.name)
                var ok = false
                try {
                    val buf = ByteArray(BUFFER)
                    var remaining = f.size
                    while (remaining > 0) {
                        if (token != sessionToken) throw IOException("Dibatalkan")
                        val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (r < 0) throw IOException("Koneksi terputus")
                        sink.stream.write(buf, 0, r)
                        remaining -= r
                        got += r
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPost >= 120) {
                            lastPost = now
                            postProgress(token, got, total, started, idx, count, f.name, false)
                        }
                    }
                    sink.commit()
                    ok = true
                } finally {
                    if (!ok) sink.abort()
                }
            }
            postProgress(token, total, total, started, count - 1, count, "", false, doneAll = true)
            succeedSession(token, "$count file diterima • tersimpan di Download/Transfer Quick")
        } catch (e: Exception) {
            failSession(token, "Gagal menerima: ${e.message ?: "koneksi terputus"}")
        } finally {
            closeQuietly(s)
        }
    }

    private fun postProgress(
        token: Int,
        done: Long,
        total: Long,
        startedMs: Long,
        index: Int,
        count: Int,
        name: String,
        sending: Boolean,
        doneAll: Boolean = false,
    ) {
        val elapsed = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1)
        val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 100
        val speed = done * 1000.0 / elapsed
        val label = if (sending) "Mengirim" else "Menerima"
        val detail = buildString {
            if (doneAll) {
                append("$label $count file selesai")
            } else {
                append("${index + 1}/$count")
                if (name.isNotBlank()) append(" • ${name.take(34)}")
            }
            append(" • $pct% • ${fmtSpeed(speed)}")
        }
        main.post {
            if (token != sessionToken) return@post
            progressPercent = pct
            statusText = if (sending) "Mengirim file..." else "Menerima file..."
            detailText = detail
            render()
        }
    }

    private fun fmtSpeed(bytesPerSec: Double): String = when {
        bytesPerSec >= 1_000_000 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_000_000)
        bytesPerSec >= 1_000 -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1_000)
        else -> "${bytesPerSec.toInt()} B/s"
    }

    private fun succeedSession(token: Int, detail: String) {
        main.post {
            if (token != sessionToken) return@post
            endSession()
            statusText = "Selesai ✓"
            detailText = detail
            progressPercent = -1
            render()
        }
    }

    private fun failSession(token: Int, detail: String) {
        main.post {
            if (token != sessionToken) return@post
            endSession()
            statusText = "Transfer gagal"
            detailText = "$detail Coba lagi."
            progressPercent = -1
            render()
        }
    }

    // ---------------------------------------------------------------- UI

    private fun render() {
        btnSend.isEnabled = !sessionActive
        btnReceive.isEnabled = !sessionActive
        btnSend.alpha = if (sessionActive) 0.45f else 1f
        btnReceive.alpha = if (sessionActive) 0.45f else 1f

        btnCancel.visibility = if (sessionActive) View.VISIBLE else View.GONE
        tvStatus.text = statusText
        tvDetail.text = detailText

        val showList = sessionActive && role == Role.SENDER && !busy
        tvDevicesLabel.visibility = if (showList) View.VISIBLE else View.GONE
        listDevices.visibility = if (showList && peers.isNotEmpty()) View.VISIBLE else View.GONE

        if (busy) {
            progress.visibility = View.VISIBLE
            if (progressPercent < 0) {
                progress.isIndeterminate = true
            } else {
                progress.isIndeterminate = false
                progress.progress = progressPercent
            }
        } else {
            progress.visibility = View.GONE
        }
    }

    private inner class DeviceAdapter : BaseAdapter() {
        override fun getCount(): Int = peers.size
        override fun getItem(position: Int): Any = peers[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_device, parent, false)
            val device = peers[position]
            view.findViewById<TextView>(R.id.tvName).text = device.deviceName.ifBlank { "Perangkat Android" }
            return view
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (ignored: Exception) {
        }
    }
}
