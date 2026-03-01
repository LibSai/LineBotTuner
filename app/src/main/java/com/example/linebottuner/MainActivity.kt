package com.example.linebottuner

import android.Manifest
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.graphics.toColorInt
import com.welie.blessed.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var centralManager: BluetoothCentralManager
    private var connectedPeripheral: BluetoothPeripheral? = null
    // Nordic UART Service (NUS) UUIDs
    private val nusServiceUuid = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    private val rxCharUuid = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // App -> Device
    private val txCharUuid = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // Device -> App

    private lateinit var btnConnect: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnRunToggle: Button
    private lateinit var tvTerminal: TextView
    private lateinit var statusScroll: ScrollView

    private lateinit var tvKp: TextView; private lateinit var seekKp: SeekBar
    private lateinit var tvKi: TextView; private lateinit var seekKi: SeekBar
    private lateinit var tvKd: TextView; private lateinit var seekKd: SeekBar
    private var isBotRunning = false
    private var lastJoystickTime: Long = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvTerminal = findViewById(R.id.tvTerminal)
        statusScroll = findViewById(R.id.statusScroll)
        btnConnect = findViewById(R.id.btnConnect)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnRunToggle = findViewById(R.id.btnRunToggle)
        tvKp = findViewById(R.id.tvKp); seekKp = findViewById(R.id.seekKp)
        tvKi = findViewById(R.id.tvKi); seekKi = findViewById(R.id.seekKi)
        tvKd = findViewById(R.id.tvKd); seekKd = findViewById(R.id.seekKd)

        val btnKpMinus = findViewById<Button>(R.id.btnKpMinus)
        val btnKpPlus = findViewById<Button>(R.id.btnKpPlus)
        val btnKiMinus = findViewById<Button>(R.id.btnKiMinus)
        val btnKiPlus = findViewById<Button>(R.id.btnKiPlus)
        val btnKdMinus = findViewById<Button>(R.id.btnKdMinus)
        val btnKdPlus = findViewById<Button>(R.id.btnKdPlus)

        centralManager = BluetoothCentralManager(applicationContext, centralCallback, Handler(Looper.getMainLooper()))

        btnConnect.setOnClickListener {
            if (hasPermissions()) {
                printToTerminal("Scanning for LineBot...", "#FFFF00") // Yellow
                centralManager.scanForPeripherals()
            } else requestPermissions()
        }

        btnCalibrate.setOnClickListener { sendCommand("CMD:CAL") }

        btnRunToggle.setOnClickListener {
            if (isBotRunning) { sendCommand("CMD:STOP") } else { sendCommand("CMD:RUN") }
        }

        val sliderListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { updateLabels() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) { sendPidToBot() }
        }
        seekKp.setOnSeekBarChangeListener(sliderListener)
        seekKi.setOnSeekBarChangeListener(sliderListener)
        seekKd.setOnSeekBarChangeListener(sliderListener)

        btnKpMinus.setOnClickListener { updateSeekBar(seekKp, -1) }
        btnKpPlus.setOnClickListener { updateSeekBar(seekKp, 1) }
        btnKiMinus.setOnClickListener { updateSeekBar(seekKi, -1) }
        btnKiPlus.setOnClickListener { updateSeekBar(seekKi, 1) }
        btnKdMinus.setOnClickListener { updateSeekBar(seekKd, -1) }
        btnKdPlus.setOnClickListener { updateSeekBar(seekKd, 1) }

        findViewById<Button>(R.id.btnSafe).setOnClickListener {
            printToTerminal("Switching to Safe Mode...", "#FFFFFF")
            sendCommand("M1")
        }
        // --- DAY/NIGHT MODE TOGGLES ---
        findViewById<Button>(R.id.btnDayMode).setOnClickListener {
            printToTerminal("Activating DAY Mode (Normal Light)...", "#FFEB3B") // Yellow
            sendCommand("CMD:DAY")
        }

        findViewById<Button>(R.id.btnNightMode).setOnClickListener {
            printToTerminal("Activating NIGHT Mode (Dim Light)...", "#7E57C2") // Purple
            sendCommand("CMD:NIGHT")
        }
        findViewById<Button>(R.id.btnTurbo).setOnClickListener {
            printToTerminal("Switching to Turbo Mode...", "#FFFFFF")
            sendCommand("M2")
        }
        findViewById<Button>(R.id.btnSpin).setOnClickListener {
            printToTerminal("Executing 180 Spin...", "#FFFFFF")
            sendCommand("M4")
        }

        val rcOverlay = findViewById<View>(R.id.rcOverlay)
        findViewById<Button>(R.id.btnOpenRc).setOnClickListener {
            rcOverlay.visibility = View.VISIBLE
            printToTerminal("Switched to RC Mode", "#2196F3")
            sendCommand("STOP") // Ensure motors are off before taking control
        }

        findViewById<Button>(R.id.btnCloseRc).setOnClickListener {
            rcOverlay.visibility = View.GONE
            printToTerminal("Exited RC Mode", "#FFFFFF")
            sendCommand("STOP") // STOP the robot when exiting RC mode
        }

        val joystickView = findViewById<View>(R.id.joystickView)
        joystickView.setOnTouchListener { v, event ->
            v.performClick()
            val width = v.width
            val height = v.height

            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val now = System.currentTimeMillis()
                    // Only send a Bluetooth packet every 100 milliseconds
                    if (now - lastJoystickTime > 100) {
                        var x = ((event.x / width) * 200) - 100
                        var y = ((event.y / height) * 200) - 100
                        y = -y // Invert Y so up is positive

                        x = x.coerceIn(-100f, 100f)
                        y = y.coerceIn(-100f, 100f)

                        sendCommand("J:${x.toInt()},${y.toInt()}")
                        lastJoystickTime = now
                    }
                }
                MotionEvent.ACTION_UP -> {
                    sendCommand("J:0,0") // Stop immediately on release
                }
            }
            true
        }
    }

    private fun updateSeekBar(seekBar: SeekBar, amount: Int) {
        seekBar.progress += amount
        sendPidToBot()
    }

    private fun printToTerminal(msg: String, colorHex: String) {
        runOnUiThread {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val formattedMsg = "<br><font color='$colorHex'>[$time] $msg</font>"
            tvTerminal.append(Html.fromHtml(formattedMsg, Html.FROM_HTML_MODE_LEGACY))

            statusScroll.post {
                statusScroll.fullScroll(ScrollView.FOCUS_DOWN)
            }
        }
    }

    private val centralCallback = object : BluetoothCentralManagerCallback() {
        override fun onDiscoveredPeripheral(peripheral: BluetoothPeripheral, scanResult: ScanResult) {
            if (peripheral.name == "LineBot") {
                centralManager.stopScan()
                printToTerminal("Bot found. Connecting...", "#00FFFF") // Cyan
                centralManager.connectPeripheral(peripheral, peripheralCallback)
            }
        }
        override fun onConnectedPeripheral(peripheral: BluetoothPeripheral) {
            connectedPeripheral = peripheral
            runOnUiThread { btnConnect.text = getString(R.string.connected_disconnect) }
            printToTerminal("Connection established.", "#00FF00") // Green
        }
        override fun onDisconnectedPeripheral(peripheral: BluetoothPeripheral, status: HciStatus) {
            connectedPeripheral = null
            runOnUiThread {
                btnConnect.text = getString(R.string.connect_to_linebot)
                isBotRunning = false
                resetRunButtonUI()
            }
            printToTerminal("Disconnected.", "#FF0000") // Red
        }
    }

    private val peripheralCallback = object : BluetoothPeripheralCallback() {
        override fun onServicesDiscovered(peripheral: BluetoothPeripheral) {
            peripheral.setNotify(nusServiceUuid, txCharUuid, true)
            Handler(Looper.getMainLooper()).postDelayed({ sendCommand("CMD:GET_PID") }, 100)
        }

        override fun onCharacteristicUpdate(peripheral: BluetoothPeripheral, value: ByteArray, characteristic: BluetoothGattCharacteristic, status: GattStatus) {
            if (status != GattStatus.SUCCESS) return
            val dataStr = String(value)

            if (dataStr.startsWith("STAT:")) {
                val msg = dataStr.replace("STAT:", "")

                val hexColor = when {
                    msg.contains("FAIL") || msg.contains("bad") || msg.contains("ERR") -> "#FF0000" // Red
                    msg.contains("SUCCESS") || msg.contains("STARTED") -> "#00FF00" // Green
                    msg.contains("Calibrating") -> "#FF9800" // Orange
                    else -> "#FFFFFF" // White
                }

                printToTerminal(msg, hexColor)

                runOnUiThread {
                    if (msg.contains("STARTED")) {
                        isBotRunning = true
                        btnRunToggle.text = getString(R.string.stop_bot)
                        btnRunToggle.setBackgroundColor(Color.RED)
                    } else if (msg.contains("STOPPED") || msg.contains("Idle")) {
                        isBotRunning = false
                        resetRunButtonUI()
                    }
                }
            }
            else if (dataStr.startsWith("PID:")) {
                val parts = dataStr.replace("PID:", "").split(",")
                if (parts.size >= 3) {
                    val p = parts[0].toFloatOrNull() ?: 0f
                    val i = parts[1].toFloatOrNull() ?: 0f
                    val d = parts[2].toFloatOrNull() ?: 0f
                    runOnUiThread {
                        seekKp.progress = (p * 10).toInt()
                        seekKi.progress = (i * 10).toInt()
                        seekKd.progress = (d * 10).toInt()
                        updateLabels()
                    }
                }
            }
        }
    }

    private fun resetRunButtonUI() {
        btnRunToggle.text = getString(R.string.start_bot)
        btnRunToggle.setBackgroundColor("#4CAF50".toColorInt())
    }
    private fun updateLabels() {
        tvKp.text = getString(R.string.kp_label, seekKp.progress / 10f)
        tvKi.text = getString(R.string.ki_label, seekKi.progress / 10f)
        tvKd.text = getString(R.string.kd_label, seekKd.progress / 10f)
    }
    private fun sendPidToBot() {
        val payload = "PID:${seekKp.progress / 10f},${seekKi.progress / 10f},${seekKd.progress / 10f}".toByteArray()
        connectedPeripheral?.writeCharacteristic(nusServiceUuid, rxCharUuid, payload, WriteType.WITH_RESPONSE)
    }
    private fun sendCommand(cmd: String) {
        connectedPeripheral?.writeCharacteristic(nusServiceUuid, rxCharUuid, cmd.toByteArray(), WriteType.WITH_RESPONSE)
    }
    private fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                    ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }
    private fun requestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), 1)
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
        }
    }
}
