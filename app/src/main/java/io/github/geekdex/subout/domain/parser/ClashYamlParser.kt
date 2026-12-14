package io.github.geekdex.subout.domain.parser

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.github.geekdex.subout.domain.model.ProxyNode
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

/**
 * 解析 Clash / ClashMeta (Mihomo) YAML 订阅内容并转换为 sing-box outbound 格式。
 */
internal object ClashYamlParser {

    private val gson = Gson()

    private val loadSettings: LoadSettings = LoadSettings.builder()
        .setAllowDuplicateKeys(true)
        .setMaxAliasesForCollections(100)
        .setCodePointLimit(10 * 1024 * 1024) // 10 MB，兼容大型机场订阅
        .build()

    private val PROXIES_KEY_REGEX = Regex("(?m)^\\s*(?:proxies|Proxy)\\s*:")
    private val BARE_PROXY_LIST_REGEX = Regex("(?m)^\\s*-\\s*(?:\\{.*\\btype\\s*:|(?:name|type)\\s*:)")

    fun looksLikeClashYaml(content: String): Boolean {
        val trimmed = content.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return false
        // JSON is handled by parseSingBoxJson first
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
        return PROXIES_KEY_REGEX.containsMatchIn(trimmed) || BARE_PROXY_LIST_REGEX.containsMatchIn(trimmed)
    }

    fun parse(content: String): Pair<List<ProxyNode>, List<String>>? {
        val trimmed = content.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return null

        val parsedRoot = try {
            Load(loadSettings).loadFromString(trimmed)
        } catch (_: Exception) {
            return null
        } ?: return null

        val proxyList: List<*> = when (parsedRoot) {
            is Map<*, *> -> {
                (parsedRoot["proxies"] as? List<*>)
                    ?: (parsedRoot["Proxy"] as? List<*>)
                    ?: return null
            }
            is List<*> -> parsedRoot
            else -> return null
        }

        val rawNodes = mutableListOf<ProxyNode>()
        val skipped = mutableListOf<String>()

        for (item in proxyList) {
            val map = item as? Map<*, *> ?: continue
            val node = try {
                convertProxy(map)
            } catch (_: Exception) {
                null
            } ?: continue

            if (node.isAnnouncement()) {
                skipped.add(node.tag)
            } else {
                rawNodes.add(node)
            }
        }

        return Pair(rawNodes, skipped)
    }

    private fun convertProxy(map: Map<*, *>): ProxyNode? {
        val type = map.str("type")?.lowercase() ?: return null
        val server = map.str("server") ?: return null
        if (server.isBlank()) return null

        val port = map.int("port") ?: return null
        if (port !in 1..65535) return null

        val tag = map.str("name")?.ifBlank { null } ?: "$server:$port"
        val skipCertVerify = map.bool("skip-cert-verify", "skip_cert_verify", "allow-insecure", "insecure") ?: false
        val clientFingerprint = map.str("client-fingerprint", "client_fingerprint", "fingerprint")
        val alpn = map.strList("alpn")

        return when (type) {
            "vless" -> convertVless(map, tag, server, port, skipCertVerify, clientFingerprint, alpn)
            "vmess" -> convertVmess(map, tag, server, port, skipCertVerify, clientFingerprint, alpn)
            "trojan" -> convertTrojan(map, tag, server, port, skipCertVerify, clientFingerprint, alpn)
            "ss", "shadowsocks" -> convertShadowsocks(map, tag, server, port)
            "hysteria2", "hy2" -> convertHysteria2(map, tag, server, port, skipCertVerify, alpn)
            "hysteria", "hy" -> convertHysteria(map, tag, server, port, skipCertVerify, alpn)
            "tuic" -> convertTuic(map, tag, server, port, skipCertVerify, alpn)
            "anytls" -> convertAnyTls(map, tag, server, port, skipCertVerify, clientFingerprint, alpn)
            "socks5", "socks" -> convertSocks(map, tag, server, port)
            "http", "https" -> convertHttp(map, type, tag, server, port, skipCertVerify, alpn)
            else -> null
        }
    }

    private fun convertVless(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        clientFingerprint: String?,
        alpn: List<String>
    ): ProxyNode? {
        val uuid = map.str("uuid") ?: return null
        if (uuid.isBlank()) return null

        val rawFlow = map.str("flow")
        val flow = rawFlow?.removeSuffix("-udp443")?.ifBlank { null }
        val packetEncoding = map.str("packet-encoding", "packet_encoding") ?: "xudp"

        val realityOpts = map.map("reality-opts", "reality_opts")
        val tlsEnabled = map.bool("tls") ?: (realityOpts != null)
        val sni = map.str("servername", "sni")
            ?: extractTransportHost(map)
            ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = if (tlsEnabled) {
            buildTlsObject(
                sni = sni,
                insecure = skipCertVerify,
                alpn = alpn,
                clientFingerprint = clientFingerprint,
                realityOpts = realityOpts
            )
        } else null

        val transportObj = parseTransport(map)

        val outbound = JsonObject().apply {
            addProperty("type", "vless")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("uuid", uuid)
            if (!flow.isNullOrEmpty()) addProperty("flow", flow)
            if (tlsObj != null) add("tls", tlsObj)
            addProperty("packet_encoding", packetEncoding)
            if (transportObj != null) add("transport", transportObj)
        }

        return ProxyNode(tag, "vless", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertVmess(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        clientFingerprint: String?,
        alpn: List<String>
    ): ProxyNode? {
        val uuid = map.str("uuid") ?: return null
        if (uuid.isBlank()) return null

        val alterId = map.int("alterId", "alter_id", "aid") ?: 0
        val security = map.str("cipher", "security") ?: "auto"
        val tlsEnabled = map.bool("tls") ?: false
        val sni = map.str("servername", "sni")
            ?: extractTransportHost(map)
            ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = if (tlsEnabled) {
            buildTlsObject(
                sni = sni,
                insecure = skipCertVerify,
                alpn = alpn,
                clientFingerprint = clientFingerprint,
                realityOpts = null
            )
        } else null

        val transportObj = parseTransport(map)

        val outbound = JsonObject().apply {
            addProperty("type", "vmess")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("uuid", uuid)
            addProperty("alter_id", alterId)
            addProperty("security", security)
            if (tlsObj != null) add("tls", tlsObj)
            if (transportObj != null) add("transport", transportObj)
        }

        return ProxyNode(tag, "vmess", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertTrojan(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        clientFingerprint: String?,
        alpn: List<String>
    ): ProxyNode? {
        val password = map.str("password") ?: return null
        val realityOpts = map.map("reality-opts", "reality_opts")
        val tlsEnabled = map.bool("tls") ?: true
        val sni = map.str("sni", "servername")
            ?: extractTransportHost(map)
            ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = if (tlsEnabled) {
            buildTlsObject(
                sni = sni,
                insecure = skipCertVerify,
                alpn = alpn,
                clientFingerprint = clientFingerprint,
                realityOpts = realityOpts
            )
        } else null

        val transportObj = parseTransport(map)

        val outbound = JsonObject().apply {
            addProperty("type", "trojan")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("password", password)
            if (tlsObj != null) add("tls", tlsObj)
            if (transportObj != null) add("transport", transportObj)
        }

        return ProxyNode(tag, "trojan", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertShadowsocks(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int
    ): ProxyNode? {
        val method = map.str("cipher", "method") ?: return null
        val password = map.str("password") ?: ""

        val outbound = JsonObject().apply {
            addProperty("type", "shadowsocks")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("method", method)
            addProperty("password", password)

            val plugin = map.str("plugin")
            val pluginOpts = map.map("plugin-opts", "plugin_opts")
            if (!plugin.isNullOrBlank()) {
                when (plugin.lowercase()) {
                    "obfs", "obfs-local" -> {
                        addProperty("plugin", "obfs-local")
                        val opts = buildList {
                            pluginOpts?.str("mode")?.let { add("obfs=$it") }
                            pluginOpts?.str("host")?.let { add("obfs-host=$it") }
                        }.joinToString(";")
                        if (opts.isNotEmpty()) addProperty("plugin_opts", opts)
                    }
                    "v2ray-plugin" -> {
                        addProperty("plugin", "v2ray-plugin")
                        val opts = buildList {
                            pluginOpts?.str("mode")?.let { add("mode=$it") }
                            if (pluginOpts?.bool("tls") == true) add("tls")
                            pluginOpts?.str("host")?.let { add("host=$it") }
                            pluginOpts?.str("path")?.let { add("path=$it") }
                            if (pluginOpts?.bool("mux") == false) add("mux=0")
                        }.joinToString(";")
                        if (opts.isNotEmpty()) addProperty("plugin_opts", opts)
                    }
                }
            }
        }

        return ProxyNode(tag, "shadowsocks", server, port, gson.toJson(outbound))
    }

    private fun convertHysteria2(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        alpn: List<String>
    ): ProxyNode? {
        val password = map.str("password", "auth") ?: return null
        val upMbps = ProxyParser.parseMbps(map.str("up"))
        val downMbps = ProxyParser.parseMbps(map.str("down"))
        val obfsType = map.str("obfs")
        val obfsPass = map.str("obfs-password", "obfs_password")
        val sni = map.str("sni", "servername") ?: if (!ProxyParser.isIpAddress(server)) server else null

        val obfsObj = if (!obfsType.isNullOrBlank()) {
            JsonObject().apply {
                addProperty("type", obfsType)
                if (!obfsPass.isNullOrBlank()) addProperty("password", obfsPass)
            }
        } else null

        val tlsObj = buildTlsObject(
            sni = sni,
            insecure = skipCertVerify,
            alpn = alpn,
            clientFingerprint = null,
            realityOpts = null
        )

        val outbound = JsonObject().apply {
            addProperty("type", "hysteria2")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("password", password)
            if (upMbps != null) addProperty("up_mbps", upMbps)
            if (downMbps != null) addProperty("down_mbps", downMbps)
            if (obfsObj != null) add("obfs", obfsObj)
            add("tls", tlsObj)
        }

        return ProxyNode(tag, "hysteria2", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertHysteria(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        alpn: List<String>
    ): ProxyNode {
        val authStr = map.str("auth-str", "auth_str", "auth")
        val upMbps = ProxyParser.parseMbps(map.str("up"))
        val downMbps = ProxyParser.parseMbps(map.str("down"))
        val obfs = map.str("obfs")
        val sni = map.str("sni", "servername") ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = buildTlsObject(
            sni = sni,
            insecure = skipCertVerify,
            alpn = alpn,
            clientFingerprint = null,
            realityOpts = null
        )

        val outbound = JsonObject().apply {
            addProperty("type", "hysteria")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            if (!authStr.isNullOrBlank()) addProperty("auth_str", authStr)
            if (upMbps != null) addProperty("up_mbps", upMbps)
            if (downMbps != null) addProperty("down_mbps", downMbps)
            if (!obfs.isNullOrBlank()) addProperty("obfs", obfs)
            add("tls", tlsObj)
        }

        return ProxyNode(tag, "hysteria", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertTuic(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        alpn: List<String>
    ): ProxyNode {
        val uuid = map.str("uuid") ?: ""
        val password = map.str("password") ?: ""
        val congestionControl = map.str("congestion-controller", "congestion_control", "congestion") ?: "bbr"
        val udpRelayMode = map.str("udp-relay-mode", "udp_relay_mode") ?: "native"
        val sni = map.str("sni", "servername") ?: if (!ProxyParser.isIpAddress(server)) server else null
        val effectiveAlpn = alpn.ifEmpty { listOf("h3") }

        val tlsObj = buildTlsObject(
            sni = sni,
            insecure = skipCertVerify,
            alpn = effectiveAlpn,
            clientFingerprint = null,
            realityOpts = null
        )

        val outbound = JsonObject().apply {
            addProperty("type", "tuic")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            if (uuid.isNotEmpty()) addProperty("uuid", uuid)
            if (password.isNotEmpty()) addProperty("password", password)
            addProperty("congestion_control", congestionControl)
            addProperty("udp_relay_mode", udpRelayMode)
            add("tls", tlsObj)
        }

        return ProxyNode(tag, "tuic", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertAnyTls(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        clientFingerprint: String?,
        alpn: List<String>
    ): ProxyNode? {
        val password = map.str("password") ?: return null
        val sni = map.str("sni", "servername") ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = buildTlsObject(
            sni = sni,
            insecure = skipCertVerify,
            alpn = alpn,
            clientFingerprint = clientFingerprint,
            realityOpts = null
        )

        val outbound = JsonObject().apply {
            addProperty("type", "anytls")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            addProperty("password", password)
            add("tls", tlsObj)
        }

        return ProxyNode(tag, "anytls", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun convertSocks(
        map: Map<*, *>,
        tag: String,
        server: String,
        port: Int
    ): ProxyNode {
        val username = map.str("username")
        val password = map.str("password")

        val outbound = JsonObject().apply {
            addProperty("type", "socks")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            if (!username.isNullOrEmpty()) addProperty("username", username)
            if (!password.isNullOrEmpty()) addProperty("password", password)
        }

        return ProxyNode(tag, "socks", server, port, gson.toJson(outbound))
    }

    private fun convertHttp(
        map: Map<*, *>,
        type: String,
        tag: String,
        server: String,
        port: Int,
        skipCertVerify: Boolean,
        alpn: List<String>
    ): ProxyNode {
        val username = map.str("username")
        val password = map.str("password")
        val tlsEnabled = map.bool("tls") ?: (type == "https")
        val sni = map.str("sni", "servername") ?: if (!ProxyParser.isIpAddress(server)) server else null

        val tlsObj = if (tlsEnabled) {
            buildTlsObject(
                sni = sni,
                insecure = skipCertVerify,
                alpn = alpn,
                clientFingerprint = null,
                realityOpts = null
            )
        } else null

        val outbound = JsonObject().apply {
            addProperty("type", "http")
            addProperty("tag", tag)
            addProperty("server", server)
            addProperty("server_port", port)
            if (!username.isNullOrEmpty()) addProperty("username", username)
            if (!password.isNullOrEmpty()) addProperty("password", password)
            if (tlsObj != null) add("tls", tlsObj)
        }

        return ProxyNode(tag, "http", server, port, gson.toJson(outbound), skipCertVerify)
    }

    private fun buildTlsObject(
        sni: String?,
        insecure: Boolean,
        alpn: List<String>,
        clientFingerprint: String?,
        realityOpts: Map<*, *>?
    ): JsonObject {
        return JsonObject().apply {
            addProperty("enabled", true)
            if (!sni.isNullOrBlank()) {
                addProperty("server_name", sni)
            }
            if (insecure) {
                addProperty("insecure", true)
            }
            if (alpn.isNotEmpty()) {
                val alpnArr = JsonArray()
                alpn.forEach { alpnArr.add(it) }
                add("alpn", alpnArr)
            }

            if (realityOpts != null) {
                val publicKey = realityOpts.str("public-key", "public_key", "pbk")
                if (!publicKey.isNullOrBlank()) {
                    val realityObj = JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("public_key", publicKey)
                        val shortId = realityOpts.str("short-id", "short_id", "sid")
                        if (!shortId.isNullOrEmpty()) {
                            addProperty("short_id", shortId)
                        }
                    }
                    add("reality", realityObj)
                    val fp = clientFingerprint?.ifBlank { null } ?: "chrome"
                    add("utls", JsonObject().apply {
                        addProperty("enabled", true)
                        addProperty("fingerprint", fp)
                    })
                }
            } else if (!clientFingerprint.isNullOrBlank()) {
                add("utls", JsonObject().apply {
                    addProperty("enabled", true)
                    addProperty("fingerprint", clientFingerprint)
                })
            }
        }
    }

    private fun parseTransport(map: Map<*, *>): JsonObject? {
        val network = map.str("network")?.lowercase() ?: return null
        return when (network) {
            "ws" -> {
                val wsOpts = map.map("ws-opts", "ws_opts")
                val path = wsOpts?.str("path") ?: map.str("ws-path") ?: "/"
                val headersMap = extractHeadersMap(wsOpts?.map("headers") ?: map.map("ws-headers"))
                val isHttpUpgrade = wsOpts?.bool("v2ray-http-upgrade", "v2ray_http_upgrade") ?: false

                if (isHttpUpgrade) {
                    JsonObject().apply {
                        addProperty("type", "httpupgrade")
                        addProperty("path", path)
                        val host = headersMap["Host"] ?: headersMap["host"]
                        if (!host.isNullOrBlank()) addProperty("host", host)
                        val extraHeaders = headersMap.filterKeys { !it.equals("Host", ignoreCase = true) }
                        if (extraHeaders.isNotEmpty()) {
                            add("headers", JsonObject().apply {
                                extraHeaders.forEach { (k, v) -> addProperty(k, v) }
                            })
                        }
                    }
                } else {
                    val maxEarlyData = wsOpts?.int("max-early-data", "max_early_data")
                    val earlyDataHeader = wsOpts?.str("early-data-header-name", "early_data_header_name")
                    ProxyParser.buildWsTransport(
                        rawPath = path,
                        headersMap = headersMap,
                        explicitMaxEarlyData = maxEarlyData,
                        explicitEarlyDataHeader = earlyDataHeader
                    )
                }
            }
            "grpc" -> {
                val grpcOpts = map.map("grpc-opts", "grpc_opts")
                val serviceName = grpcOpts?.str("grpc-service-name", "service-name", "service_name") ?: ""
                JsonObject().apply {
                    addProperty("type", "grpc")
                    addProperty("service_name", serviceName)
                }
            }
            "h2" -> {
                val h2Opts = map.map("h2-opts", "h2_opts")
                val path = h2Opts?.str("path") ?: "/"
                val hosts = h2Opts?.strList("host") ?: emptyList()
                JsonObject().apply {
                    addProperty("type", "http")
                    addProperty("path", path)
                    if (hosts.isNotEmpty()) {
                        val hostArr = JsonArray()
                        hosts.forEach { hostArr.add(it) }
                        add("host", hostArr)
                    }
                }
            }
            "http" -> {
                val httpOpts = map.map("http-opts", "http_opts")
                val method = httpOpts?.str("method")
                val paths = httpOpts?.strList("path") ?: emptyList()
                val headersMap = extractHeadersMap(httpOpts?.map("headers"))
                JsonObject().apply {
                    addProperty("type", "http")
                    if (!method.isNullOrBlank()) addProperty("method", method)
                    addProperty("path", paths.firstOrNull() ?: "/")
                    val hostHeader = headersMap["Host"] ?: headersMap["host"]
                    if (!hostHeader.isNullOrBlank()) {
                        add("host", JsonArray().apply { add(hostHeader) })
                    }
                    val extraHeaders = headersMap.filterKeys { !it.equals("Host", ignoreCase = true) }
                    if (extraHeaders.isNotEmpty()) {
                        add("headers", JsonObject().apply {
                            extraHeaders.forEach { (k, v) -> addProperty(k, v) }
                        })
                    }
                }
            }
            "httpupgrade" -> {
                val opts = map.map("httpupgrade-opts", "httpupgrade_opts") ?: map.map("ws-opts", "ws_opts")
                val path = opts?.str("path") ?: "/"
                val headersMap = extractHeadersMap(opts?.map("headers"))
                val host = opts?.str("host") ?: headersMap["Host"] ?: headersMap["host"]
                JsonObject().apply {
                    addProperty("type", "httpupgrade")
                    addProperty("path", path)
                    if (!host.isNullOrBlank()) addProperty("host", host)
                    val extraHeaders = headersMap.filterKeys { !it.equals("Host", ignoreCase = true) }
                    if (extraHeaders.isNotEmpty()) {
                        add("headers", JsonObject().apply {
                            extraHeaders.forEach { (k, v) -> addProperty(k, v) }
                        })
                    }
                }
            }
            else -> null
        }
    }

    private fun extractTransportHost(map: Map<*, *>): String? {
        val wsOpts = map.map("ws-opts", "ws_opts")
        val wsHeaders = extractHeadersMap(wsOpts?.map("headers") ?: map.map("ws-headers"))
        val wsHost = wsHeaders["Host"] ?: wsHeaders["host"]
        if (!wsHost.isNullOrBlank()) return wsHost

        val h2Host = map.map("h2-opts", "h2_opts")?.strList("host")?.firstOrNull()
        if (!h2Host.isNullOrBlank()) return h2Host

        val httpHeaders = extractHeadersMap(map.map("http-opts", "http_opts")?.map("headers"))
        return httpHeaders["Host"] ?: httpHeaders["host"]
    }

    private fun extractHeadersMap(raw: Map<*, *>?): Map<String, String> {
        if (raw == null) return emptyMap()
        val result = linkedMapOf<String, String>()
        for ((k, v) in raw) {
            val key = k?.toString()?.trim() ?: continue
            if (key.isEmpty() || v == null) continue
            val value = when (v) {
                is List<*> -> v.firstOrNull()?.toString()?.trim()
                else -> v.toString().trim()
            }
            if (!value.isNullOrEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun Map<*, *>.str(vararg keys: String): String? {
        for (key in keys) {
            val value = this[key] ?: continue
            val s = value.toString().trim()
            if (s.isNotEmpty()) return s
        }
        return null
    }

    private fun Map<*, *>.int(vararg keys: String): Int? {
        for (key in keys) {
            val value = this[key] ?: continue
            when (value) {
                is Number -> return value.toInt()
                is String -> value.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun Map<*, *>.bool(vararg keys: String): Boolean? {
        for (key in keys) {
            val value = this[key] ?: continue
            when (value) {
                is Boolean -> return value
                is Number -> return value.toInt() != 0
                is String -> when (value.trim().lowercase()) {
                    "true", "1", "yes" -> return true
                    "false", "0", "no" -> return false
                }
            }
        }
        return null
    }

    private fun Map<*, *>.map(vararg keys: String): Map<*, *>? {
        for (key in keys) {
            val value = this[key]
            if (value is Map<*, *>) return value
        }
        return null
    }

    private fun Map<*, *>.strList(vararg keys: String): List<String> {
        for (key in keys) {
            val value = this[key] ?: continue
            return when (value) {
                is List<*> -> value.mapNotNull { it?.toString()?.trim()?.ifEmpty { null } }
                is String -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                else -> emptyList()
            }
        }
        return emptyList()
    }
}
