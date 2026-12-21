package com.myAllVideoBrowser.util

class VideoUtils {
    companion object {
        fun parseRequestHeadersToMap(headersJson: String): Map<String, String> {
            val map = mutableMapOf<String, String>()
            if (headersJson.isBlank()) return map
            try {
                val cleanedJson = headersJson.replace("\\/", "/")
                val jsonObject = org.json.JSONObject(cleanedJson)

                val requestObj = jsonObject.optJSONObject("request")
                if (requestObj != null) {
                    val keys = requestObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = requestObj.optString(key)
                        if (value.isNotEmpty() && value != "null") {
                            map[key] = value.replace("\\/", "/")
                        }
                    }
                } else {
                    val keys = jsonObject.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key != "type" && key != "response") {
                            val value = jsonObject.optString(key)
                            if (value.isNotEmpty() && value != "null") {
                                map[key] = value.replace("\\/", "/")
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                try {
                    val jsonObject = org.json.JSONObject(headersJson.replace("\\/", "/"))
                    val keys = jsonObject.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key != "type") {
                            val value = jsonObject.optString(key)
                            if (value.isNotEmpty() && value != "null") {
                                map[key] = value.replace("\\/", "/")
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return map
        }

        fun parseInterceptorType(headersJson: String): String {
            if (headersJson.isBlank()) return "unknown"
            try {
                val cleanedJson = headersJson.replace("\\/", "/")
                val jsonObject = org.json.JSONObject(cleanedJson)
                val type = jsonObject.optString("type", "unknown")
                if (type.isNotEmpty() && type != "null") {
                    return type
                }
            } catch (_: Exception) {
            }
            return "unknown"
        }

        fun parseResponseHeadersToMap(headersJson: String): Map<String, String> {
            val map = mutableMapOf<String, String>()
            if (headersJson.isBlank()) return map
            try {
                val cleanedJson = headersJson.replace("\\/", "/")
                val jsonObject = org.json.JSONObject(cleanedJson)

                val responseObj = jsonObject.optJSONObject("response")
                if (responseObj != null) {
                    val keys = responseObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = responseObj.optString(key)
                        if (value.isNotEmpty() && value != "null") {
                            map[key.lowercase()] = value.replace("\\/", "/")
                        }
                    }
                } else {
                    val keys = jsonObject.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        if (key != "request" && key != "type") {
                            val value = jsonObject.optString(key)
                            if (value.isNotEmpty() && value != "null") {
                                map[key.lowercase()] = value.replace("\\/", "/")
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                try {
                    val jsonObject = org.json.JSONObject(headersJson.replace("\\/", "/"))
                    val keys = jsonObject.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = jsonObject.optString(key)
                        if (value.isNotEmpty() && value != "null") {
                            map[key.lowercase()] = value.replace("\\/", "/")
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return map
        }
    }
}