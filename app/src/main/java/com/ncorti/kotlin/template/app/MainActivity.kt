package com.example.da14585clock // <-- 請改為你專案原本的 package 名稱

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.*
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.*

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    companion object {
        val CTRL_SVC_UUID: UUID = UUID.fromString("00001f10-0000-1000-8000-00805f9b34fb")
        val CTRL_CHAR_UUID: UUID = UUID.fromString("00001f1f-0000-1000-8000-00805f9b34fb")
        val AUX_SVC_UUID: UUID = UUID.fromString("0000221f-0000-1000-8000-00805f9b34fb")
        val AUX_CHAR_UUID: UUID = UUID.fromString("0000331f-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private lateinit var tvStatus: TextView
    private lateinit var etPrefix: EditText
    private lateinit var btnScan: Button
    private lateinit var btnDisconnect: Button
    private lateinit var btnSyncTime: Button
    private lateinit var btnTimeMode: Button
    private lateinit var btnRefresh: Button
    private lateinit var etCustomHex: EditText
    private lateinit var btnSendHex: Button
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
    }
    private var bluetoothGatt: BluetoothGatt? = null
    private var ctrlChar: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private val foundDevices = LinkedHashMap<String, BluetoothDevice>()

    // 序列寫入佇列，確保連續發送 DD 與 E2 時不會互相覆蓋
    private val writeQueue: Queue<Pair<ByteArray, Long>> = LinkedList()
    private var isWriting = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms.values.all { it }) {
            startBleScan()
        } else {
            log("錯誤：未授予藍牙或定位權限，無法掃描裝置。")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etPrefix = findViewById(R.id.etPrefix)
        btnScan = findViewById(R.id.btnScan)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        btnSyncTime = findViewById(R.id.btnSyncTime)
        btnTimeMode = findViewById(R.id.btnTimeMode)
        btnRefresh = findViewById(R.id.btnRefresh)
        etCustomHex = findViewById(R.id.etCustomHex)
        btnSendHex = findViewById(R.id.btnSendHex)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        btnScan.setOnClickListener { checkPermissionsAndScan() }
        btnDisconnect.setOnClickListener { disconnectGatt() }

        // 1. 一鍵對時 (0xDD + 4-Byte Big-Endian 本地時間戳) + 刷新螢幕 (0xE2)
        btnSyncTime.setOnClickListener {
            val nowMs = System.currentTimeMillis()
            val utcSec = nowMs / 1000L
            val offsetSec = TimeZone.getDefault().getOffset(nowMs) / 1000L
            val localSec = utcSec + offsetSec

            log("當前時間戳: $utcSec，本地時區調整後: $localSec")
            val timePacket = ByteBuffer.allocate(5)
                .order(ByteOrder.BIG_ENDIAN)
                .put(0xDD.toByte())
                .putInt(localSec.toInt())
                .array()

            enqueueWrite(timePacket, 150L)
            enqueueWrite(byteArrayOf(0xE2.toByte()), 0L)
        }

        // 2. 切換時間模式 (0xE1 0x02) + 刷新螢幕 (0xE2)
        btnTimeMode.setOnClickListener {
            enqueueWrite(byteArrayOf(0xE1.toByte(), 0x02.toByte()), 150L)
            enqueueWrite(byteArrayOf(0xE2.toByte()), 0L)
        }

        // 3. 僅刷新螢幕 (0xE2)
        btnRefresh.setOnClickListener {
            enqueueWrite(byteArrayOf(0xE2.toByte()), 0L)
        }

        // 4. 自訂 Hex 發送
        btnSendHex.setOnClickListener {
            val clean = etCustomHex.text.toString().replace(Regex("[^0-9a-fA-F]"), "")
            if (clean.isEmpty() || clean.length % 2 != 0) {
                log("格式錯誤：請輸入偶數長度的 Hex 字串")
                return@setOnClickListener
            }
            val bytes = ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            enqueueWrite(bytes, 0L)
        }
    }

    private fun checkPermissionsAndScan() {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            log("錯誤：請先開啟手機藍牙功能。")
            return
        }

        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startBleScan()
        }
    }

    private fun startBleScan() {
        if (isScanning) return
        val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        foundDevices.clear()
        isScanning = true
        btnScan.isEnabled = false
        log("正在掃描藍牙裝置 (3 秒)...")

        scanner.startScan(scanCallback)
        mainHandler.postDelayed({
            if (isScanning) {
                scanner.stopScan(scanCallback)
                isScanning = false
                btnScan.isEnabled = true
                showDevicePickerDialog()
            }
        }, 3000L)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = device.name ?: return
            val prefix = etPrefix.text.toString().trim()
            if (prefix.isEmpty() || name.startsWith(prefix, ignoreCase = true)) {
                foundDevices[device.address] = device
            }
        }
    }

    private fun showDevicePickerDialog() {
        if (foundDevices.isEmpty()) {
            log("找不到符合的裝置，請確認電路板已上電並處於廣播狀態。")
            return
        }
        val deviceList = foundDevices.values.toList()
        val labels = deviceList.map { "${it.name} (${it.address})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("選擇要連線的 DA14585 裝置")
            .setItems(labels) { _, which ->
                connectToDevice(deviceList[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun connectToDevice(device: BluetoothDevice) {
        log("正在連線至 ${device.name} (${device.address})...")
        bluetoothGatt?.close()
        bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun disconnectGatt() {
        bluetoothGatt?.disconnect()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                runOnUiThread {
                    tvStatus.text = "狀態：已連線 (${gatt.device.name})"
                    log("GATT 連線成功，正在探索服務...")
                }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                runOnUiThread {
                    tvStatus.text = "狀態：未連線"
                    setConnectedUI(false)
                    log("裝置已中斷連線。")
                }
                ctrlChar = null
                writeQueue.clear()
                isWriting = false
                gatt.close()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { log("探索服務失敗 (status=$status)") }
                return
            }

            val ctrlService = gatt.getService(CTRL_SVC_UUID)
            ctrlChar = ctrlService?.getCharacteristic(CTRL_CHAR_UUID)

            // 若存在 0x221F / 0x331F 則嘗試開啟 Notify 監聽
            val auxChar = gatt.getService(AUX_SVC_UUID)?.getCharacteristic(AUX_CHAR_UUID)
            if (auxChar != null && (auxChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                gatt.setCharacteristicNotification(auxChar, true)
                auxChar.getDescriptor(CCCD_UUID)?.let { desc ->
                    writeDescriptorCompat(gatt, desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                }
            }

            runOnUiThread {
                if (ctrlChar != null) {
                    log("主控制通道 0x1F10 / 0x1F1F 就緒！")
                    setConnectedUI(true)
                } else {
                    log("錯誤：找不到 0x1F1F 控制特徵值。")
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val delay = currentPostDelayMs
            mainHandler.postDelayed({
                isWriting = false
                processNextWrite()
            }, delay)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            runOnUiThread { log("<< [Notify] ${data.toHex()}") }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            runOnUiThread { log("<< [Notify] ${value.toHex()}") }
        }
    }

    private var currentPostDelayMs = 0L

    private fun enqueueWrite(bytes: ByteArray, postDelayMs: Long) {
        writeQueue.add(Pair(bytes, postDelayMs))
        if (!isWriting) processNextWrite()
    }

    private fun processNextWrite() {
        val gatt = bluetoothGatt ?: return
        val char = ctrlChar ?: return
        val next = writeQueue.poll() ?: return

        isWriting = true
        val (bytes, delayMs) = next
        currentPostDelayMs = delayMs

        val writeType = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(char, bytes, writeType)
        } else {
            @Suppress("DEPRECATION")
            char.value = bytes
            char.writeType = writeType
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(char)
        }
        runOnUiThread { log(">> [TX 1F1F] ${bytes.toHex()}") }
    }

    private fun writeDescriptorCompat(gatt: BluetoothGatt, desc: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(desc, value)
        } else {
            @Suppress("DEPRECATION")
            desc.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(desc)
        }
    }

    private fun setConnectedUI(connected: Boolean) {
        btnScan.isEnabled = !connected
        btnDisconnect.isEnabled = connected
        btnSyncTime.isEnabled = connected
        btnTimeMode.isEnabled = connected
        btnRefresh.isEnabled = connected
        etCustomHex.isEnabled = connected
        btnSendHex.isEnabled = connected
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        tvLog.append("[$ts] $msg\n")
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        super.onDestroy()
        bluetoothGatt?.close()
    }
}