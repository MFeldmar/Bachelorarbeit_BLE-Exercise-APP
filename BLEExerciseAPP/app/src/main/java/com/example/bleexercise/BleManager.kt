package com.example.bleexercise

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGatt.GATT_SUCCESS
import android.bluetooth.BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
import android.bluetooth.BluetoothGattCharacteristic.PROPERTY_INDICATE
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * BLE-Manager für Scan, Verbindungsaufbau, GATT-Verwaltung und
 * Übertragung der Daten zwischen ESP32 und App.
 * Diese Klasse kapselt alle BLE-spezifischen Abläufe, um die UI-Logik
 * im ViewModel zu entlasten.
 */
class BleManager(private val context: Context) {

    companion object {
        private const val TAG = "BleManager"

        // UUIDs des proprietären ESP32-GATT-Services (RX/TX)
        val SERVICE_UUID: UUID =
            UUID.fromString("c58497fc-71b5-444a-bba6-3987bde7cb93")
        val RX_UUID: UUID =
            UUID.fromString("b912d280-a883-4fa6-b889-03f3ea88cd13")
        val TX_UUID: UUID =
            UUID.fromString("4b16914b-3de8-4ca0-aee1-810e80a6a0a7")

        // Client Characteristic Configuration Descriptor (CCCD)
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    // Callback-Schnittstellen zur Rückmeldung an das ViewModel
    var onScanResult: ((BluetoothDevice) -> Unit)? = null
    var onScanFinished: (() -> Unit)? = null
    var onConnectionStateChange: ((connected: Boolean, gattReady: Boolean) -> Unit)? = null
    var onStatusMessage: ((String) -> Unit)? = null
    var onSummaryTextReceived: ((String) -> Unit)? = null

    // System-Bluetoothinstanzen
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    // Scanner-Instanz und Status
    private var scanner: BluetoothLeScanner? = null
    private var isScanning = false

    // GATT-Verbindung und Characteristics
    private var bluetoothGatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    // ============================================================
    // BLE-Scanning
    // ============================================================

    /**
     * Startet den BLE-Scan und meldet gefundene Geräte über onScanResult.
     */
    fun startScan() {
        if (isScanning) return

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            onStatusMessage?.invoke("Bluetooth ist nicht aktiviert")
            return
        }

        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onStatusMessage?.invoke("BLE-Scanner nicht verfügbar")
            return
        }

        Log.d(TAG, "startScan()")
        onStatusMessage?.invoke("Scan gestartet…")
        isScanning = true
        scanner?.startScan(scanCallback)
    }

    /**
     * Stoppt den Scan und informiert UI über Abschluss.
     */
    fun stopScan() {
        if (!isScanning) return
        Log.d(TAG, "stopScan()")
        isScanning = false
        scanner?.stopScan(scanCallback)
        onStatusMessage?.invoke("Scan beendet")
        onScanFinished?.invoke()
    }

    /**
     * Callback für Scanergebnisse oder Fehlermeldungen.
     */
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            super.onScanResult(callbackType, result)
            val device = result?.device ?: return
            onScanResult?.invoke(device)
        }

        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            Log.w(TAG, "Scan fehlgeschlagen: errorCode=$errorCode")
            isScanning = false
            onStatusMessage?.invoke("Scan fehlgeschlagen (Code $errorCode)")
            onScanFinished?.invoke()
        }
    }

    // ============================================================
    // Verbindung & GATT-Verwaltung
    // ============================================================

    /**
     * Initiierung der GATT-Verbindung zu einem gefundenen BLE-Gerät.
     * Verwendet transport=LE, um Stabilität bei BLE 5 zu verbessern.
     */
    fun connectTo(device: BluetoothDevice) {
        stopScan()

        // Prüfung der CONNECT-Berechtigung ab Android 12+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasConnectPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasConnectPerm) {
                onStatusMessage?.invoke("BLUETOOTH_CONNECT-Berechtigung fehlt")
                onConnectionStateChange?.invoke(false, false)
                return
            }
        }

        Log.d(TAG, "connectTo(${device.address})")
        onStatusMessage?.invoke("Verbinde mit ${device.name ?: "Gerät"}…")

        bluetoothGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, false, gattCallback)
        }
    }

    /**
     * Trennt Verbindung vollständig und setzt interne GATT-Objekte zurück.
     */
    fun disconnect() {
        Log.d(TAG, "disconnect()")
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        rxCharacteristic = null
        txCharacteristic = null
        onConnectionStateChange?.invoke(false, false)
        onStatusMessage?.invoke("Verbindung getrennt")
    }

    /**
     * Zentrale Verwaltung aller GATT-relevanten Statusänderungen,
     * inklusive MTU-Verhandlung, Service Discovery,
     * Notification-Aktivierung und Datenempfang.
     */
    private val gattCallback = object : BluetoothGattCallback() {

        // ------------------------------------------------------------
        // Verbindungsstatus
        // ------------------------------------------------------------
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {
            super.onConnectionStateChange(gatt, status, newState)
            Log.d(TAG, "onConnectionStateChange: status=$status newState=$newState")

            if (newState == BluetoothProfile.STATE_CONNECTED && status == GATT_SUCCESS) {
                // Erste Maßnahme: MTU erhöhen, bevor Services gelesen werden.
                val mtuRequested = 100
                Log.d(TAG, "requestMtu($mtuRequested)")
                onStatusMessage?.invoke("Verbunden – MTU wird verhandelt…")
                gatt.requestMtu(mtuRequested)
                onConnectionStateChange?.invoke(true, false)

            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // Fehler- oder Normaltrennung
                if (status != GATT_SUCCESS) {
                    onStatusMessage?.invoke("Verbindungsfehler (Status $status)")
                } else {
                    onStatusMessage?.invoke("Verbindung getrennt")
                }
                onConnectionStateChange?.invoke(false, false)
                gatt.close()
            }
        }

        // ------------------------------------------------------------
        // MTU-Verhandlung
        // ------------------------------------------------------------
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)
            Log.d(TAG, "onMtuChanged: mtu=$mtu status=$status")

            if (status == GATT_SUCCESS) {
                onStatusMessage?.invoke("MTU=$mtu – Services werden gelesen…")
            } else {
                onStatusMessage?.invoke("MTU-Verhandlung fehlgeschlagen – lese Services…")
            }
            gatt.discoverServices()
        }

        // ------------------------------------------------------------
        // Service Discovery & Aktivieren der TX-Notifications
        // ------------------------------------------------------------
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            super.onServicesDiscovered(gatt, status)
            Log.d(TAG, "onServicesDiscovered: status=$status")

            if (status != GATT_SUCCESS) {
                onStatusMessage?.invoke("Services konnten nicht gelesen werden")
                onConnectionStateChange?.invoke(true, false)
                return
            }

            // Zugriff auf den proprietären Service
            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                onStatusMessage?.invoke("Erwarteter Service nicht gefunden")
                onConnectionStateChange?.invoke(true, false)
                return
            }

            // RX = senden, TX = empfangen
            rxCharacteristic = service.getCharacteristic(RX_UUID)
            txCharacteristic = service.getCharacteristic(TX_UUID)

            if (rxCharacteristic == null || txCharacteristic == null) {
                onStatusMessage?.invoke("RX/TX-Characteristics fehlen")
                onConnectionStateChange?.invoke(true, false)
                return
            }

            // Aktiviere Notifications/Indications
            val ok = gatt.setCharacteristicNotification(txCharacteristic, true)
            if (!ok) {
                onStatusMessage?.invoke("Konnte Notifications nicht aktivieren")
                onConnectionStateChange?.invoke(true, false)
                return
            }

            val descriptor = txCharacteristic?.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                val props = txCharacteristic!!.properties
                val enableValue =
                    if ((props and PROPERTY_NOTIFY) != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else if ((props and PROPERTY_INDICATE) != 0)
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    else
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE

                descriptor.value = enableValue
                gatt.writeDescriptor(descriptor)

            } else {
                onStatusMessage?.invoke("GATT bereit – Notifications evtl. inaktiv")
                onConnectionStateChange?.invoke(true, true)
            }
        }

        // Nach erfolgreichem CCCD-Write sind Notifications aktiv
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)
            if (descriptor.uuid == CCCD_UUID) {
                if (status == GATT_SUCCESS) {
                    onStatusMessage?.invoke("GATT bereit (Notifications aktiv)")
                    onConnectionStateChange?.invoke(true, true)
                } else {
                    onStatusMessage?.invoke("Notifications konnten nicht aktiviert werden")
                    onConnectionStateChange?.invoke(true, false)
                }
            }
        }

        // ------------------------------------------------------------
        // Empfang der Daten vom ESP32 (zwei Signaturvarianten)
        // ------------------------------------------------------------
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            handleValue(characteristic, value, "notify-2arg")
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleValue(characteristic, value, "notify-3arg")
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != GATT_SUCCESS) return
            val value = characteristic.value ?: return
            handleValue(characteristic, value, "read")
        }
    }

    /**
     * Verarbeitung eingehender Bytes vom ESP32.
     * SUM:…-Nachrichten werden an das ViewModel weitergeleitet.
     */
    private fun handleValue(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        source: String
    ) {
        val text = value.toString(Charsets.UTF_8).trim()
        Log.d(TAG, "Value erhalten[$source] (uuid=${characteristic.uuid}): '$text'")
        onStatusMessage?.invoke("RX: $text")

        if (characteristic.uuid == TX_UUID && text.startsWith("SUM:")) {
            onSummaryTextReceived?.invoke(text)
        }
    }

    // ============================================================
    // Senden von Befehlen an den ESP32
    // ============================================================

    /**
     * Generischer GATT-Write an die RX-Characteristic.
     */
    private fun sendCommand(command: String) {
        val gatt = bluetoothGatt
        val rx = rxCharacteristic

        if (gatt == null || rx == null) {
            onStatusMessage?.invoke("Nicht mit GATT/RX verbunden")
            return
        }

        rx.writeType = WRITE_TYPE_DEFAULT
        rx.value = command.toByteArray(Charsets.UTF_8)
        val success = gatt.writeCharacteristic(rx)

        if (!success) {
            onStatusMessage?.invoke("Senden fehlgeschlagen: $command")
        } else {
            onStatusMessage?.invoke("Gesendet: $command")
        }
    }

    /**
     * Drei programmabhängige Startbefehle.
     */
    fun sendStart(mode: TrainingMode) {
        val cmd = when (mode) {
            TrainingMode.WALK -> "START_WALK"
            TrainingMode.BIKE -> "START_BIKE"
            TrainingMode.SQUAT -> "START_SQUAT"
        }
        sendCommand(cmd)
    }

    /** Stoppt laufendes Programm. */
    fun sendStop() {
        sendCommand("STOP")
    }

    /** Fordert Zusammenfassung der Session vom ESP32 an. */
    fun sendReqSummary() {
        sendCommand("REQ_SUMMARY")
    }
}









