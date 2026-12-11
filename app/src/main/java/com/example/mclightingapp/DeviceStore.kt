package com.example.mclightingapp

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

internal fun DevListItem.sameDevice(other: DevListItem): Boolean =
    if (deviceId != null && other.deviceId != null) deviceId == other.deviceId
    else deviceId == null && other.deviceId == null && ip.trimStart('/') == other.ip.trimStart('/')

internal fun List<DevListItem>.withObservation(device: DevListItem, add: Boolean): List<DevListItem> {
    val index = indexOfFirst { it.sameDevice(device) }.takeIf { it >= 0 }
        ?: if (device.deviceId != null) indexOfFirst {
            it.deviceId == null && it.ip.trimStart('/') == device.ip
        }.takeIf { it >= 0 } else null
    if (index == null) return if (add) this + device else this
    return toMutableList().apply {
        this[index] = device.copy(userName = this[index].userName, mac = this[index].mac)
    }
}

internal class DeviceStore(context: Context) {
    private val prefs = context.getSharedPreferences(WiFiConstants.SAVED_DEVICE_PREFERENCES, Context.MODE_PRIVATE)
    private val gson = Gson()
    private val listKey = "devices_v2"

    fun devices(): List<DevListItem> {
        val stored = prefs.getString(listKey, null)
        if (stored != null) {
            val type = object : TypeToken<List<DevListItem>>() {}.type
            return gson.fromJson<List<DevListItem>>(stored, type).orEmpty()
        }
        val legacy = generateSequence(1) { it + 1 }.map {
            read("${WiFiConstants.DEVICE_LIST_ITEM}_$it")
        }.takeWhile { it != null }.filterNotNull().toList()
        return legacy.map { it.copy(ip = it.ip.trimStart('/')) }.distinctBy { it.ip }
    }

    fun save(devices: List<DevListItem>, removed: DevListItem? = null) {
        val previous = last()
        val updated = previous?.let { old ->
            devices.firstOrNull { it.sameDevice(old) } ?: devices.firstOrNull {
                old.deviceId == null && it.ip == old.ip
            }
        }
        prefs.edit().putString(listKey, gson.toJson(devices)).apply {
            if (updated != null) putString(WiFiConstants.LAST_DEVICE, gson.toJson(updated))
            else if (previous != null && removed?.sameDevice(previous) == true) remove(WiFiConstants.LAST_DEVICE)
        }.apply()
    }

    fun last(): DevListItem? = read(WiFiConstants.LAST_DEVICE)?.let { it.copy(ip = it.ip.trimStart('/')) }

    fun select(device: DevListItem) {
        prefs.edit().putString(WiFiConstants.LAST_DEVICE, gson.toJson(device)).apply()
    }

    private fun read(key: String): DevListItem? =
        prefs.getString(key, null)?.let { gson.fromJson(it, DevListItem::class.java) }
}
