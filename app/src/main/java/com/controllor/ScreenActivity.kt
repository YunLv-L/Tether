package com.tether.controller

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

class ScreenActivity : ComponentActivity() {

    private lateinit var imageView: ImageView
    private lateinit var tvResolution: TextView
    private lateinit var tvFps: TextView
    private lateinit var btnRotate: ImageButton
    private lateinit var btnClose: ImageButton

    private var socket: Socket? = null

    @Volatile
    private var running = false

    private val handler = Handler(Looper.getMainLooper())

    private var scaleFactor = 1.0f
    private var scaleDetector: ScaleGestureDetector? = null

    private var frameCount = 0
    private var lastFpsUpdate = 0L
    private var lastBitmap: Bitmap? = null

    private var landscape = false

    companion object {
        private const val TAG = "ScreenActivity"
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 10000
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_screen)

        imageView = findViewById(R.id.imageView)
        tvResolution = findViewById(R.id.tvResolution)
        tvFps = findViewById(R.id.tvFps)
        btnRotate = findViewById(R.id.btnRotate)
        btnClose = findViewById(R.id.btnClose)

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(0.3f, 3.0f)
                imageView.scaleX = scaleFactor
                imageView.scaleY = scaleFactor
                return true
            }
        })

        var lastTouchX = 0f
        var lastTouchY = 0f
        imageView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1) {
                        imageView.translationX += event.x - lastTouchX
                        imageView.translationY += event.y - lastTouchY
                        lastTouchX = event.x
                        lastTouchY = event.y
                    }
                }
            }
            scaleDetector?.onTouchEvent(event)
            true
        }

        btnRotate.setOnClickListener {
            landscape = !landscape
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }

        btnClose.setOnClickListener { finish() }

        val ip = intent.getStringExtra("ip")
        if (ip.isNullOrEmpty()) {
            Toast.makeText(this, "缺少设备 IP", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val machineCode = intent.getStringExtra("machineCode").orEmpty()
        val quality = intent.getIntExtra("quality", 1)

        tvResolution.text = "连接中..."
        tvFps.text = "0 fps"

        lifecycleScope.launch {
            connectToStream(ip, machineCode, quality)
        }
    }

    private suspend fun connectToStream(ip: String, machineCode: String, quality: Int) {
        withContext(Dispatchers.IO) {
            try {
                val client = Socket()
                client.connect(InetSocketAddress(ip, Protocol.STREAM_PORT), CONNECT_TIMEOUT_MS)
                client.tcpNoDelay = true
                client.soTimeout = READ_TIMEOUT_MS
                client.receiveBufferSize = 256 * 1024
                socket = client
                running = true

                val rawIn: InputStream = BufferedInputStream(client.getInputStream(), 64 * 1024)
                val input = DataInputStream(rawIn)

                // 握手：HELLO|<machineCode>|<quality>
                val hello = "HELLO|$machineCode|$quality\n"
                client.getOutputStream().write(hello.toByteArray(Charsets.UTF_8))
                client.getOutputStream().flush()

                val header = readLine(input)
                if (header == null) {
                    postToast("画面服务无响应")
                    return@withContext
                }
                if (header.startsWith("DENY")) {
                    postToast("设备拒绝连接: ${header.substringAfter('|', "未授权")}")
                    return@withContext
                }
                val headerParts = header.split('|')
                val width = headerParts.getOrNull(1)?.toIntOrNull() ?: 0
                val height = headerParts.getOrNull(2)?.toIntOrNull() ?: 0
                handler.post { tvResolution.text = if (width > 0) "${width}x${height}" else "未知分辨率" }

                val lengthBuffer = ByteArray(4)
                while (running) {
                    input.readFully(lengthBuffer, 0, 4)
                    val length = (lengthBuffer[0].toInt() and 0xFF) or
                            ((lengthBuffer[1].toInt() and 0xFF) shl 8) or
                            ((lengthBuffer[2].toInt() and 0xFF) shl 16) or
                            ((lengthBuffer[3].toInt() and 0xFF) shl 24)

                    if (length <= 0 || length > MAX_FRAME_BYTES) {
                        Log.w(TAG, "非法帧长度 $length，断开连接")
                        postToast("画面数据异常，已断开")
                        break
                    }

                    val data = ByteArray(length)
                    input.readFully(data)

                    val bitmap = BitmapFactory.decodeByteArray(data, 0, length)
                    if (bitmap == null) {
                        Log.w(TAG, "帧解码失败")
                        continue
                    }
                    showFrame(bitmap)
                }
            } catch (e: Exception) {
                if (running) postToast("连接中断: ${e.message}")
            } finally {
                running = false
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                socket = null
            }
        }
    }

    private fun showFrame(bitmap: Bitmap) {
        frameCount++
        val now = System.currentTimeMillis()
        val fps = if (now - lastFpsUpdate >= 1000) {
            val value = frameCount
            frameCount = 0
            lastFpsUpdate = now
            value
        } else {
            -1
        }

        handler.post {
            if (isFinishing || isDestroyed) {
                bitmap.recycle()
                return@post
            }
            val previous = lastBitmap
            imageView.setImageBitmap(bitmap)
            imageView.scaleX = scaleFactor
            imageView.scaleY = scaleFactor
            lastBitmap = bitmap
            if (previous != null && previous !== bitmap && !previous.isRecycled) {
                previous.recycle()
            }
            if (fps >= 0) tvFps.text = "$fps fps"
        }
    }

    /** 读取一行 '\n' 结尾的文本，遇到 -1 返回 null。 */
    private fun readLine(input: DataInputStream): String? {
        val buffer = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) buffer.write(b)
            if (buffer.size() > 512) return null
        }
        return buffer.toString("UTF-8")
    }

    private fun postToast(message: String) {
        handler.post {
            if (!isFinishing) {
                Toast.makeText(this@ScreenActivity, message, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        lastBitmap?.takeIf { !it.isRecycled }?.recycle()
        lastBitmap = null
        imageView.setImageDrawable(null)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        imageView.scaleX = scaleFactor
        imageView.scaleY = scaleFactor
    }
}