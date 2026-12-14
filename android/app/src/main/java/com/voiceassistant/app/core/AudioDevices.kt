package com.voiceassistant.app.core

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

object AudioDevices {
    private val nonMicInputTypes = setOf(
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_FM_TUNER,
        AudioDeviceInfo.TYPE_TV_TUNER,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX
    )

    fun list(context: Context, input: Boolean): List<AudioDeviceInfo> {
        val manager = context.getSystemService(AudioManager::class.java) ?: return emptyList()
        return manager.getDevices(if (input) AudioManager.GET_DEVICES_INPUTS else AudioManager.GET_DEVICES_OUTPUTS)
            .distinctBy { key(it) }
    }

    fun micInputs(context: Context): List<AudioDeviceInfo> =
        list(context, true).filter { it.type !in nonMicInputTypes }

    private fun address(device: AudioDeviceInfo): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) device.address else ""

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "内置麦克风"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 音频设备"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机麦"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 配件"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机麦"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙麦克风"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "模拟线路输入"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "数字线路输入"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI 输入"
        AudioDeviceInfo.TYPE_AUX_LINE -> "AUX 输入"
        AudioDeviceInfo.TYPE_IP -> "网络音频"
        AudioDeviceInfo.TYPE_BUS -> "总线音频"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "系统内录"
        AudioDeviceInfo.TYPE_TELEPHONY -> "通话音频"
        AudioDeviceInfo.TYPE_TV_TUNER -> "电视调谐器"
        AudioDeviceInfo.TYPE_FM_TUNER -> "调频调谐器"
        else -> "输入设备($type)"
    }

    fun key(device: AudioDeviceInfo): String = "${device.type}|${address(device)}|${device.productName}"

    fun label(device: AudioDeviceInfo?): String = device?.let {
        val name = it.productName?.toString()?.trim().orEmpty().ifEmpty { typeName(it.type) }
        val location = address(it)
        if (location.isBlank()) name else "$name · $location"
    } ?: "系统默认"

    fun describeInputs(context: Context): String {
        val inputs = list(context, true)
        if (inputs.isEmpty()) return "无（系统未枚举到任何输入设备）"
        return inputs.joinToString("；") { dev ->
            val rates = dev.sampleRates
            val rateText = if (rates.isEmpty()) "自适应" else rates.joinToString("/") + "Hz"
            "${label(dev)}[${typeName(dev.type)}, $rateText]"
        }
    }

    fun find(context: Context, input: Boolean, selected: String): AudioDeviceInfo? =
        if (selected.isBlank()) null else list(context, input).firstOrNull { key(it) == selected }
}
