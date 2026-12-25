package com.scanner.groundscan

import android.Manifest
import android.animation.ArgbEvaluator
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.*

/**
 * Ground Scanner - connects to an HC-05 Bluetooth module wired to an
 * Arduino Nano reading a fluxgate magnetometer. The whole screen's
 * background smoothly shifts blue -> yellow -> orange -> red with
 * proximity, a glass-style circle in the middle shows the live
 * percentage, a sensitivity slider tunes how fast that happens, and the
 * phone vibrates once a large/near (~30cm) object is detected.
 *
 * Expected serial protocol from the Arduino, one line at a time:
 *   V:<signed int>      (raw deviation from the calibrated baseline)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GroundScanner"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val REQUEST_PERMISSIONS = 1001
    }

    private lateinit var rootLayout: View
    private lateinit var statusText: TextView
    private lateinit var connectButton: Button
    private lateinit var zoneCircle: View
    private lateinit var levelLabel: TextView
    private lateinit var rawValueText: TextView
    private lateinit var liveModeText: TextView
    private lateinit var calibrateButton: Button
    private lateinit var logButton: Button
    private lateinit var aboutButton: Button
    private lateinit var sensitivitySeekBar: SeekBar
    private lateinit var sensitivityLabel: TextView

    // Sensitivity: 0..100 from the slider. Higher = smaller deviations
    // reach full red / trigger vibration. This is a software scale
    // factor, not a hardware gain control (unless the sensor datasheet
    // says otherwise).
    private var sensitivity: Int = 50
    private val prefs by lazy { getSharedPreferences("ground_scanner", Context.MODE_PRIVATE) }

    // Raw deviation (as reported by the Arduino) that counts as "fully red /
    // vibrate" at sensitivity = 50. Tune this once you test with a real
    // large object at ~30cm - see README.
    private val BASE_MAX_DEVIATION = 150f

    // Fraction of the way to "fully red" at which we vibrate (big object /
    // ~30cm per the requested behavior). Tweak alongside BASE_MAX_DEVIATION.
    private val VIBRATE_THRESHOLD_FRACTION = 0.75f

    private val argbEvaluator = ArgbEvaluator()
    private var lastVibrateTime = 0L

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var socket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null
    private var readThread: Thread? = null
    @Volatile private var keepReading = false

    @Volatile private var liveMode = true
    private var isLogging = false
    private var logWriter: FileWriter? = null

    private lateinit var gestureDetector: GestureDetector

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootLayout = findViewById(R.id.rootLayout)
        statusText = findViewById(R.id.statusText)
        connectButton = findViewById(R.id.connectButton)
        zoneCircle = findViewById(R.id.zoneCircle)
        levelLabel = findViewById(R.id.levelLabel)
        rawValueText = findViewById(R.id.rawValueText)
        liveModeText = findViewById(R.id.liveModeText)
        calibrateButton = findViewById(R.id.calibrateButton)
        logButton = findViewById(R.id.logButton)
        aboutButton = findViewById(R.id.aboutButton)
        sensitivitySeekBar = findViewById(R.id.sensitivitySeekBar)
        sensitivityLabel = findViewById(R.id.sensitivityLabel)

        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()

        connectButton.setOnClickListener { onConnectClicked() }
        calibrateButton.setOnClickListener { sendCommand("C") }
        logButton.setOnClickListener { toggleLogging() }
        aboutButton.setOnClickListener { showAboutDialog() }

        sensitivity = prefs.getInt("sensitivity", 50)
        sensitivitySeekBar.progress = sensitivity
        sensitivityLabel.text = "Sensitivity  $sensitivity%"
        sensitivitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                sensitivity = progress.coerceIn(1, 100)
                sensitivityLabel.text = "Sensitivity  $sensitivity%"
                prefs.edit().putInt("sensitivity", sensitivity).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Triple-tap the circle to toggle live mode on/off.
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
        })
        var tapCount = 0
        var lastTapTime = 0L
        zoneCircle.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastTapTime > 600) tapCount = 0
            tapCount++
            lastTapTime = now
            if (tapCount >= 3) {
                tapCount = 0
                toggleLiveMode()
            }
        }

        requestNeededPermissions()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val toRequest = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, toRequest.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun onConnectClicked() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            toast("This device has no Bluetooth adapter")
            return
        }
        if (!adapter.isEnabled) {
            toast("Please turn Bluetooth on first")
            return
        }

        val pairedDevices: Set<BluetoothDevice> = try {
            adapter.bondedDevices
        } catch (e: SecurityException) {
            toast("Bluetooth permission not granted")
            return
        }

        if (pairedDevices.isEmpty()) {
            toast("No paired devices found. Pair with HC-05 in Android Bluetooth settings first.")
            return
        }

        // Prefer a device literally named HC-05, else let the user pick.
        val hc05 = pairedDevices.firstOrNull { it.name?.contains("HC-05", ignoreCase = true) == true }
        if (hc05 != null) {
            connectTo(hc05)
        } else {
            showDevicePicker(pairedDevices.toList())
        }
    }

    @SuppressLint("MissingPermission")
    private fun showDevicePicker(devices: List<BluetoothDevice>) {
        val names = devices.map { it.name ?: it.address }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose the scanner's Bluetooth module")
            .setItems(names) { _, which -> connectTo(devices[which]) }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        statusText.text = "Connecting to ${device.name}..."
        Thread {
            try {
                bluetoothAdapter?.cancelDiscovery()
                val sock = device.createRfcommSocketToServiceRecord(SPP_UUID)
                sock.connect()
                socket = sock
                outputStream = sock.outputStream
                runOnUiThread {
                    statusText.text = "Connected to ${device.name}"
                    connectButton.text = "Disconnect"
                    connectButton.setOnClickListener { disconnect() }
                }
                startReading(sock)
            } catch (e: IOException) {
                Log.e(TAG, "Connect failed", e)
                runOnUiThread {
                    statusText.text = "Connection failed: ${e.message}"
                }
            }
        }.start()
    }

    private fun startReading(sock: BluetoothSocket) {
        keepReading = true
        readThread = Thread {
            try {
                val reader = BufferedReader(InputStreamReader(sock.inputStream))
                while (keepReading) {
                    val line = reader.readLine() ?: break
                    handleLine(line.trim())
                }
            } catch (e: IOException) {
                Log.w(TAG, "Read loop ended: ${e.message}")
                runOnUiThread { statusText.text = "Disconnected" }
            }
        }
        readThread?.start()
    }

    private fun handleLine(line: String) {
        if (!liveMode) return
        if (!line.startsWith("V:")) return

        // Expected format: V:<signed int>  (raw deviation from baseline)
        try {
            val raw = line.substringAfter("V:").trim().toInt()
            runOnUiThread { updateUi(raw) }

            if (isLogging) {
                logWriter?.appendLine("${System.currentTimeMillis()},$raw,$sensitivity")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse line: $line")
        }
    }

    /**
     * Maps the raw deviation + current sensitivity slider to:
     *  - a smooth blue -> yellow -> orange -> red background color
     *  - the live percentage shown inside the circle
     *  - whether to vibrate (big object / ~30cm per spec)
     */
    private fun updateUi(raw: Int) {
        // sensitivity 1..100 -> scale factor ~0.2x..3x. At 50 (default)
        // the scale factor is 1.0, matching BASE_MAX_DEVIATION as-is.
        val scaleFactor = sensitivity / 50f
        val maxDeviation = BASE_MAX_DEVIATION / scaleFactor

        val magnitude = kotlin.math.abs(raw)
        val normalized = (magnitude / maxDeviation).coerceIn(0f, 1f)
        val color = colorForFraction(normalized)

        // The whole screen's background is the live color, as requested;
        // the circle itself stays a translucent "glass" overlay so the
        // percentage keeps reading clearly on every hue.
        rootLayout.setBackgroundColor(color)

        levelLabel.text = "${(normalized * 100).toInt()}%"
        rawValueText.text = "raw: $raw"

        if (normalized >= VIBRATE_THRESHOLD_FRACTION) {
            vibrate()
        }
    }

    /** Smoothly interpolates across blue -> yellow -> orange -> red. */
    private fun colorForFraction(fraction: Float): Int {
        val blue = ContextCompat.getColor(this, R.color.zone_blue)
        val yellow = ContextCompat.getColor(this, R.color.zone_yellow)
        val orange = ContextCompat.getColor(this, R.color.zone_orange)
        val red = ContextCompat.getColor(this, R.color.zone_red)

        return when {
            fraction <= 0.33f -> {
                val t = fraction / 0.33f
                argbEvaluator.evaluate(t, blue, yellow) as Int
            }
            fraction <= 0.66f -> {
                val t = (fraction - 0.33f) / 0.33f
                argbEvaluator.evaluate(t, yellow, orange) as Int
            }
            else -> {
                val t = ((fraction - 0.66f) / 0.34f).coerceIn(0f, 1f)
                argbEvaluator.evaluate(t, orange, red) as Int
            }
        }
    }

    private fun vibrate() {
        // Don't spam continuous vibration - pulse at most twice a second.
        val now = System.currentTimeMillis()
        if (now - lastVibrateTime < 500) return
        lastVibrateTime = now

        val vibrator = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(150)
        }
    }

    private fun toggleLiveMode() {
        liveMode = !liveMode
        liveModeText.text = if (liveMode)
            "Live mode on · triple-tap the circle to pause"
        else
            "Paused · triple-tap the circle to resume"
    }

    private fun sendCommand(cmd: String) {
        try {
            outputStream?.write(cmd.toByteArray())
        } catch (e: IOException) {
            toast("Not connected")
        }
    }

    private fun toggleLogging() {
        if (!isLogging) {
            try {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val file = File(dir, "scan_log_$stamp.csv")
                logWriter = FileWriter(file, true).apply {
                    appendLine("timestamp_ms,raw_deviation,sensitivity_percent")
                }
                isLogging = true
                logButton.text = "Stop logging"
                toast("Logging to ${file.name}")
            } catch (e: IOException) {
                toast("Could not start log file: ${e.message}")
            }
        } else {
            isLogging = false
            logButton.text = "Start logging"
            try {
                logWriter?.flush()
                logWriter?.close()
            } catch (e: IOException) { /* ignore */ }
            logWriter = null
            toast("Log saved")
        }
    }

    @SuppressLint("MissingPermission")
    private fun disconnect() {
        keepReading = false
        try {
            socket?.close()
        } catch (e: IOException) { /* ignore */ }
        socket = null
        outputStream = null
        statusText.text = "Not connected"
        connectButton.text = "Connect to HC-05"
        connectButton.setOnClickListener { onConnectClicked() }
    }

    private fun showAboutDialog() {
        val message = "Built by Hadi Falat\n09148833700\nHadi.falat@Gmail.com"
        AlertDialog.Builder(this)
            .setTitle("About")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        disconnect()
        if (isLogging) {
            try { logWriter?.close() } catch (e: IOException) { }
        }
    }
}
