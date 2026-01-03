package com.example.real_timesensorhub

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.*
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.*
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), SensorEventListener {
    private val TAG = "RealTimeSensorHub"
    private val CAMERA_PERMISSION_CODE = 100

    private lateinit var sensorManager: SensorManager
    private var accelerometer: Sensor? = null
    private var gyroscope: Sensor? = null

    private lateinit var textureView: TextureView
    private lateinit var sensorDataText: TextView
    private lateinit var ipEditText: EditText
    private lateinit var connectButton: Button
    private lateinit var statusText: TextView
    private lateinit var fpsText: TextView
    private lateinit var imuRateText: TextView
    private lateinit var statusBar: LinearLayout

    private var cameraDevice: CameraDevice? = null
    private var cameraCaptureSession: CameraCaptureSession? = null
    private lateinit var backgroundHandler: Handler
    private lateinit var backgroundThread: HandlerThread

    private var mediaCodec: MediaCodec? = null
    private var codecInputSurface: Surface? = null

    // Stats
    private var frameCount = AtomicInteger(0)
    private var sensorCount = AtomicInteger(0)
    private var lastStatsUpdate = SystemClock.elapsedRealtime()

    // Networking
    private var tcpSocket: Socket? = null
    private var tcpOutputStream: OutputStream? = null
    private var udpSocket: DatagramSocket? = null
    private var serverAddress: InetAddress? = null
    private val sensorDataQueue = LinkedBlockingQueue<String>()
    private var isStreaming = false

    // Video Encoding (Swapped for Portrait)
    private val VIDEO_WIDTH = 720
    private val VIDEO_HEIGHT = 1280
    private val BIT_RATE = 2000000 // 2 Mbps
    private val FRAME_RATE = 30

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        textureView = findViewById(R.id.textureView)
        sensorDataText = findViewById(R.id.sensorDataText)
        ipEditText = findViewById(R.id.ipEditText)
        connectButton = findViewById(R.id.connectButton)
        statusText = findViewById(R.id.statusText)
        fpsText = findViewById(R.id.fpsText)
        imuRateText = findViewById(R.id.imuRateText)
        statusBar = findViewById(R.id.statusBar)

        // Adjust for system cutouts (notch/punch hole)
        ViewCompat.setOnApplyWindowInsetsListener(statusBar) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, systemBars.top + 12, v.paddingRight, v.paddingBottom)
            insets
        }

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        textureView.surfaceTextureListener = surfaceTextureListener

        connectButton.setOnClickListener {
            if (!isStreaming) {
                startStreaming()
            } else {
                stopStreaming()
            }
        }

        checkPermissions()
        startBackgroundThread()
        startStatsTimer()
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_CODE)
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground")
        backgroundThread.start()
        backgroundHandler = Handler(backgroundThread.looper)
    }

    private fun startStreaming() {
        val ip = ipEditText.text.toString()
        isStreaming = true
        runOnUiThread {
            connectButton.text = "Stop Stream"
            connectButton.setBackgroundColor(Color.RED)
        }
        
        thread(name = "NetworkSetup") {
            try {
                updateStatus("Connecting...", Color.YELLOW)
                serverAddress = InetAddress.getByName(ip)
                
                // TCP for Sensors
                tcpSocket = Socket(serverAddress, 8888)
                tcpSocket?.tcpNoDelay = true
                tcpOutputStream = tcpSocket?.getOutputStream()
                
                // UDP for Video
                udpSocket = DatagramSocket()
                
                updateStatus("Connected", Color.GREEN)
                
                startSensorSender()
                startVideoEncoder()
                
                // Re-configure camera to include encoder surface
                runOnUiThread { openCamera() }
            } catch (e: Exception) {
                Log.e(TAG, "Connection failed", e)
                runOnUiThread { stopStreaming() }
                updateStatus("Error: ${e.message}", Color.RED)
            }
        }
    }

    private fun stopStreaming() {
        isStreaming = false
        runOnUiThread {
            connectButton.text = "Start Data Hub"
            connectButton.setBackgroundColor(Color.parseColor("#2196F3")) // Standard Blue
        }
        updateStatus("Disconnected", Color.WHITE)
        
        try {
            tcpSocket?.close()
            udpSocket?.close()
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping stream", e)
        }
        
        mediaCodec = null
        codecInputSurface = null
        
        // Refresh camera to preview only
        openCamera()
    }

    private fun updateStatus(text: String, color: Int) {
        runOnUiThread {
            statusText.text = "Status: $text"
            statusText.setTextColor(color)
        }
    }

    private fun startSensorSender() {
        thread(name = "SensorSender") {
            while (isStreaming) {
                try {
                    val data = sensorDataQueue.take()
                    tcpOutputStream?.write(data.toByteArray())
                } catch (e: Exception) {
                    if (isStreaming) Log.e(TAG, "TCP send error", e)
                }
            }
        }
    }

    private fun startVideoEncoder() {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_WIDTH, VIDEO_HEIGHT)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mediaCodec?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codecInputSurface = mediaCodec?.createInputSurface()
            mediaCodec?.start()

            thread(name = "VideoSender") {
                val bufferInfo = MediaCodec.BufferInfo()
                while (isStreaming) {
                    val outputBufferIndex = try { mediaCodec?.dequeueOutputBuffer(bufferInfo, 10000) ?: -1 } catch (e: Exception) { -1 }
                    if (outputBufferIndex >= 0) {
                        val outputBuffer = mediaCodec?.getOutputBuffer(outputBufferIndex)
                        outputBuffer?.let {
                            val data = ByteArray(bufferInfo.size)
                            it.get(data)
                            
                            try {
                                val packet = DatagramPacket(data, data.size, serverAddress, 8889)
                                udpSocket?.send(packet)
                            } catch (e: Exception) {
                                // Log.e(TAG, "UDP send error", e)
                            }
                        }
                        mediaCodec?.releaseOutputBuffer(outputBufferIndex, false)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start video encoder", e)
        }
    }

    private fun startStatsTimer() {
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val delta = (now - lastStatsUpdate) / 1000.0
                if (delta > 0) {
                    fpsText.text = "FPS: ${(frameCount.getAndSet(0) / delta).toInt()}"
                    imuRateText.text = "IMU: ${(sensorCount.getAndSet(0) / delta).toInt()} Hz"
                }
                lastStatsUpdate = now
                handler.postDelayed(this, 1000)
            }
        })
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
            openCamera()
        }
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = frameCount.incrementAndGet().let { Unit }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        // We use the aspect ratio of our video (portrait)
        val bufferRect = RectF(0f, 0f, VIDEO_WIDTH.toFloat(), VIDEO_HEIGHT.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        textureView.setTransform(matrix)
    }

    private fun openCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val cameraId = manager.cameraIdList[0]
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCameraSession()
                }
                override fun onDisconnected(camera: CameraDevice) = camera.close()
                override fun onError(camera: CameraDevice, error: Int) = camera.close()
            }, backgroundHandler)
        } catch (e: Exception) { e.printStackTrace() }
    }

    private fun createCameraSession() {
        try {
            val texture = textureView.surfaceTexture!!
            texture.setDefaultBufferSize(VIDEO_WIDTH, VIDEO_HEIGHT)
            val previewSurface = Surface(texture)
            
            val surfaces = mutableListOf(previewSurface)
            codecInputSurface?.let { surfaces.add(it) }

            cameraDevice?.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    cameraCaptureSession = session
                    val requestBuilder = cameraDevice?.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) ?: return
                    requestBuilder.addTarget(previewSurface)
                    codecInputSurface?.let { requestBuilder.addTarget(it) }
                    requestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    
                    try {
                        cameraCaptureSession?.setRepeatingRequest(requestBuilder.build(), null, backgroundHandler)
                    } catch (e: Exception) { e.printStackTrace() }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "Camera configuration failed")
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onResume() {
        super.onResume()
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_FASTEST)
        sensorManager.registerListener(this, gyroscope, SensorManager.SENSOR_DELAY_FASTEST)
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event?.let {
            sensorCount.incrementAndGet()
            val data = String.format("%s,%d,%.4f,%.4f,%.4f\n", 
                if (it.sensor.type == Sensor.TYPE_ACCELEROMETER) "ACCEL" else "GYRO",
                SystemClock.elapsedRealtimeNanos(), it.values[0], it.values[1], it.values[2])
            
            if (isStreaming) sensorDataQueue.offer(data)

            if (it.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                runOnUiThread { sensorDataText.text = String.format("A: %.2f, %.2f, %.2f", it.values[0], it.values[1], it.values[2]) }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        super.onDestroy()
        stopStreaming()
        cameraDevice?.close()
        backgroundThread.quitSafely()
    }
}
