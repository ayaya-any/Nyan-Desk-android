package com.nyandesk.android.core

import android.content.Context
import android.os.Build
import com.nyandesk.android.media.OpusAudioDecoder
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

enum class TouchControlMode(val label: String, val desc: String) {
    Trackpad("触控板模式", "单指滑控光标，单击左键，双指单击右键，双指滚动"),
    DirectTouch("直接触控", "点击位置即远程点击位置，长按右键，双指缩放"),
}

enum class ConnectionMode {
    DeviceId,
    DirectIp,
}

data class ServiceSettings(
    val enabled: Boolean = false,
    val serverHost: String = "",
    val signalPort: Int = ProtocolConstants.DEFAULT_SIGNAL_PORT,
    val stunPrimaryPort: Int = ProtocolConstants.DEFAULT_STUN_PRIMARY_PORT,
    val stunSecondaryPort: Int = ProtocolConstants.DEFAULT_STUN_SECONDARY_PORT,
    val relayPort: Int = ProtocolConstants.DEFAULT_RELAY_PORT,
    val preferP2p: Boolean = true,
    val useTls: Boolean = false,
    val certFingerprint: String = "",
    val accountToken: String = "",
    val accountUsername: String = "",
    val accountDisplayName: String = "",
) {
    val isRelayConfigured: Boolean
        get() = enabled && serverHost.isNotBlank()

    val hasAccountSession: Boolean
        get() = accountToken.isNotBlank() && accountUsername.isNotBlank()
}

data class ControlPreferences(
    val preferredCodec: VideoCodecType = VideoCodecType.H264,
    val autoSelectCodec: Boolean = true,
    val qualityPreset: QualityPreset = QualityPreset.Balanced,
    val dynamicQualityMode: DynamicQualityMode = DynamicQualityMode.Balanced,
    val targetFps: Int = 30,
    val audioEnabled: Boolean = true,
    val preferredAudioCodec: AudioCodecType = if (OpusAudioDecoder.isSupported()) AudioCodecType.Opus else AudioCodecType.ImaAdpcm,
    val clipboardEnabled: Boolean = true,
    val touchMode: TouchControlMode = TouchControlMode.Trackpad,
) {
    fun toSessionConfig(): SessionConfigMsg = SessionConfigMsg(
        preferredCodec = preferredCodec,
        quality = qualityPreset,
        targetFps = targetFps,
        audioEnabled = audioEnabled,
        clipboardEnabled = clipboardEnabled,
        preferredAudioCodec = if (preferredAudioCodec == AudioCodecType.Opus && !OpusAudioDecoder.isSupported()) {
            AudioCodecType.ImaAdpcm
        } else {
            preferredAudioCodec
        },
    )
}

data class RecentConnection(
    val id: String,
    val label: String,
    val mode: ConnectionMode,
    val target: String, // 9-digit deviceId or IP/hostname
    val port: Int = ProtocolConstants.DEFAULT_LISTEN_PORT,
    val lastConnectedMs: Long = System.currentTimeMillis(),
)

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nyan_desk_android", Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            val existing = prefs.getString("device_id", null)
            if (!existing.isNullOrBlank() && existing.length == 9) return existing
            val generated = (100_000_000 + SecureRandom().nextInt(900_000_000)).toString()
            prefs.edit().putString("device_id", generated).apply()
            return generated
        }

    var clientName: String
        get() = prefs.getString("client_name", null)?.takeIf { it.isNotBlank() }
            ?: (Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-NyanDesk")
        set(value) {
            prefs.edit().putString("client_name", value.trim()).apply()
        }

    // ---- TOFU Trusted Host Identity Fingerprints (ECDSA-P256 SHA-256) ----

    fun getTrustedHostFingerprint(hostKey: String): String? {
        if (hostKey.isBlank()) return null
        val map = loadTrustedHostsMap()
        return map[hostKey]
    }

    fun trustHostFingerprint(hostKey: String, fingerprint: String) {
        if (hostKey.isBlank() || fingerprint.isBlank()) return
        val map = loadTrustedHostsMap().toMutableMap()
        map[hostKey] = fingerprint
        saveTrustedHostsMap(map)
    }

    fun clearTrustedHosts() {
        prefs.edit().remove("tofu_trusted_hosts").apply()
    }

    fun trustedHostsCount(): Int = loadTrustedHostsMap().size

    private fun loadTrustedHostsMap(): Map<String, String> {
        val raw = prefs.getString("tofu_trusted_hosts", null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun saveTrustedHostsMap(map: Map<String, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        prefs.edit().putString("tofu_trusted_hosts", obj.toString()).apply()
    }

    fun loadServiceSettings(): ServiceSettings = ServiceSettings(
        enabled = prefs.getBoolean("svc_enabled", false),
        serverHost = prefs.getString("svc_host", "") ?: "",
        signalPort = prefs.getInt("svc_signal_port", ProtocolConstants.DEFAULT_SIGNAL_PORT),
        stunPrimaryPort = prefs.getInt("svc_stun_p", ProtocolConstants.DEFAULT_STUN_PRIMARY_PORT),
        stunSecondaryPort = prefs.getInt("svc_stun_s", ProtocolConstants.DEFAULT_STUN_SECONDARY_PORT),
        relayPort = prefs.getInt("svc_relay_port", ProtocolConstants.DEFAULT_RELAY_PORT),
        preferP2p = prefs.getBoolean("svc_prefer_p2p", true),
        useTls = prefs.getBoolean("svc_use_tls", false),
        certFingerprint = prefs.getString("svc_cert_fp", "") ?: "",
        accountToken = prefs.getString("svc_account_token", "") ?: "",
        accountUsername = prefs.getString("svc_account_username", "") ?: "",
        accountDisplayName = prefs.getString("svc_account_display_name", "") ?: "",
    )

    fun saveServiceSettings(s: ServiceSettings) {
        prefs.edit()
            .putBoolean("svc_enabled", s.enabled)
            .putString("svc_host", s.serverHost.trim())
            .putInt("svc_signal_port", s.signalPort)
            .putInt("svc_stun_p", s.stunPrimaryPort)
            .putInt("svc_stun_s", s.stunSecondaryPort)
            .putInt("svc_relay_port", s.relayPort)
            .putBoolean("svc_prefer_p2p", s.preferP2p)
            .putBoolean("svc_use_tls", s.useTls)
            .putString("svc_cert_fp", NyanCrypto.normalizeFingerprint(s.certFingerprint))
            .putString("svc_account_token", s.accountToken.trim())
            .putString("svc_account_username", s.accountUsername.trim())
            .putString("svc_account_display_name", s.accountDisplayName.trim())
            .apply()
    }

    fun loadControlPreferences(): ControlPreferences {
        val defaultAudioCodec = if (OpusAudioDecoder.isSupported()) AudioCodecType.Opus.code else AudioCodecType.ImaAdpcm.code
        return ControlPreferences(
            preferredCodec = VideoCodecType.fromCode(prefs.getInt("ctrl_codec", VideoCodecType.H264.code)),
            autoSelectCodec = prefs.getBoolean("ctrl_auto_codec", true),
            qualityPreset = QualityPreset.fromCode(prefs.getInt("ctrl_quality", QualityPreset.Balanced.code)),
            dynamicQualityMode = DynamicQualityMode.fromCode(prefs.getInt("ctrl_dq_mode", DynamicQualityMode.Balanced.code)),
            targetFps = prefs.getInt("ctrl_fps", 30),
            audioEnabled = prefs.getBoolean("ctrl_audio", true),
            preferredAudioCodec = AudioCodecType.fromCode(prefs.getInt("ctrl_audio_codec", defaultAudioCodec)),
            clipboardEnabled = prefs.getBoolean("ctrl_clipboard", true),
            touchMode = TouchControlMode.entries.getOrElse(prefs.getInt("ctrl_touch_mode", 0)) {
                TouchControlMode.Trackpad
            },
        )
    }

    fun saveControlPreferences(c: ControlPreferences) {
        prefs.edit()
            .putInt("ctrl_codec", c.preferredCodec.code)
            .putBoolean("ctrl_auto_codec", c.autoSelectCodec)
            .putInt("ctrl_quality", c.qualityPreset.code)
            .putInt("ctrl_dq_mode", c.dynamicQualityMode.code)
            .putInt("ctrl_fps", c.targetFps)
            .putBoolean("ctrl_audio", c.audioEnabled)
            .putInt("ctrl_audio_codec", c.preferredAudioCodec.code)
            .putBoolean("ctrl_clipboard", c.clipboardEnabled)
            .putInt("ctrl_touch_mode", c.touchMode.ordinal)
            .apply()
    }

    fun loadRecentConnections(): List<RecentConnection> {
        val raw = prefs.getString("recent_connections", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val mode = if (o.optString("mode") == "direct") ConnectionMode.DirectIp else ConnectionMode.DeviceId
                    add(
                        RecentConnection(
                            id = o.optString("id"),
                            label = o.optString("label"),
                            mode = mode,
                            target = o.optString("target"),
                            port = o.optInt("port", ProtocolConstants.DEFAULT_LISTEN_PORT),
                            lastConnectedMs = o.optLong("ts", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun recordRecentConnection(entry: RecentConnection): List<RecentConnection> {
        val updated = (listOf(entry) + loadRecentConnections().filterNot { it.id == entry.id }).take(12)
        saveRecentConnections(updated)
        return updated
    }

    fun removeRecentConnection(id: String): List<RecentConnection> {
        val updated = loadRecentConnections().filterNot { it.id == id }
        saveRecentConnections(updated)
        return updated
    }

    private fun saveRecentConnections(list: List<RecentConnection>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("label", item.label)
                    put("mode", if (item.mode == ConnectionMode.DirectIp) "direct" else "device")
                    put("target", item.target)
                    put("port", item.port)
                    put("ts", item.lastConnectedMs)
                },
            )
        }
        prefs.edit().putString("recent_connections", arr.toString()).apply()
    }
}

fun formatDeviceIdDisplay(raw: String): String {
    val digits = raw.filter { it.isDigit() }
    return if (digits.length == 9) {
        "${digits.substring(0, 3)} ${digits.substring(3, 6)} ${digits.substring(6, 9)}"
    } else {
        raw.trim()
    }
}
