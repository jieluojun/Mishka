package top.yukonga.mishka.viewmodel

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.bridge.MishkaCoreBridge
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.database.SelectionEntity
import top.yukonga.mishka.data.repository.NodeAddressLoader
import top.yukonga.mishka.data.store.ProfileTransformWriter
import top.yukonga.mishka.domain.model.ProxyNode
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProfileFileManager
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.util.describe

/**
 * mihomo 内置出站名：`DIRECT` / `REJECT` / `REJECT-DROP` / `PASS` / `COMPATIBLE`，外加 `GLOBAL` 组。
 * 内核按全大写注册，但手写配置里混大小写很常见，故一律小写比对。
 */
private val BuiltInOutboundNames = setOf("direct", "reject", "reject-drop", "pass", "compatible", "global")

/** 内置出站的类型字段（/proxies 的 `type`）；只在节点被改名、名字兜不住时起作用。 */
private val BuiltInOutboundTypes = setOf("direct", "reject", "rejectdrop", "pass", "compatible")

/** 不参与拨测、无独立延迟历史的内置出站类型（空组 COMPATIBLE 兜底或阻断/直通策略）。 */
private val NonTestableOutboundTypes = setOf("reject", "rejectdrop", "pass", "compatible")

/**
 * 是否 mihomo 内置出站。「隐藏不可用」按 delay == -1（healthcheck 超时）过滤，而内置出站
 * 从不参与拨测——history 恒为 0，于是一开开关它们就整组消失，偏偏 DIRECT / REJECT / GLOBAL
 * 是任何配置都得留着的兜底出口，隐藏后只能关掉开关才看得见。
 */
fun isBuiltInOutbound(name: String, type: String = ""): Boolean =
    name.trim().lowercase() in BuiltInOutboundNames || type.trim().lowercase() in BuiltInOutboundTypes

@Immutable
data class ProxyGroupUi(
    val name: String = "",
    val type: String = "",
    val now: String = "",
    val all: ImmutableList<String> = persistentListOf(),
    val delays: ImmutableMap<String, Int> = persistentMapOf(),
    val nodeTypes: ImmutableMap<String, String> = persistentMapOf(),
    val nodeProviders: ImmutableMap<String, String> = persistentMapOf(),
    val icon: String = "",
    val fixed: String = "",
    val testUrl: String = "",
) {
    /** 对应 mihomo 的 `outboundgroup.SelectAble`；LoadBalance / Relay 不实现，PUT 返回 400 */
    val isSelectable: Boolean
        get() = isSelector ||
                type.equals("URLTest", ignoreCase = true) ||
                type.equals("Fallback", ignoreCase = true)

    /** 选中写 now；其余可选组写 fixed（now 仍是自动择优结果） */
    val isSelector: Boolean get() = type.equals("Selector", ignoreCase = true)

    val isFixed: Boolean get() = fixed.isNotEmpty()
}

@Immutable
data class ProxyUiState(
    val groups: ImmutableList<ProxyGroupUi> = persistentListOf(),
    val testingGroups: ImmutableSet<String> = persistentSetOf(),
    val testingNodes: ImmutableSet<String> = persistentSetOf(),
    val error: String = "",
    // mihomo 出站模式，小写；取不到配置时为空串
    val mode: String = "",
)

/**
 * 代理页实际展示的组。ViewModel 的 groups 保持完整（供恢复选择、测速与切换逻辑使用），
 * 这里只决定卡片可见性：
 * - 规则模式隐藏 GLOBAL 卡片；
 * - 全局模式对齐 zashboard：只展示 GLOBAL，以及沿各组 now 逐级选中的组，直到选中普通节点为止；
 * - 其它模式（直连或模式未知）保持完整列表。
 */
fun visibleProxyGroups(groups: List<ProxyGroupUi>, mode: String): List<ProxyGroupUi> {
    if (groups.isEmpty()) return groups
    if (mode == ProxyViewModel.MODE_RULE) {
        return groups.filterNot { it.name == ProxyViewModel.GLOBAL_GROUP }
    }
    if (mode != ProxyViewModel.MODE_GLOBAL) return groups

    val global = groups.firstOrNull { it.name == ProxyViewModel.GLOBAL_GROUP } ?: return groups
    val groupByName = groups.associateBy { it.name }
    val visible = mutableListOf(global)
    val seen = mutableSetOf(global.name)
    var current: ProxyGroupUi = global
    while (true) {
        val next = groupByName[current.now] ?: break
        if (!seen.add(next.name)) break
        visible += next
        current = next
    }
    return visible
}

/**
 * 节点卡要展示的 server:port。普通节点直查 [addresses]；代理组自身没有地址，
 * 沿 now 链走到叶子节点（对齐 mihomo_box 的 `nodeServerAddress`）。组的 all/now
 * 里节点名可能写成「provider名/节点名」而地址表两种键都登记过，查不到时再试裸名。
 */
fun resolveNodeAddress(
    name: String,
    groups: List<ProxyGroupUi>,
    addresses: Map<String, String>,
): String? {
    var current = name
    val seen = mutableSetOf<String>()
    while (seen.add(current)) {
        addresses[current]?.let { return it }
        val slash = current.indexOf('/')
        if (slash > 0) addresses[current.substring(slash + 1)]?.let { return it }
        val group = groups.firstOrNull { it.name == current } ?: return null
        val next = group.now
        if (next.isEmpty() || next == current) return null
        current = next
    }
    return null
}

/**
 * 沿代理组的 `now` 逐级向下，直到普通节点为止的最终出站名（对齐 zashboard 的
 * `getNowProxyNodeName`）。`now` 本身就是普通节点时原样返回；链路缺失或成环时
 * 返回当前已解析到的名字，避免 UI 陷入死循环。
 */
fun finalOutboundName(groups: List<ProxyGroupUi>, group: ProxyGroupUi): String {
    if (group.now.isEmpty()) return ""
    val groupByName = groups.associateBy { it.name }
    val seen = mutableSetOf(group.name)
    var currentName = group.now
    while (true) {
        val nextGroup = groupByName[currentName] ?: return currentName
        if (!seen.add(nextGroup.name)) return currentName
        if (nextGroup.now.isEmpty() || nextGroup.now == nextGroup.name) return nextGroup.name
        currentName = nextGroup.now
    }
}

class ProxyViewModel(
    private val selectionDao: SelectionDao? = null,
    private val getActiveUuid: () -> String? = { null },
    private val storage: PlatformStorage? = null,
    private val profileFiles: ProfileFileManager? = null,
    private val transformWriter: ProfileTransformWriter? = null,
    private val getActiveSubscription: () -> Subscription? = { null },
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProxyUiState())
    val uiState: StateFlow<ProxyUiState> = _uiState.asStateFlow()

    // 节点排序状态：sortKeyIndex * 2 + (if reverse 1 else 0)
    // 0/1=默认 升/降，2/3=名称 升/降，4/5=延迟 升/降
    private val _sortOption = MutableStateFlow(loadInitialSortOption())
    val sortOption: StateFlow<Int> = _sortOption.asStateFlow()

    // 节点每行 1 个铺满宽度，关闭时每行 2 个
    private val _singleColumn = MutableStateFlow(loadInitialSingleColumn())
    val singleColumn: StateFlow<Boolean> = _singleColumn.asStateFlow()

    // 代理组双列布局：开启后组卡片两列排列，点击组卡片以弹窗展开节点
    private val _twoColumnGroups = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_GROUP_TWO_COLUMN_LAYOUT, "false") == "true"
    )
    val twoColumnGroups: StateFlow<Boolean> = _twoColumnGroups.asStateFlow()

    // 展开节点按提供商分区显示（对齐 zashboard 的 groupProxiesByProvider）
    private val _groupByProvider = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_GROUP_BY_PROVIDER, "false") == "true"
    )
    val groupByProvider: StateFlow<Boolean> = _groupByProvider.asStateFlow()

    // 组头展示 now 链路最终出站（对齐 zashboard 的 displayFinalOutbound）
    private val _showFinalOutbound = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_SHOW_FINAL_OUTBOUND, "false") == "true"
    )
    val showFinalOutbound: StateFlow<Boolean> = _showFinalOutbound.asStateFlow()

    private val _showGroupIcons = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_GROUP_SHOW_ICONS, "true") != "false"
    )
    val showGroupIcons: StateFlow<Boolean> = _showGroupIcons.asStateFlow()

    private val _hideUnavailable = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_HIDE_UNAVAILABLE, "false") == "true"
    )
    val hideUnavailable: StateFlow<Boolean> = _hideUnavailable.asStateFlow()

    private val _closeConnectionsOnSwitch = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_CLOSE_CONNECTIONS_ON_SWITCH, "false") == "true"
    )
    val closeConnectionsOnSwitch: StateFlow<Boolean> = _closeConnectionsOnSwitch.asStateFlow()

    // 节点卡显示 server:port（对齐 mihomo_box 的「显示节点 IP 与端口」）。mihomo 的
    // /proxies REST 对象不含 server/port，地址只能回 profile 文件里读，见 NodeAddressLoader
    private val _showNodeIp = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_SHOW_NODE_IP, "false") == "true"
    )
    val showNodeIp: StateFlow<Boolean> = _showNodeIp.asStateFlow()

    private val _nodeAddresses = MutableStateFlow<ImmutableMap<String, String>>(persistentMapOf())
    val nodeAddresses: StateFlow<ImmutableMap<String, String>> = _nodeAddresses.asStateFlow()

    private var addressJob: Job? = null
    private var addressRefreshId = 0L
    private var addressUuid: String? = null

    private var repository: MihomoRepository? = null

    // mihomo 重启切 client 时取消旧的 loadProxies 协程，防止其 HTTP 响应已读完但 UI 写回
    // 晚于新 client 的写入，把刚切走的旧订阅代理组覆盖回来
    private var loadJob: Job? = null
    private var proxyRefreshId = 0L

    // 组测速协程，供点击取消；每个组同一时刻只保留一个
    private val groupTestJobs = mutableMapOf<String, Job>()

    /** 已对哪条连接恢复过保存的组选择，保证每条连接只推一次 */
    private var selectionsRestoredFor: MihomoRepository? = null

    // provider 节点名 → provider 名。/proxies 命名空间只含 runtime 节点，
    // provider 节点的延迟测试必须路由到 /providers/proxies/{provider}/{node}/healthcheck
    private var nodeProviderMap: Map<String, String> = emptyMap()

    fun updateSortOption(option: Int) {
        _sortOption.value = option
        storage?.putString(StorageKeys.PROXY_NODE_SORT_OPTION, option.toString())
    }

    private fun loadInitialSortOption(): Int =
        storage?.getString(StorageKeys.PROXY_NODE_SORT_OPTION, "0")?.toIntOrNull() ?: 0

    fun updateSingleColumn(enabled: Boolean) {
        _singleColumn.value = enabled
        storage?.putString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, if (enabled) "true" else "false")
    }

    private fun loadInitialSingleColumn(): Boolean =
        storage?.getString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, "false") == "true"

    fun updateShowGroupIcons(enabled: Boolean) {
        _showGroupIcons.value = enabled
        storage?.putString(StorageKeys.PROXY_GROUP_SHOW_ICONS, enabled.toString())
    }

    fun updateTwoColumnGroups(enabled: Boolean) {
        _twoColumnGroups.value = enabled
        storage?.putString(StorageKeys.PROXY_GROUP_TWO_COLUMN_LAYOUT, enabled.toString())
    }

    fun updateGroupByProvider(enabled: Boolean) {
        _groupByProvider.value = enabled
        storage?.putString(StorageKeys.PROXY_GROUP_BY_PROVIDER, enabled.toString())
    }

    fun updateShowFinalOutbound(enabled: Boolean) {
        _showFinalOutbound.value = enabled
        storage?.putString(StorageKeys.PROXY_SHOW_FINAL_OUTBOUND, enabled.toString())
    }

    fun updateHideUnavailable(enabled: Boolean) {
        _hideUnavailable.value = enabled
        storage?.putString(StorageKeys.PROXY_HIDE_UNAVAILABLE, enabled.toString())
    }

    fun updateCloseConnectionsOnSwitch(enabled: Boolean) {
        _closeConnectionsOnSwitch.value = enabled
        storage?.putString(StorageKeys.PROXY_CLOSE_CONNECTIONS_ON_SWITCH, enabled.toString())
    }

    fun updateShowNodeIp(enabled: Boolean) {
        _showNodeIp.value = enabled
        storage?.putString(StorageKeys.PROXY_SHOW_NODE_IP, enabled.toString())
        if (enabled) loadNodeAddresses()
    }

    /** 拉节点地址表：开关打开与换连接（setRepository）时各来一次，文件读取在 IO 线程。 */
    private fun loadNodeAddresses() {
        val files = profileFiles ?: return
        val uuid = getActiveUuid() ?: return
        addressJob?.cancel()
        val requestId = ++addressRefreshId
        if (addressUuid != uuid) {
            // 换订阅：旧地址先清掉，避免同名节点在加载完成前闪错 IP
            addressUuid = uuid
            _nodeAddresses.value = persistentMapOf()
        }
        addressJob = viewModelScope.launch {
            val loaded = loadAddresses(files, uuid)
            if (requestId != addressRefreshId) return@launch
            _nodeAddresses.value = loaded.toPersistentMap()
        }
    }

    private suspend fun loadAddresses(files: ProfileFileManager, uuid: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            val plain = runCatching { NodeAddressLoader.load(files, uuid) }.getOrDefault(emptyMap())
            val ageKey = getActiveSubscription()?.ageSecretKey.orEmpty().trim()
            if (ageKey.isEmpty()) return@withContext plain
            // age 订阅在磁盘上保持密文，YamlDoc 直读为空；走与订阅侧相同的解密链取 provider 定义。
            // 内联节点的改名变换只有这条路能对上运行时名字，故密钥存在时始终合并一次
            val providersJson = runCatching {
                val transformPath = transformWriter?.write(getActiveSubscription(), ProfileTransformWriter.RUNTIME_PATH)
                MishkaCoreBridge.readRuntimeConfigValues(
                    files.getImportedDir(uuid).absolutePath,
                    transformPath,
                    ageKey,
                ).proxyProviders?.toString()
            }.getOrNull() ?: return@withContext plain
            val fromNative = runCatching {
                NodeAddressLoader.loadProviderDefs(files, uuid, providersJson)
            }.getOrDefault(emptyMap())
            plain + fromNative
        }

    fun setRepository(repo: MihomoRepository?) {
        if (repository === repo) return
        loadJob?.cancel()
        proxyRefreshId++
        repository = repo
        groupTestJobs.values.forEach { it.cancel() }
        groupTestJobs.clear()
        if (repo != null) {
            // 旧连接上的测速已无意义，标记留着就是永久转圈的 spinner
            _uiState.value = _uiState.value.copy(
                testingGroups = persistentSetOf(),
                testingNodes = persistentSetOf(),
            )
            loadProxies()
            // 重启会换 revision，provider 缓存随之换代，开着开关就重读一遍
            if (_showNodeIp.value) loadNodeAddresses()
        } else {
            nodeProviderMap = emptyMap()
            _uiState.value = ProxyUiState()
        }
    }

    fun loadProxies() {
        val repo = repository ?: return
        _uiState.value = _uiState.value.copy(error = "")

        loadJob?.cancel()
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = true, requestId = requestId)
        }
    }

    /** 仅在存在自动选择组（URLTest / Fallback）且无活跃请求时静默同步最新出口与延迟。 */
    fun refreshAutoGroups() {
        val repo = repository ?: return
        if (_uiState.value.testingGroups.isNotEmpty()) return
        if (_uiState.value.groups.none { !it.isSelector && it.isSelectable }) return
        refreshProxiesIfIdle(repo)
    }

    private fun refreshProxiesIfIdle(repo: MihomoRepository) {
        if (loadJob?.isActive == true) return
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = false, requestId = requestId)
        }
    }

    private suspend fun fetchAndApplyProxies(
        repo: MihomoRepository,
        reportError: Boolean,
        requestId: Long,
    ) = coroutineScope<Unit> {
        // 四个请求彼此无依赖，串行会把切 Tab 的刷新延迟叠成四个 RTT
        val groupsDeferred = async { repo.getGroups() }
        val proxiesDeferred = async { repo.getProxies() }
        val providersDeferred = async { repo.getProviders() }
        val configDeferred = async { repo.getConfig() }
        val groupsResult = groupsDeferred.await()
        val proxiesResult = proxiesDeferred.await()
        val providersResult = providersDeferred.await()
        val mode = configDeferred.await().getOrNull()?.mode?.lowercase().orEmpty()
        ensureActive()
        // 协程被 cancel 后 HTTP 响应仍可能已读完，二次校验 repo identity 与请求序号，
        // 防止旧 client 或被新请求取代的结果写到当前 UI
        if (repository !== repo || requestId != proxyRefreshId) return@coroutineScope

        groupsResult.onSuccess { groupsResponse ->
            // /proxies 只含 runtime 节点（proxies: 段 + 代理组），proxy-provider 节点
            // 的类型与延迟 history 要从 /providers/proxies 合并（runtime 优先补缺）
            val runtimeProxies = proxiesResult.getOrNull()?.proxies ?: emptyMap()
            val allProxies = runtimeProxies.toMutableMap()
            val providerOf = mutableMapOf<String, String>()
            runtimeProxies.forEach { (name, node) ->
                if (node.providerName.isNotEmpty()) {
                    providerOf[name] = node.providerName
                }
            }
            providersResult.getOrNull()?.providers?.forEach { (providerName, provider) ->
                provider.proxies.forEach { node ->
                    if (node.name !in runtimeProxies) {
                        allProxies.putIfAbsent(node.name, node)
                    }
                    providerOf.putIfAbsent(node.name, providerName)
                }
            }
            if (repository !== repo || requestId != proxyRefreshId) return@onSuccess
            nodeProviderMap = providerOf

            // 按提供商分组只认订阅提供商（对齐 zashboard：排除 default 与 Compatible，
            // 其余非订阅来源一律按无提供商处理，避免 PASS 等内置出站被分到代理组名下）
            val eligibleProviderNames = mutableSetOf<String>()
            val groupingProviderOf = mutableMapOf<String, String>()
            providersResult.getOrNull()?.providers?.forEach { (providerName, provider) ->
                if (providerName.equals("default", ignoreCase = true) ||
                    provider.vehicleType.equals("Compatible", ignoreCase = true)
                ) {
                    return@forEach
                }
                val displayProviderName = provider.name.ifBlank { providerName }
                eligibleProviderNames += displayProviderName
                provider.proxies.forEach { node ->
                    groupingProviderOf.putIfAbsent(node.name, displayProviderName)
                }
            }
            runtimeProxies.forEach { (name, node) ->
                if (node.providerName in eligibleProviderNames) {
                    groupingProviderOf[name] = node.providerName
                }
            }

            val globalGroup = groupsResponse.proxies.firstOrNull { it.name == GLOBAL_GROUP }
            val orderMap = globalGroup?.all?.withIndex()?.associate { it.value to it.index } ?: emptyMap()

            // 过滤 hidden 策略组；GLOBAL 同样遵循 hidden，但在全局模式下作为唯一生效出口强制保留
            val showGlobal = globalGroup != null && (!globalGroup.hidden || mode == MODE_GLOBAL)
            val orderedGroups = groupsResponse.proxies
                .filter { it.name != GLOBAL_GROUP && !it.hidden }
                .sortedBy { orderMap[it.name] ?: Int.MAX_VALUE }
            val arrangedGroups = when {
                globalGroup == null || !showGlobal -> orderedGroups
                mode == MODE_GLOBAL -> listOf(globalGroup) + orderedGroups
                else -> orderedGroups + globalGroup
            }

            val groups = arrangedGroups
                .map { node ->
                    val delays = mutableMapOf<String, Int>()
                    val nodeTypes = mutableMapOf<String, String>()
                    val nodeProviders = mutableMapOf<String, String>()
                    node.all.forEach { proxyName ->
                        val proxy = allProxies[proxyName]
                        val resolved = resolveDelay(proxyName, allProxies)
                        if (resolved != null) delays[proxyName] = resolved
                        if (proxy != null && proxy.type.isNotEmpty()) {
                            nodeTypes[proxyName] = proxy.type
                        }
                        groupingProviderOf[proxyName]?.let { nodeProviders[proxyName] = it }
                    }
                    ProxyGroupUi(
                        name = node.name,
                        type = node.type,
                        now = node.now,
                        all = node.all.toPersistentList(),
                        delays = delays.toPersistentMap(),
                        nodeTypes = nodeTypes.toPersistentMap(),
                        nodeProviders = nodeProviders.toPersistentMap(),
                        icon = node.icon,
                        fixed = node.fixed,
                        testUrl = node.testUrl,
                    )
                }
                .toPersistentList()
            _uiState.value = _uiState.value.copy(groups = groups, mode = mode)

            // 「恢复已保存选择」是每条连接做一次的事。挂在每次 loadProxies 上会让切代理
            // Tab、每次测速都把用户在其它客户端做的选择强推回去，还多出 N 次 PUT
            if (selectionsRestoredFor !== repo) {
                selectionsRestoredFor = repo
                restoreSelections(repo, groups)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            if (reportError && repository === repo && requestId == proxyRefreshId) {
                // 只存原因，前缀文案由渲染方本地化；describe 兜住 Ktor 无参异常的 null message
                Log.w(TAG, "loadProxies failed", it)
                _uiState.value = _uiState.value.copy(error = it.describe())
            }
        }
    }

    fun selectProxy(group: String, proxy: String) {
        val repo = repository ?: return
        val target = groupOf(group) ?: return
        // 不可选组 PUT 必定 400，提前挡下省一个 RTT
        if (!target.isSelectable) return
        val shouldCloseConnections = _closeConnectionsOnSwitch.value && target.now != proxy
        viewModelScope.launch {
            repo.selectProxy(group, proxy).onSuccess {
                if (repository !== repo) return@onSuccess
                val updated = _uiState.value.groups.map {
                    when {
                        it.name != group -> it
                        // 非 Selector 组的选中即固定，两个字段同步写
                        it.isSelector -> it.copy(now = proxy)
                        else -> it.copy(now = proxy, fixed = proxy)
                    }
                }
                _uiState.value = _uiState.value.copy(
                    groups = syncNestedGroupDelays(updated),
                )
                saveSelection(group, proxy)
                if (shouldCloseConnections) {
                    repo.closeAllConnections().onFailure {
                        Log.w(TAG, "Failed to close connections after switching node", it)
                    }
                }
            }
        }
    }

    /**
     * 解除固定。selections 记录必须一并删，它是 restoreSelections 的数据源，
     * 留着会在下次连接时把钉子推回去
     */
    fun unfixProxy(group: String) {
        val repo = repository ?: return
        viewModelScope.launch {
            repo.unfixProxy(group).onSuccess {
                // 校验先于 DB 写：clearSelection 按当前 uuid 定位，repo 切走后会误删新订阅
                if (repository !== repo) return@launch
                clearSelection(group)
                // now 由 mihomo 重新择优，本地推算不出
                loadProxies()
            }
        }
    }

    fun testGroupDelay(group: String) {
        val repo = repository ?: return
        if (group in _uiState.value.testingGroups) return
        val groupUi = groupOf(group)
        val nodes = groupUi?.all ?: return
        if (nodes.isEmpty()) return
        val currentFixed = groupUi.fixed.takeIf { it.isNotEmpty() && !groupUi.isSelector }
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups + group).toPersistentSet(),
        )

        var job: Job? = null
        job = viewModelScope.launch {
            // 内核逐个节点写入 history，healthcheck 期间定时拉取 /proxies 让延迟增量显示
            val pollJob = launch {
                while (isActive) {
                    delay(GROUP_TEST_POLL_INTERVAL_MS)
                    if (repository !== repo) break
                    refreshProxiesIfIdle(repo)
                }
            }
            try {
                repo.healthCheckGroup(group).getOrThrow()
                // 非 Selector 组恢复固定的节点
                if (currentFixed != null) repo.selectProxy(group, currentFixed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Group health check failed", e)
            } finally {
                pollJob.cancel()
                if (groupTestJobs[group] === job) {
                    groupTestJobs.remove(group)
                    _uiState.value = _uiState.value.copy(
                        testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
                    )
                }
                // 拨测结果在内核 history 里，重拉 /proxies 才能同步到组与父组延迟。
                if (repository === repo) loadProxies()
            }
        }
        groupTestJobs[group] = job
    }

    /** 点击测速中的组即取消：只取消该组的测速协程，并立即撤掉其测速标记。 */
    fun cancelGroupDelayTest(group: String) {
        val job = groupTestJobs.remove(group) ?: return
        job.cancel()
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
        )
    }

    fun testNodeDelay(nodeName: String) {
        val repo = repository ?: return
        if (nodeName in _uiState.value.testingNodes) return
        _uiState.value = _uiState.value.copy(
            testingNodes = (_uiState.value.testingNodes + nodeName).toPersistentSet(),
        )

        viewModelScope.launch {
            try {
                val provider = nodeProviderMap[nodeName]
                // 上游签名要求显式 testUrl/expectedStatus；沿用节点所属组的配置，缺省回 generate_204。
                val owningGroup = _uiState.value.groups.firstOrNull { nodeName in it.all }
                val testUrl = owningGroup?.testUrl.takeUnless { it.isNullOrEmpty() }
                    ?: "http://www.gstatic.com/generate_204"
                val result = if (provider != null) {
                    repo.getProviderProxyDelay(provider, nodeName, testUrl)
                } else {
                    repo.getProxyDelay(nodeName, testUrl)
                }
                if (repository !== repo) return@launch
                val delayValue = result.getOrNull()?.delay?.takeIf { it > 0 } ?: -1

                // 单节点就地更新延迟（若测的是嵌套子组，同步更新其当前出口节点及上层父组）
                val currentGroups = _uiState.value.groups
                val groupByName = currentGroups.associateBy { it.name }
                val targetNames = mutableSetOf(nodeName)
                var cur = groupByName[nodeName]?.now.orEmpty()
                var steps = groupByName.size + 1
                while (cur.isNotEmpty() && steps-- > 0) {
                    targetNames.add(cur)
                    cur = groupByName[cur]?.now.orEmpty()
                }

                val updatedGroups = currentGroups.map { group ->
                    if (group.all.any { it in targetNames }) {
                        val newDelays = group.delays.toMutableMap()
                        group.all.forEach { member ->
                            if (member in targetNames) {
                                newDelays[member] = delayValue
                            }
                        }
                        group.copy(delays = newDelays.toPersistentMap())
                    } else {
                        group
                    }
                }

                _uiState.value = _uiState.value.copy(groups = syncNestedGroupDelays(updatedGroups))
            } finally {
                _uiState.value = _uiState.value.copy(
                    testingNodes = (_uiState.value.testingNodes - nodeName).toPersistentSet(),
                )
            }
        }
    }

    private suspend fun saveSelection(group: String, proxy: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.insert(SelectionEntity(uuid = uuid, proxy = group, selected = proxy))
    }

    private fun groupOf(name: String): ProxyGroupUi? =
        _uiState.value.groups.firstOrNull { it.name == name }

    private suspend fun clearSelection(group: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.remove(uuid = uuid, proxy = group)
    }

    private suspend fun restoreSelections(repo: MihomoRepository, groups: ImmutableList<ProxyGroupUi>) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        val selections = dao.queryByUUID(uuid)
        if (selections.isEmpty()) return

        val selectionMap = selections.associate { it.proxy to it.selected }
        val updatedGroups = groups.toMutableList()

        for ((index, group) in groups.withIndex()) {
            if (!group.isSelectable) continue
            val saved = selectionMap[group.name] ?: continue
            if (saved !in group.all) continue
            // 非 Selector 组必须比 fixed：其 now 是择优结果，恰好等于 saved 时
            // 跳过会让该组停在未固定态
            if (saved == (if (group.isSelector) group.now else group.fixed)) continue

            repo.selectProxy(group.name, saved).onSuccess {
                updatedGroups[index] = if (group.isSelector) {
                    group.copy(now = saved)
                } else {
                    group.copy(now = saved, fixed = saved)
                }
            }
        }

        // 期间跑过 Room 查询与若干 selectProxy，repo 可能已被换掉；loadJob.cancel 之外
        // 再校一次身份，否则旧连接的恢复结果会覆盖新订阅的组
        if (repository !== repo) return
        _uiState.value = _uiState.value.copy(groups = updatedGroups.toPersistentList())
    }

    companion object {
        const val GLOBAL_GROUP = "GLOBAL"
        const val MODE_RULE = "rule"
        const val MODE_GLOBAL = "global"
        const val MODE_DIRECT = "direct"
        private const val GROUP_TEST_POLL_INTERVAL_MS = 1_000L
        private const val TAG = "ProxyViewModel"
    }

    /** 同步所有嵌套子组在父组中的显示延迟，使子组测速或切换节点后父组立即反映最新延迟。 */
    private fun syncNestedGroupDelays(groups: List<ProxyGroupUi>): ImmutableList<ProxyGroupUi> {
        val groupByName = groups.associateBy { it.name }
        fun resolveGroupEffectiveDelay(groupName: String): Pair<Boolean, Int?> {
            var curGroup = groupByName[groupName] ?: return false to null
            var remaining = groupByName.size + 1
            while (remaining-- > 0) {
                val now = curGroup.now
                if (now.isEmpty()) return false to null
                val nextGroup = groupByName[now]
                if (nextGroup == null || now in curGroup.delays) {
                    val d = curGroup.delays[now]
                    if (d != null || nextGroup == null) {
                        return (now in curGroup.all) to d
                    }
                }
                curGroup = nextGroup
            }
            return false to null
        }

        return groups.map { g ->
            var changed = false
            val newDelays = g.delays.toMutableMap()
            g.all.forEach { member ->
                if (member in groupByName) {
                    val (hasMemberNow, resolved) = resolveGroupEffectiveDelay(member)
                    if (resolved != null && newDelays[member] != resolved) {
                        newDelays[member] = resolved
                        changed = true
                    } else if (resolved == null && hasMemberNow && member in newDelays) {
                        newDelays.remove(member)
                        changed = true
                    }
                }
            }
            if (changed) g.copy(delays = newDelays.toPersistentMap()) else g
        }.toPersistentList()
    }

    /** 子组沿 now 取当前出口；步数上限防配置环。 */
    private fun resolveDelay(name: String, allProxies: Map<String, ProxyNode>): Int? {
        var current = name
        var remaining = allProxies.size + 1
        var fallbackDelay: Int? = null
        while (remaining-- > 0) {
            val proxy = allProxies[current] ?: return fallbackDelay
            val last = proxy.history.lastOrNull()
            val selfDelay = if (last != null) (if (last.delay > 0) last.delay else -1) else null
            if (proxy.now.isEmpty()) {
                return selfDelay ?: fallbackDelay
            }
            val next = allProxies[proxy.now]
            if (next == null || next.type.lowercase() in NonTestableOutboundTypes) {
                return selfDelay ?: fallbackDelay
            }
            if (selfDelay != null) {
                fallbackDelay = selfDelay
            }
            current = proxy.now
        }
        return fallbackDelay
    }
}
