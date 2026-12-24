package com.phonecast.app

import org.json.JSONObject

data class QrPayload(
    val port: Int,
    val token: String,
    val hosts: List<String>,
    val usb: Boolean
) {
    companion object {
        fun parse(raw: String): QrPayload? {
            return try {
                val obj = JSONObject(raw)
                val port = obj.optInt("port", 8765)
                val token = obj.optString("token", "").trim()
                if (token.isEmpty()) return null
                val arr = obj.optJSONArray("hosts")
                val hosts = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val h = arr.optString(i, "").trim()
                        if (h.isNotEmpty() && !hosts.contains(h)) {
                            hosts.add(h)
                        }
                    }
                }
                if (hosts.isEmpty()) {
                    val single = obj.optString("host", "").trim()
                    if (single.isNotEmpty()) hosts.add(single)
                }
                if (hosts.isEmpty()) return null
                QrPayload(
                    port = port,
                    token = token,
                    hosts = hosts,
                    usb = obj.optBoolean("usb", false)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
