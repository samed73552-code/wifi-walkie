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
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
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

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnHost: Button
    private lateinit var etHostIp: EditText
    private lateinit var btnJoin: Button
    private lateinit var btnStop: Button
    private lateinit var tvPeers: TextView
    private lateinit var btnTalk: Button

    @Volatile
    private var isRunning = false
    @Volatile
    private var isHost = false
    @Volatile
    private var isTalking = false

    private var socket: DatagramSocket? = null
    private var hostAddress: InetAddress? = null
    private var audioTrack: AudioTrack? = null

    data class ClientInfo(val address: InetAddress, val port: Int, var lastSeen: Long)
    private val clients = ConcurrentHashMap<String, ClientInfo>()

    companion object {
        private const val PORT = 50005
        private const val SAMPLE_RATE = 16000
        private const val REQUEST_AUDIO = 200
        private const val TYPE_AUDIO: Byte = 1
        private val HELLO_BYTES = "HELLO".toByteArray()
        private val WELCOME_BYTES = "WELCOME".toByteArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnHost = findViewById(R.id.btnHost)
        etHostIp = findViewById(R.id.etHostIp)
        btnJoin = findViewById(R.id.btnJoin)
        btnStop = findViewById(R.id.btnStop)
        tvPeers = findViewById(R.id.tvPeers)
        btnTalk = findViewById(R.id.btnTalk)

        setTalkButtonColor("#424242")
        detectGatewayIp()
        setupButtons()
        checkAudioPermission()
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
        tvPeers.text = "المتصلون الآن: 0"
        btnTalk.isEnabled = true
        setTalkButtonColor("#2E7D32")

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

                    val key = "${packet.address.hostAddress}:${packet.port}"
                    val now = System.currentTimeMillis()

                    if (len >= 5 && String(buf, 0, 5) == "HELLO") {
                        clients[key] = ClientInfo(packet.address, packet.port, now)
                        cleanupOldClients(now)
                        val reply = DatagramPacket(WELCOME_BYTES, WELCOME_BYTES.size, packet.address, packet.port)
                        socket?.send(reply)
                        updatePeersCount()
                    } else if (buf[0] == TYPE_AUDIO && len > 1) {
                        clients[key] = ClientInfo(packet.address, packet.port, now)
                        audioTrack?.write(buf, 1, len - 1)

                        val relayData = buf.copyOfRange(0, len)
                        clients.entries.forEach { (clientKey, info) ->
                            if (clientKey != key) {
                                try {
                                    val fwd = DatagramPacket(relayData, relayData.size, info.address, info.port)
                                    socket?.send(fwd)
                                } catch (_: Exception) {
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
        tvPeers.text = "وضع المستمع / المتصل"

        Thread {
            try {
                hostAddress = InetAddress.getByName(ip)
                socket = DatagramSocket()
                initAudioTrack()

                // خيط إرسال نبضة اتصال كل ثانيتين
                Thread {
                    while (isRunning && !isHost) {
                        try {
                            val addr = hostAddress ?: break
                            val p = DatagramPacket(HELLO_BYTES, HELLO_BYTES.size, addr, PORT)
                            socket?.send(p)
                        } catch (_: Exception) {
                        }
                        try {
                            Thread.sleep(2000)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }.start()

                val buf = ByteArray(2048)
                var connected = false

                while (isRunning) {
                    val packet = DatagramPacket(buf, buf.size)
                    socket?.receive(packet) ?: break
                    val len = packet.length
                    if (len <= 0) continue

                    if (len >= 7 && String(buf, 0, 7) == "WELCOME") {
                        if (!connected) {
                            connected = true
                            runOnUiThread {
                                updateStatus("متصل بالمضيف ($ip)", "#66BB6A")
                                btnTalk.isEnabled = true
                                setTalkButtonColor("#2E7D32")
                            }
                        }
                    } else if (buf[0] == TYPE_AUDIO && len > 1) {
                        audioTrack?.write(buf, 1, len - 1)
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

    private fun cleanupOldClients(now: Long) {
        val it = clients.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastSeen > 10000) {
                it.remove()
            }
        }
    }

    private fun updatePeersCount() {
        runOnUiThread {
            tvPeers.text = "المتصلون الآن: ${clients.size}"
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

                val pcmBuf = ByteArray(1024)
                val sendBuf = ByteArray(1025)
                sendBuf[0] = TYPE_AUDIO

                recorder.startRecording()

                while (isTalking && isRunning) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        System.arraycopy(pcmBuf, 0, sendBuf, 1, read)
                        val packetLen = read + 1

                        if (isHost) {
                            clients.values.forEach { info ->
                                try {
                                    val p = DatagramPacket(sendBuf, packetLen, info.address, info.port)
                                    socket?.send(p)
                                } catch (_: Exception) {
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
            tvPeers.text = "المتصلون الآن: 0"
            btnTalk.isEnabled = false
            setTalkButtonColor("#424242")
            btnTalk.text = "اضغط مطولاً\nللتحدث"
        }
    }

    private fun setUiActive(active: Boolean) {
        btnHost.isEnabled = !active
        btnJoin.isEnabled = !active
        etHostIp.isEnabled = !active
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
