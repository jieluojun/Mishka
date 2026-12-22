package top.yukonga.mishka.data.repository

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.yukonga.mishka.custom.forms.FormValues
import top.yukonga.mishka.custom.forms.YamlDoc
import top.yukonga.mishka.custom.forms.YamlNode
import top.yukonga.mishka.platform.ProfileFileManager
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/**
 * 节点 server:port 读取（对齐 mihomo_box 的「显示节点 IP 与端口」）。
 *
 * mihomo 的 /proxies REST 对象刻意不带 server/port，地址只能回到 profile 文件：
 * config.yaml 的 `proxies:` 段、`proxy-providers`（inline 直读；path/url 走文件，
 * 无 path 时缓存文件名是 url 的 MD5——与内核 provider fetcher 的命名一致）。
 * age 密文配置读不出内容，由调用方改走 native 解密链（见 ProxyViewModel.loadAddresses）。
 */
object NodeAddressLoader {

    /** 明文配置全量读取：本地节点 + 全部 provider（含文件型内容）。 */
    fun load(files: ProfileFileManager, uuid: String): Map<String, String> {
        val roots = profileRoots(files, uuid) ?: return emptyMap()
        val configText = roots.firstNotNullOfOrNull { readFile(File(it, "config.yaml")) } ?: return emptyMap()
        val doc = runCatching { YamlDoc.parse(configText) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        collectProxySeq(doc, doc.get(listOf("proxies")), out)
        collectYamlProviders(doc, roots, out)
        return out
    }

    /** age 分支：native 解密后的 `proxy-providers` JSON → inline 节点 + 文件型 provider 内容。 */
    fun loadProviderDefs(files: ProfileFileManager, uuid: String, providersJson: String): Map<String, String> {
        val roots = profileRoots(files, uuid) ?: return emptyMap()
        val providers = runCatching { Json.parseToJsonElement(providersJson) }.getOrNull() as? JsonObject
            ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((providerName, defElement) in providers) {
            val def = defElement as? JsonObject ?: continue
            val local = LinkedHashMap<String, String>()
            val inline = def["proxies"] as? JsonArray ?: def["payload"] as? JsonArray
            if (inline != null) collectJsonProxyArray(inline, local)
            if (local.isEmpty()) {
                collectProviderFiles(roots, jsonString(def, "path"), jsonString(def, "url"), local)
            }
            val override = def["override"] as? JsonObject
            registerProviderNodes(
                provider = providerName,
                prefix = jsonString(override, "additional-prefix").orEmpty(),
                suffix = jsonString(override, "additional-suffix").orEmpty(),
                nodes = local,
                out = out,
            )
        }
        return out
    }

    // === profile 根 ===

    /**
     * 读取顺序：会话 revision 优先（provider 缓存只写在那里），imported 兜底。
     * 两者同代时内容一致，不同代时 revision 已被 [ProfileFileManager.getRuntimeProfileDir] 挡掉。
     */
    private fun profileRoots(files: ProfileFileManager, uuid: String): List<File>? {
        val imported = runCatching { files.getImportedDir(uuid) }.getOrNull() ?: return null
        if (!Files.isDirectory(imported.toPath(), NOFOLLOW_LINKS)) return null
        val runtime = runCatching { files.getRuntimeProfileDir(uuid) }.getOrNull()
        return listOfNotNull(runtime, imported)
    }

    // === YAML 侧 ===

    private fun collectYamlProviders(doc: YamlDoc, roots: List<File>, out: MutableMap<String, String>) {
        val providers = doc.get(listOf("proxy-providers")) ?: return
        if (providers.kind != YamlNode.Kind.MAP) return
        for (entry in providers.entries) {
            val def = entry.node ?: continue
            if (def.kind != YamlNode.Kind.MAP) continue
            val local = LinkedHashMap<String, String>()
            // payload 是内核在 http/file 解析失败时的兜底，文件读不到时同样拿来用
            val inline = doc.findEntry(def, "proxies")?.node ?: doc.findEntry(def, "payload")?.node
            if (inline != null && inline.kind == YamlNode.Kind.SEQ) {
                collectProxySeq(doc, inline, local)
            }
            if (local.isEmpty()) {
                collectProviderFiles(
                    roots = roots,
                    path = scalarText(doc, def, "path"),
                    url = scalarText(doc, def, "url"),
                    out = local,
                )
            }
            val override = doc.findEntry(def, "override")?.node
            registerProviderNodes(
                provider = entry.key,
                prefix = scalarText(doc, override, "additional-prefix").orEmpty(),
                suffix = scalarText(doc, override, "additional-suffix").orEmpty(),
                nodes = local,
                out = out,
            )
        }
    }

    private fun collectProxySeq(doc: YamlDoc, node: YamlNode?, out: MutableMap<String, String>) {
        if (node == null || node.kind != YamlNode.Kind.SEQ) return
        for (item in node.items) {
            if (item.kind != YamlNode.Kind.MAP) continue
            val name = scalarText(doc, item, "name") ?: continue
            val server = scalarText(doc, item, "server") ?: continue
            out.putIfAbsent(name, formatAddress(server, scalarText(doc, item, "port")))
        }
    }

    private fun scalarText(doc: YamlDoc, map: YamlNode?, key: String): String? {
        val node = doc.findEntry(map, key)?.node ?: return null
        // 别名（*anchor）解析不出实值，scalarText 会原样带回 "*名字"，宁可不显示也不显示错的
        if (node.alias != null) return null
        return FormValues.scalarText(doc, node)?.trim()?.takeIf { it.isNotEmpty() }
    }

    // === provider 文件 ===

    /**
     * path 存在时只认 path（内核把缓存写进 path 就不再用 MD5 名）；否则按
     * `proxies/{md5(url)}` 取内核的隐式缓存。两个根各试一遍：会话在跑时新缓存只在 revision。
     */
    private fun providerFiles(roots: List<File>, path: String?, url: String?): List<File> {
        val configuredPath = path?.trim().orEmpty()
        if (configuredPath.isNotEmpty()) {
            return roots.mapNotNull { resolveUnder(it, configuredPath) }
        }
        val configuredUrl = url?.trim().orEmpty()
        if (configuredUrl.isEmpty()) return emptyList()
        val relative = "proxies/${md5Hex(configuredUrl)}"
        return roots.map { File(it, relative) }
    }

    private fun collectProviderFiles(
        roots: List<File>,
        path: String?,
        url: String?,
        out: MutableMap<String, String>,
    ) {
        for (file in providerFiles(roots, path, url)) {
            val text = readFile(file) ?: continue
            if (collectProxyFile(text, out)) return
        }
    }

    private fun collectProxyFile(text: String, out: MutableMap<String, String>): Boolean {
        val before = out.size
        val doc = runCatching { YamlDoc.parse(text) }.getOrNull() ?: return false
        collectProxySeq(doc, doc.get(listOf("proxies")), out)
        return out.size > before
    }

    private fun resolveUnder(root: File, path: String): File? {
        if (path.startsWith("/")) {
            // 内核把 provider path 限制在 HomeDir 内，绝对路径只认同前缀的
            val file = File(path)
            return file.takeIf { it.path == root.path || it.path.startsWith("${root.path}/") }
        }
        val relative = path.removePrefix("./")
        if (relative.isEmpty() || relative.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return File(root, relative)
    }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun readFile(file: File): String? = runCatching {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) null
        else String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
    }.getOrNull()

    // === JSON 侧（age） ===

    private fun collectJsonProxyArray(array: JsonArray, out: MutableMap<String, String>) {
        for (element in array) {
            val proxy = element as? JsonObject ?: continue
            val name = jsonString(proxy, "name") ?: continue
            val server = jsonString(proxy, "server") ?: continue
            out.putIfAbsent(name, formatAddress(server, jsonString(proxy, "port")))
        }
    }

    private fun jsonString(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 节点名登记四种拼法：裸名、override 前后缀改名后的运行时名，以及组里常见的
     * 「provider名/节点名」引用（对齐 mihomo_box 的 addProviderServerAddress）。
     */
    private fun registerProviderNodes(
        provider: String,
        prefix: String,
        suffix: String,
        nodes: Map<String, String>,
        out: MutableMap<String, String>,
    ) {
        for ((name, address) in nodes) {
            out.putIfAbsent(name, address)
            val renamed = prefix + name + suffix
            if (renamed != name) out.putIfAbsent(renamed, address)
            out.putIfAbsent("$provider/$name", address)
            if (renamed != name) out.putIfAbsent("$provider/$renamed", address)
        }
    }

    private fun formatAddress(server: String, port: String?): String {
        val host = if (server.contains(':') && !server.startsWith("[")) "[$server]" else server
        val number = port?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return host
        return "$host:$number"
    }
}
