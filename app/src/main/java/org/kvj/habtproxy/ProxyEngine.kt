package org.kvj.habtproxy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.text.TextUtils
import android.util.Base64
import android.util.Log
import android.util.SparseArray
import androidx.core.content.ContextCompat.getSystemService
import androidx.core.util.forEach
import androidx.core.util.keyIterator
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Date

private val TAG = "ProxyEngine"

fun <K> Map<K, ByteArray>.contentMapEquals(other: Map<K, ByteArray>): Boolean {
    if (keys == other.keys) {
        if (keys.any { !get(it).contentEquals(other[it]) }) {
            return false;
        }
    } else {
        return false;
    }
    return true;
}

fun SparseArray<ByteArray>.contentMapEquals(other: SparseArray<ByteArray>): Boolean {
    val list = keyIterator().asSequence().toList()
    if (list == other.keyIterator().asSequence().toList()) {
        if (list.any { !get(it).contentEquals(other[it]) }) {
            return false;
        }
    } else {
        return false;
    }
    return true;
}

/**
 * Scan and upload, one cycle at a time. Shared by ProxyService, which decides when a
 * cycle runs; nothing in here loops or sleeps between cycles.
 */
class ProxyEngine(private val applicationContext: Context) {

    private val bluetoothAdapter: BluetoothAdapter by lazy {
        val bluetoothManager = getSystemService(applicationContext, BluetoothManager::class.java) as BluetoothManager
        bluetoothManager.adapter
    }

    private val bleScanner by lazy {
        bluetoothAdapter.bluetoothLeScanner
    }

    private val preferences by lazy {
        PreferenceManager.getDefaultSharedPreferences(applicationContext)
    }

    private val discoveryResults by lazy {
        DiscoveryResults.instance
    }

    suspend fun uploadData(): Boolean {
        val webhook = preferences.getString(applicationContext, R.string.settings_webhook, 0)
        if (TextUtils.isEmpty(webhook)) {
            Log.w(TAG, "uploadData(): No webhook set")
            return false
        }
        val now = Date().time
        val uploadInterval = preferences.getInt(applicationContext, R.string.settings_upload_inteval, R.string.settings_upload_inteval_def)
        if (now - discoveryResults.lastUploadTimestamp < uploadInterval) {
            Log.d(TAG, "uploadData(): Skip upload due to the uploadInterval $uploadInterval s")
            return true
        }
        val arr = JSONArray()
        discoveryResults.discoveredRecords.forEach {
            if (it.value.timestamp >= discoveryResults.lastUploadTimestamp) {
                val obj = JSONObject()
                obj.put("address", it.key)
                obj.put("name", it.value.name)
                obj.put("rssi", it.value.rssi)
                obj.put("tx_power", it.value.txPower)
                obj.put("timestamp", it.value.timestamp)
                it.value.record.serviceUuids?.let {
                    val uuids = JSONArray()
                    it.forEach { uuids.put(it.uuid.toString()) }
                    obj.put("service_uuids", uuids)
                }
                it.value.record.serviceData?.let {
                    val serviceData = JSONObject()
                    it.forEach {
                        serviceData.put(it.key.uuid.toString(), Base64.encodeToString(it.value, Base64.DEFAULT))
                    }
                    obj.put("service_data", serviceData)
                }
                it.value.record.manufacturerSpecificData?.let {
                    val mData = JSONObject()
                    it.forEach { key, value ->
                        mData.put(key.toString(), Base64.encodeToString(value, Base64.DEFAULT))
                    }
                    obj.put("manufacturer_data", mData)
                }
                arr.put(obj)
            }
        }
        // Posted even when empty: Home Assistant stamps its Last Update sensor on every
        // post, so an empty one is the heartbeat that tells a quiet proxy from a dead one.
        val result = withContext(Dispatchers.IO) {
            val conn = URL(webhook).openConnection() as HttpURLConnection
            try {
                conn.doOutput = true
                conn.setChunkedStreamingMode(0)
                conn.requestMethod = "POST"
                conn.addRequestProperty("content-type", "application/json")
                conn.outputStream.bufferedWriter().let {
                    it.write(arr.toString())
                    it.close()
                }
                conn.inputStream.bufferedReader().let {
                    val text = it.readText()
                    it.close()
                    text
                }
                discoveryResults.lastUploadTimestamp = now
            } catch (e: Exception) {
                Log.e(TAG, "Error sending data via webhook", e)
                null
            } finally {
                conn.disconnect()
            }
        }
        Log.d(TAG, "Webhook send result: $result")
        return result == null
    }

    /**
     * Builds the scan filters from the address allow-list preference.
     *
     * Filtering here rather than after the fact means the framework - and on
     * most chipsets the Bluetooth controller itself - discards advertisements
     * from everything else, so a phone carried through a busy place neither
     * wakes the app for every passing device nor uploads them.
     *
     * An empty or absent preference returns an empty list, which is what
     * startScan() treats as "no filtering", preserving the previous behaviour.
     */
    private fun addressFilters(): List<ScanFilter> {
        val configured = preferences.getString(applicationContext, R.string.settings_address_filter, 0)
        if (TextUtils.isEmpty(configured)) return emptyList()
        val (valid, invalid) = configured!!.split(Regex("[,;\\s]+"))
            .filter { it.isNotBlank() }
            .map { it.trim().uppercase() }
            .partition { BluetoothAdapter.checkBluetoothAddress(it) }
        if (invalid.isNotEmpty()) {
            Log.w(TAG, "addressFilters(): ignoring malformed addresses: $invalid")
        }
        return valid.map { ScanFilter.Builder().setDeviceAddress(it).build() }
    }

    @SuppressLint("MissingPermission")
    suspend fun executeScan(): Boolean {
        if (!applicationContext.hasRequiredRuntimePermissions()) {
            Log.w(TAG, "No runtime permissions")
            return false
        }
        if (!bluetoothAdapter.isEnabled) {
            Log.w(TAG, "Bluetooth adapter disabled")
            return false
        }
        val devicesFound = mutableSetOf<String>()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
//                Log.d(TAG, "onScanResult(): $result / $callbackType")
                result?.let { result ->
                    result.scanRecord?.let { record ->
                        val address = result.device.address.uppercase()
                        devicesFound.add(address)
                        if (!discoveryResults.discoveredRecords.containsKey(address)) {
                            discoveryResults.discoveredRecords[address] = DiscoveredDevice(record, result.rssi, result.txPower, record.deviceName)
                            Log.d(TAG, "onScanResult(): New entry[$address]: ${discoveryResults.discoveredRecords[address]}")
                        } else {
                            if (discoveryResults.discoveredRecords[address]?.updateMaybe(record, result.rssi, result.txPower, record.deviceName) == true) {
                                Log.d(TAG, "onScanResult(): Updated entry[$address]: ${discoveryResults.discoveredRecords[address]}")
                            }
                        }
                        record
                    }
                }
//                Log.d(TAG, "onScanResult(): New cache: $discoveredRecords")
            }
        }
        val filters = addressFilters()
        bleScanner.startScan(filters, settings, callback)
        val scanDuration = preferences.getInt(applicationContext, R.string.settings_scan_duration, R.string.settings_scan_duration_def)
        Log.d(TAG, "Scan has started for $scanDuration s, filters: ${filters.size}")
        withContext(Dispatchers.IO) {
            Thread.sleep(1000L * scanDuration)
        }
        bleScanner.stopScan(callback)
        Log.d(TAG, "Scan has finished")
        if (devicesFound.isNotEmpty()) {
            updateNotification(applicationContext, "Devices discovered: ${devicesFound.size}")
        }
        return true
    }
}
