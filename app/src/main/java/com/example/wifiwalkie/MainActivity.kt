package com.example.wifiwalkie

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var etMyName: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnHost: Button
    private lateinit var etHostIp: EditText
    private lateinit var btnJoin: Button
    private lateinit var btnStop: Button
    private lateinit var lvUsers: ListView
    private lateinit var btnTalk: Button

    @Volatile
    private var isRunning = false
    @Volatile
    private var isHost = false
    @Volatile
    private var isTalking = false
    @Volatile
    private var hostTalkLevel = 0
    @Volatile
    private var hostLastTalk = 0L

    private var socket: DatagramSocket? = null
    private var hostAddress: InetAddress? = null
    private var audioTrack: AudioTrack? = null

    data class ClientInfo(
        var name: String,
        val address: InetAddress,
        val port: Int,
        var lastSeen: Long,
        var isOnline: Boolean = true,
        var talkLevel: Int = 0,
        var lastTalk: Long = 0L
    )

    data class UserRow(
        val name: String,
        val isOnline: Boolean,
        val talkLevel: Int
    )

    private val clients = ConcurrentHashMap<String, ClientInfo>()
    private val userRows = mutableListOf<UserRow>()
    private lateinit var usersAdapter: ArrayAdapter<UserRow>

    companion object {
        private const val PORT = 50005
        private const val SAMPLE_RATE = 16000
        private const val REQUEST_AUDIO = 200

        private const val TYPE_AUDIO: Byte = 1
        private const val TYPE_HELLO: Byte = 2
        private const val TYPE_WELCOME: Byte = 3
        private const val TYPE_LIST: Byte = 4
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etMyName = findViewById(R.id.etMyName)
        tvStatus = findViewById(R.id.tvStatus)
        btnHost = findViewById(R.id.btnHost)
        etHostIp = findViewById(R.id.etHostIp)
        btnJoin = findViewById(R.id.btnJoin)
        btnStop = findViewById(R.id.btnStop)
        lvUsers = findViewById(R.id.lvUsers)
        btnTalk = findViewById(R.id.btnTalk)

        etMyName.setText(Build.MODEL ?: "هاتف")
        setTalkButtonColor("#424242")
        setupUsersList()
        detectGatewayIp()
        setupButtons()
        checkAudioPermission()
    }

    private fun setupUsersList() {
        usersAdapter = object : ArrayAdapter<UserRow>(this, android.R.layout.simple_list_item_1, userRows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val item = userRows[position]
                val dot = if (item.isOnline) "🟢" else "⚫"
                val bars = when (item.talkLevel) {
                    1 -> "   ▂"
                    2 -> "   ▂▄"
                    3 -> "   ▂▄▆"
                    4 -> "   ▂▄▆█"
                    else -> ""
                }

                if (!item.isOnline) {
                    tv.text = "$dot  ${item.name} (منقطع)"
                    tv.setTextColor(Color.parseColor("#888888"))
                } else if (item.talkLevel > 0) {
                    tv.text = "$dot  ${item.name}  $bars"
                    tv.setTextColor(Color.parseColor("#00E676"))
                } else {
                    tv.text = "$dot  ${item.name}"
                    tv.setTextColor(Color.WHITE)
                }
                tv.textSize = 16f
                tv.setPadding(20, 18, 20, 18)
                return tv
            }
        }
        lvUsers.adapter = usersAdapter
    }

    private fun getMyName(): String {
        val raw = etMyName.text.toString().trim()
            .replace("|", " ")
            .replace("\n", " ")
        return if (raw.isNotEmpty()) raw else (Build.MODEL ?: "مستخدم")
    }

    private fun setTalkButtonColor(hex: String) {
        val shape = GradientDrawable()
        shape.shape = GradientDrawable.OVAL
        shape.setColor(Color.parseColor(hex))
        btnTalk.background = shape
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAudioPermission() {
        if (!hasAudioPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_AUDIO
            )
        }
    }

    private fun detectGatewayIp() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return
            val lp = cm.getLinkProperties(network) ?: return
            val gateway = lp.routes
                .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
                ?.gateway?.hostAddress
            if (!gateway.isNullOrBlank()) {
                etHostIp.setText(gateway)
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupButtons() {
        btnHost.setOnClickListener {
            if (!hasAudioPermission()) {
                checkAudioPermission()
                return@setOnClickListener
            }
            startHost()
        }

        btnJoin.setOnClickListener {
            if (!hasAudioPermission()) {
                checkAudioPermission()
                return@setOnClickListener
            }
            val ip = etHostIp.text.toString().trim()
            if (ip.isEmpty()) {
                Toast.makeText(this, "أدخل عنوان IP الخاص بالمضيف", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startClient(ip)
        }

        btnStop.setOnClickListener {
            stopAll()
        }

        btnTalk.setOnTouchListener { _, event ->
            if (!btnTalk.isEnabled) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startTalking()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopTalking()
                    true
                }
                else -> false
            }
        }
    }

    private fun initAudioTrack() {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (audioTrack?.state == AudioTrack.STATE_INITIALIZED) {
            audioTrack?.play()
        }
    }

    private fun startHost() {
        stopAll()
        isRunning = true
        isHost = true
        clients.clear()

        setUiActive(true)
        updateStatus("وضع المضيف نشط — بانتظار اتصال البقية", "#66BB6A")
        btnTalk.isEnabled = true
        setTalkButtonColor("#2E7D32")

        // خيط دوري لتحديث قائمة المتصلين وإرسالها للجميع كل 300 مللي ثانية
        Thread {
            while (isRunning && isHost) {
                try {
                    val now = System.currentTimeMillis()
                    if (now - hostLastTalk > 450) hostTalkLevel = 0

                    val listBuilder = StringBuilder()
                    val rows = mutableListOf<UserRow>()

                    val hostDisplay = "${getMyName()} (المضيف)"
                    rows.add(UserRow(hostDisplay, true, hostTalkLevel))
                    listBuilder.append("$hostDisplay|1|$hostTalkLevel\n")

                    clients.values.forEach { c ->
                        if (now - c.lastSeen > 6000) {
                            c.isOnline = false
                            c.talkLevel = 0
                        }
                        if (now - c.lastTalk > 450) {
                            c.talkLevel = 0
                        }
                        rows.add(UserRow(c.name, c.isOnline, c.talkLevel))
                        val onlineFlag = if (c.isOnline) "1" else "0"
                        listBuilder.append("${c.name}|$onlineFlag|${c.talkLevel}\n")
                    }

                    runOnUiThread {
                        userRows.clear()
                        userRows.addAll(rows)
                        usersAdapter.notifyDataSetChanged()
                    }

                    val listBytes = listBuilder.toString().toByteArray(Charsets.UTF_8)
                    val packetData = ByteArray(1 + listBytes.size)
                    packetData[0] = TYPE_LIST
                    System.arraycopy(listBytes, 0, packetData, 1, listBytes.size)

                    clients.values.forEach { c ->
                        if (c.isOnline) {
                            try {
                                val p = DatagramPacket(packetData, packetData.size, c.address, c.port)
                                socket?.send(p)
                            } catch (_: Exception) {
                            }
                        }
                    }

                    Thread.sleep(300)
                } catch (_: Exception) {
                }
            }
        }.start()

        // خيط استقبال البيانات على المضيف
        Thread {
            try {
                initAudioTrack()
                socket = DatagramSocket(PORT)
                val buf = ByteArray(2048)

                while (isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket?.receive(packet) ?: break
                    val len = packet.length
                    if (len <= 0) continue

                    val now = System.currentTimeMillis()
                    val type = buf[0]

                    if (type == TYPE_HELLO) {
                        val name = if (len > 1) String(buf, 1, len - 1, Charsets.UTF_8) else "جهاز"
                        val key = name
                        val existing = clients[key]
                        if (existing != null) {
                            clients[key] = existing.copy(
                                address = packet.address,
                                port = packet.port,
                                lastSeen = now,
                                isOnline = true
                            )
                        } else {
                            clients[key] = ClientInfo(name, packet.address, packet.port, now, true)
                        }

                        val reply = ByteArray(1) { TYPE_WELCOME }
                        socket?.send(DatagramPacket(reply, 1, packet.address, packet.port))
                    } else if (type == TYPE_AUDIO && len > 3) {
                        val level = buf[1].toInt().coerceIn(0, 4)
                        val nameLen = buf[2].toInt() and 0xFF
                        if (len > 3 + nameLen) {
                            val speakerName = String(buf, 3, nameLen, Charsets.UTF_8)
                            val existing = clients[speakerName]
                            if (existing != null) {
                                existing.lastSeen = now
                                existing.isOnline = true
                                existing.talkLevel = level
                                existing.lastTalk = now
                            } else {
                                clients[speakerName] = ClientInfo(
                                    speakerName, packet.address, packet.port, now, true, level, now
                                )
                            }

                            val pcmStart = 3 + nameLen
                            audioTrack?.write(buf, pcmStart, len - pcmStart)

                            val relayData = buf.copyOfRange(0, len)
                            clients.values.forEach { info ->
                                if (info.isOnline && info.name != speakerName) {
                                    try {
                                        val fwd = DatagramPacket(relayData, relayData.size, info.address, info.port)
                                        socket?.send(fwd)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    runOnUiThread {
                        Toast.makeText(this, "خطأ في المضيف: ${e.message}", Toast.LENGTH_SHORT).show()
                        stopAll()
                    }
                }
            }
        }.start()
    }

    private fun startClient(ip: String) {
        stopAll()
        isRunning = true
        isHost = false

        setUiActive(true)
        updateStatus("جاري الاتصال بالمضيف ($ip)...", "#FFA000")

        var lastServerReply = 0L

        Thread {
            try {
                hostAddress = InetAddress.getByName(ip)
                socket = DatagramSocket()
                initAudioTrack()

                // خيط إرسال نبضة HELLO مع الاسم كل 1.5 ثانية + فحص انقطاع الاتصال
                Thread {
                    while (isRunning && !isHost) {
                        try {
                            val nameBytes = getMyName().toByteArray(Charsets.UTF_8)
                            val helloPacket = ByteArray(1 + nameBytes.size)
                            helloPacket[0] = TYPE_HELLO
                            System.arraycopy(nameBytes, 0, helloPacket, 1, nameBytes.size)
                            val addr = hostAddress ?: break
                            socket?.send(DatagramPacket(helloPacket, helloPacket.size, addr, PORT))

                            if (lastServerReply > 0 && System.currentTimeMillis() - lastServerReply > 6000) {
                                runOnUiThread {
                                    updateStatus("انقطع الاتصال — جاري إعادة المحاولة...", "#FFA000")
                                }
                            }
                        } catch (_: Exception) {
                        }
                        try {
                            Thread.sleep(1500)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }.start()

                val buf = ByteArray(2048)

                while (isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket?.receive(packet) ?: break
                    val len = packet.length
                    if (len <= 0) continue

                    lastServerReply = System.currentTimeMillis()
                    val type = buf[0]

                    if (type == TYPE_WELCOME) {
                        runOnUiThread {
                            updateStatus("متصل بالمضيف ($ip)", "#66BB6A")
                            btnTalk.isEnabled = true
                            setTalkButtonColor("#2E7D32")
                        }
                    } else if (type == TYPE_LIST && len > 1) {
                        val listText = String(buf, 1, len - 1, Charsets.UTF_8)
                        val parsed = mutableListOf<UserRow>()
                        listText.lines().forEach { line ->
                            if (line.isNotBlank()) {
                                val parts = line.split("|")
                                if (parts.size >= 3) {
                                    val n = parts[0]
                                    val online = parts[1] == "1"
                                    val lvl = parts[2].toIntOrNull() ?: 0
                                    parsed.add(UserRow(n, online, lvl))
                                }
                            }
                        }
                        runOnUiThread {
                            updateStatus("متصل بالمضيف ($ip)", "#66BB6A")
                            btnTalk.isEnabled = true
                            if (!isTalking) setTalkButtonColor("#2E7D32")
                            userRows.clear()
                            userRows.addAll(parsed)
                            usersAdapter.notifyDataSetChanged()
                        }
                    } else if (type == TYPE_AUDIO && len > 3) {
                        val nameLen = buf[2].toInt() and 0xFF
                        if (len > 3 + nameLen) {
                            val pcmStart = 3 + nameLen
                            audioTrack?.write(buf, pcmStart, len - pcmStart)
                        }
                    }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    runOnUiThread {
                        updateStatus("تعذر الاتصال بـ $ip", "#EF5350")
                        stopAll()
                    }
                }
            }
        }.start()
    }

    private fun calculateAudioLevel(pcm: ByteArray, length: Int): Int {
        var maxPeak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val a = abs(sample)
            if (a > maxPeak) maxPeak = a
            i += 4
        }
        return when {
            maxPeak > 12000 -> 4
            maxPeak > 6000 -> 3
            maxPeak > 2000 -> 2
            else -> 1
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTalking() {
        if (isTalking || !isRunning) return
        isTalking = true
        setTalkButtonColor("#E65100")
        btnTalk.text = "جاري التحدث..."

        Thread {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(2048)

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) return@Thread

                val nameBytesRaw = getMyName().toByteArray(Charsets.UTF_8)
                val nameLen = nameBytesRaw.size.coerceAtMost(60)
                val pcmBuf = ByteArray(1024)
                val sendBuf = ByteArray(3 + nameLen + pcmBuf.size)

                sendBuf[0] = TYPE_AUDIO
                sendBuf[2] = nameLen.toByte()
                System.arraycopy(nameBytesRaw, 0, sendBuf, 3, nameLen)

                recorder.startRecording()

                while (isTalking && isRunning) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        val level = calculateAudioLevel(pcmBuf, read)
                        sendBuf[1] = level.toByte()
                        System.arraycopy(pcmBuf, 0, sendBuf, 3 + nameLen, read)
                        val packetLen = 3 + nameLen + read

                        if (isHost) {
                            hostTalkLevel = level
                            hostLastTalk = System.currentTimeMillis()
                            clients.values.forEach { info ->
                                if (info.isOnline) {
                                    try {
                                        val p = DatagramPacket(sendBuf, packetLen, info.address, info.port)
                                        socket?.send(p)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        } else {
                            val addr = hostAddress
                            if (addr != null) {
                                try {
                                    val p = DatagramPacket(sendBuf, packetLen, addr, PORT)
                                    socket?.send(p)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                hostTalkLevel = 0
                try {
                    recorder?.stop()
                    recorder?.release()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    private fun stopTalking() {
        isTalking = false
        hostTalkLevel = 0
        runOnUiThread {
            if (btnTalk.isEnabled) {
                setTalkButtonColor("#2E7D32")
            }
            btnTalk.text = "اضغط مطولاً\nللتحدث"
        }
    }

    private fun stopAll() {
        isRunning = false
        isTalking = false
        hostTalkLevel = 0

        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null

        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
        clients.clear()

        runOnUiThread {
            setUiActive(false)
            updateStatus("غير متصل", "#FFA000")
            userRows.clear()
            usersAdapter.notifyDataSetChanged()
            btnTalk.isEnabled = false
            setTalkButtonColor("#424242")
            btnTalk.text = "اضغط مطولاً\nللتحدث"
        }
    }

    private fun setUiActive(active: Boolean) {
        btnHost.isEnabled = !active
        btnJoin.isEnabled = !active
        etHostIp.isEnabled = !active
        etMyName.isEnabled = !active
        btnStop.isEnabled = active
    }

    private fun updateStatus(text: String, hexColor: String) {
        runOnUiThread {
            tvStatus.text = text
            tvStatus.setTextColor(Color.parseColor(hexColor))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
    }
}
