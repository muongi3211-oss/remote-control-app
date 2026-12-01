package com.example.remotecontrol

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {
    companion object {
        private const val SERVER_PORT = 5555
        private const val SCAN_TIMEOUT_MS = 250
        private const val CONNECT_TIMEOUT_MS = 2000
        private const val READ_TIMEOUT_MS = 5000
        private const val RETRY_DELAY_MS = 1000L
        private const val MAX_FRAME_BYTES = 10 * 1024 * 1024
        private const val POINTER_SENSITIVITY = 1.6f
        private const val PREFS_NAME = "remote_prefs"
        private const val KEY_LAST_IP = "last_pc_ip"
    }

    private lateinit var screenImageView: ImageView
    private lateinit var hiddenEditText: EditText
    private lateinit var scaleGestureDetector: ScaleGestureDetector

    @Volatile
    private var streamThread: Thread? = null

    @Volatile
    private var currentSocket: Socket? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var isStreaming = false

    private var scaleFactor = 1.0f
    private var lastSpanX = 0f
    private var lastSpanY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var downTime = 0L
    private var hasMoved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        supportActionBar?.hide()
        hideSystemBars()

        screenImageView = findViewById(R.id.screenImageView)
        hiddenEditText = findViewById(R.id.hiddenEditText)

        findViewById<Button>(R.id.btnRightClick).setOnClickListener {
            sendCommand("RCLICK")
        }
        findViewById<Button>(R.id.btnKeyboard).setOnClickListener {
            hiddenEditText.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(hiddenEditText, InputMethodManager.SHOW_IMPLICIT)
        }
        findViewById<Button>(R.id.btnResetZoom).setOnClickListener {
            scaleFactor = 1.0f
            screenImageView.scaleX = 1.0f
            screenImageView.scaleY = 1.0f
            screenImageView.translationX = 0f
            screenImageView.translationY = 0f
        }

        setupGestures()
    }

    private fun setupGestures() {
        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1.0f, 4.0f)
                    screenImageView.scaleX = scaleFactor
                    screenImageView.scaleY = scaleFactor
                    if (scaleFactor == 1.0f) {
                        screenImageView.translationX = 0f
                        screenImageView.translationY = 0f
                    }
                    return true
                }
            }
        )

        screenImageView.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            when (event.pointerCount) {
                1 -> handleSingleFingerTouch(event)
                2 -> handleTwoFingerPan(event)
            }
            true
        }
    }

    private fun handleSingleFingerTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                downTime = System.currentTimeMillis()
                hasMoved = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleGestureDetector.isInProgress) {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    return
                }
                val dx = (event.x - lastTouchX) * POINTER_SENSITIVITY
                val dy = (event.y - lastTouchY) * POINTER_SENSITIVITY
                lastTouchX = event.x
                lastTouchY = event.y

                if (hypot((event.x - downTouchX).toDouble(), (event.y - downTouchY).toDouble()) > 10.0) {
                    hasMoved = true
                }
                if (abs(dx) >= 0.5f || abs(dy) >= 0.5f) {
                    sendCommand("MOVE:${dx.toInt()}:${dy.toInt()}")
                }
            }

            MotionEvent.ACTION_UP -> {
                val duration = System.currentTimeMillis() - downTime
                if (!hasMoved && duration < 250L && !scaleGestureDetector.isInProgress) {
                    sendCommand("LCLICK")
                }
            }
        }
    }

    private fun handleTwoFingerPan(event: MotionEvent) {
        val midX = (event.getX(0) + event.getX(1)) * 0.5f
        val midY = (event.getY(0) + event.getY(1)) * 0.5f

        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                lastSpanX = midX
                lastSpanY = midY
            }

            MotionEvent.ACTION_MOVE -> {
                if (scaleFactor > 1.0f) {
                    val panX = midX - lastSpanX
                    val panY = midY - lastSpanY
                    val maxX = (screenImageView.width * (scaleFactor - 1f)) * 0.5f
                    val maxY = (screenImageView.height * (scaleFactor - 1f)) * 0.5f

                    screenImageView.translationX =
                        (screenImageView.translationX + panX).coerceIn(-maxX, maxX)
                    screenImageView.translationY =
                        (screenImageView.translationY + panY).coerceIn(-maxY, maxY)
                } else {
                    val scrollY = ((midY - lastSpanY) / 15f).toInt()
                    if (scrollY != 0) {
                        sendCommand("SCROLL:$scrollY")
                    }
                }
                lastSpanX = midX
                lastSpanY = midY
            }
        }
    }

    private fun sendCommand(cmd: String) {
        val out = writer ?: return
        Thread({
            try {
                synchronized(out) {
                    out.write(cmd)
                    out.newLine()
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }, "CmdSendThread").apply { isDaemon = true }.start()
    }

    /**
     * Tự động lấy tất cả dải mạng IPv4 nội bộ trên điện thoại (Wi-Fi và Hotspot)
     */
    private fun getLocalSubnets(): List<Pair<String, String>> {
        val results = mutableListOf<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return results
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            val prefix = ip.substringBeforeLast(".") + "."
                            results.add(prefix to ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    /**
     * Dò tìm IP của PC đang mở cổng 5555 trong mạng nội bộ / Hotspot
     */
    private fun discoverPcIp(): String? {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedIp = prefs.getString(KEY_LAST_IP, null)

        // 1. Thử kết nối nhanh lại IP đã lưu từ lần trước
        if (!cachedIp.isNullOrEmpty() && isPortOpen(cachedIp, SERVER_PORT, SCAN_TIMEOUT_MS)) {
            return cachedIp
        }

        // 2. Quét song song tất cả các dải mạng (Wi-Fi + Hotspot)
        val subnets = getLocalSubnets()
        if (subnets.isEmpty()) return null

        val foundIp = AtomicReference<String?>(null)
        val executor = Executors.newFixedThreadPool(48)

        try {
            for ((prefix, myIp) in subnets) {
                if (!isStreaming || foundIp.get() != null) break
                val latch = CountDownLatch(254)

                for (i in 1..254) {
                    val targetIp = "$prefix$i"
                    if (targetIp == myIp) {
                        latch.countDown()
                        continue
                    }
                    executor.execute {
                        try {
                            if (foundIp.get() == null && isStreaming) {
                                if (isPortOpen(targetIp, SERVER_PORT, SCAN_TIMEOUT_MS)) {
                                    foundIp.compareAndSet(null, targetIp)
                                }
                            }
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await(2500, TimeUnit.MILLISECONDS)
                if (foundIp.get() != null) break
            }
        } catch (_: Exception) {
        } finally {
            executor.shutdownNow()
        }

        val result = foundIp.get()
        if (result != null) {
            prefs.edit().putString(KEY_LAST_IP, result).apply()
        }
        return result
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        startStreaming()
    }

    override fun onPause() {
        stopStreaming()
        super.onPause()
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
            )
    }

    private fun startStreaming() {
        stopStreaming()
        isStreaming = true

        val thread = Thread({
            val lengthHeader = ByteArray(4)

            while (isStreaming && !Thread.currentThread().isInterrupted) {
                val targetHost = discoverPcIp()
                if (targetHost == null) {
                    sleepQuietly(RETRY_DELAY_MS)
                    continue
                }

                var socket: Socket? = null
                try {
                    socket = Socket()
                    socket.tcpNoDelay = true
                    socket.soTimeout = READ_TIMEOUT_MS
                    currentSocket = socket

                    socket.connect(InetSocketAddress(targetHost, SERVER_PORT), CONNECT_TIMEOUT_MS)
                    writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                    val inputStream = socket.getInputStream()

                    while (isStreaming && !Thread.currentThread().isInterrupted) {
                        if (!readFully(inputStream, lengthHeader, 4)) break
                        val frameLength = ByteBuffer.wrap(lengthHeader).int
                        if (frameLength <= 0 || frameLength > MAX_FRAME_BYTES) continue

                        val jpegBytes = ByteArray(frameLength)
                        if (!readFully(inputStream, jpegBytes, frameLength)) break

                        val bitmap: Bitmap? = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        if (bitmap != null) {
                            runOnUiThread {
                                if (isStreaming && !isFinishing && !isDestroyed) {
                                    screenImageView.setImageBitmap(bitmap)
                                } else {
                                    bitmap.recycle()
                                }
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    sleepQuietly(RETRY_DELAY_MS)
                } finally {
                    writer = null
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                    if (currentSocket === socket) currentSocket = null
                }
            }
        }, "AutoScanStreamThread").apply {
            isDaemon = true
            start()
        }

        streamThread = thread
    }

    private fun readFully(stream: InputStream, buffer: ByteArray, length: Int): Boolean {
        var totalRead = 0
        while (totalRead < length && isStreaming && !Thread.currentThread().isInterrupted) {
            val read = stream.read(buffer, totalRead, length - totalRead)
            if (read == -1) return false
            totalRead += read
        }
        return totalRead == length
    }

    private fun stopStreaming() {
        isStreaming = false
        val thread = streamThread
        streamThread = null
        thread?.interrupt()
        writer = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {
        }
        currentSocket = null
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
