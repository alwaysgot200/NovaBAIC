/*
 * Copyright (C) 2026 Verlintas
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * This file is part of BetterAIChat2.
 *
 * BetterAIChat2 is free software: you can redistribute it under the terms of the GNU
 * General Public License as published by the Free Software Foundation, either
 * version 3 of the License, or (at your option) any later version.
 *
 * BetterAIChat2 is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR
 * A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * BetterAIChat2. If not, see <https://www.gnu.org/licenses/>.
 */

package com.verlintas.baic2.floatball.account

import android.content.Context
import com.verlintas.baic2.core.data.repository.AgentRepository
import com.verlintas.baic2.core.model.Agent
import com.verlintas.baic2.core.model.ProviderId
import com.verlintas.baic2.floatball.rpa.RpaUserScope
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 好参谋账号门面：登录会话状态 + AI 网关凭证落地。
 *
 * - [session] 为唯一登录态事实源（启动时从 [AccountPrefs] 恢复，过期即未登录）；
 * - [applyGateway] 把卡密写成默认供应商的网关凭证（baseUrl 指向 LiteLLM 网关、
 *   apiKey=卡密，商业化方案 §6.3），与登录解耦：未登录不允许先写卡密；
 * - [logout] 同时清会话与卡密，防止换号继承上一账号的卡密额度；
 * - 错误一律以 `REASON_*` 常量返回/抛出，展示层映射 strings.xml 文案。
 */
@Singleton
class AccountManager @Inject constructor(
    private val prefs: AccountPrefs,
    private val api: AccountApi,
    private val agentRepository: AgentRepository,
    private val json: Json,
    @ApplicationContext private val context: Context,
) {

    private val _session = MutableStateFlow(prefs.loadSession())
    val session: StateFlow<AccountPrefs.Session?> = _session.asStateFlow()

    /** 测试注入/网关落盘用（单例级，不随 Activity 生命周期）。 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        val current = _session.value
        if (current != null && current.userId > 0) {
            RpaUserScope.switchTo(context, current.userId)
        } else if (current != null) {
            // 旧版本升级：会话里还没有 userId，后台补一次 /getInfo 再切用户库。
            ioScope.launch { refreshAccountInfo(current) }
        }
        if (current != null) {
            // 启动心跳（方案 §8.2）：token 虽长期有效，但可能已被踢或额度到期回收；
            // 只认 401，网络不可达不打断离线使用。
            ioScope.launch {
                if (!heartbeat()) {
                    expireSession()
                }
            }
            // 老用户升级：已登录但没有本地卡密时补领一次注册赠送卡密钥（幂等、可静默失败）。
            ioScope.launch { ensureSignupGateway() }
            // 周期心跳：6 小时一次（服务端 30 天无心跳才回收，6 小时足够保住席位）；
            // 会话已清空则退出循环，下次登录重新起。
            ioScope.launch {
                while (true) {
                    delay(HEARTBEAT_INTERVAL_MS)
                    if (_session.value == null) break
                    if (!heartbeat()) {
                        expireSession()
                        break
                    }
                }
            }
        }
    }

    /** 旧会话补齐 userId/tenantId；失败（断网/过期）保持原样，不阻断使用。 */
    private suspend fun refreshAccountInfo(current: AccountPrefs.Session) {
        val info = runCatching { api.getInfo(current.accessToken) }.getOrNull() ?: return
        val updated = current.copy(userId = info.userId, tenantId = info.tenantId ?: current.tenantId)
        prefs.saveSession(updated)
        _session.value = updated
        RpaUserScope.switchTo(context, info.userId)
    }

    val isLoggedIn: Boolean get() = _session.value != null

    /** 获取登录验证码；服务端开关关闭时 [AccountApi.Captcha.enabled] 为 false。 */
    suspend fun fetchCaptcha(): AccountApi.Captcha = api.fetchCaptcha()

    /**
     * 账号密码登录。成功保存会话并刷新 [session]；
     * 失败抛 [AccountException]（REASON_* + 服务端原因），由展示层映射文案。
     *
     * 设备额度（方案 2026-12-05）：
     * - 7169 无可用额度 → 直接失败，提示充值/下线其他设备；
     * - 7170 池满可踢 → 抛给展示层弹确认框，用户确认后带 [confirmKick] + [confirmTicket]
     *   重试（票据是单次的，验证码已被上一轮消费）。
     */
    suspend fun login(
        username: String,
        password: String,
        code: String?,
        uuid: String?,
        confirmKick: Boolean = false,
        confirmTicket: String? = null,
    ): AccountApi.LoginResult {
        val result = api.login(username, password, code, uuid, confirmKick, confirmTicket)
        // 登录后立即取 userId：本机 RPA 库按用户分区（多产品方案 §4.10.4），
        // 拿不到 userId 不允许继续，避免把两个账号写进同一个库。
        val info = api.getInfo(result.accessToken)
        val session = AccountPrefs.Session(
            username = username,
            accessToken = result.accessToken,
            refreshToken = result.refreshToken,
            // expire_in 已按设备额度到期时刻截断（方案 §8.1），到期即回登录页。
            expireAtMs = System.currentTimeMillis() + result.expireInSeconds * 1_000L,
            userId = info.userId,
            tenantId = info.tenantId,
        )
        prefs.saveSession(session)
        // 换号登录：清掉上一账号的离线快照，首次拉取前不展示他人余额。
        prefs.clearSnapshots()
        _session.value = session
        RpaUserScope.switchTo(context, info.userId)
        // 新用户注册奖励开箱即用：登录后后台领取本人赠送卡密钥（不阻断登录）。
        ioScope.launch { ensureSignupGateway() }
        return result
    }

    /** 7170 待下线设备（展示层弹确认框；非 7170 返回 null）。 */
    fun deviceKick(error: AccountException): AccountApi.DeviceKick? = api.deviceKick(error)

    /** 设备额度总览（我的页展示：免费位 / 共享付费池 / 在线设备）。 */
    suspend fun deviceQuota(): AccountApi.Quota {
        val current = _session.value ?: throw AccountException(REASON_NOT_LOGGED_IN)
        return api.deviceQuota(current.accessToken)
    }

    /**
     * 产品套餐购买链接（服务端按 `product_plan.pay_product_id` 拼出的 80fafa 商品页）。
     *
     * 商品 ID 属于运营配置，客户端不写死；未登录抛 [REASON_NOT_LOGGED_IN]。
     */
    suspend fun planPayUrl(productKey: String = AccountApi.PRODUCT_ID): String {
        val current = _session.value ?: throw AccountException(REASON_NOT_LOGGED_IN)
        return api.planPayUrl(current.accessToken, productKey)
    }

    /**
     * 申请 Web 单点登录一次性 ticket（全平台积分计费方案 U5）。
     *
     * 用于 WebView 免登录打开站内页（套餐/订阅页 `/admin/market/subscriptions`）；
     * [target] 必须是 `/admin/` 开头的站内路径，由服务端强校验。
     */
    suspend fun webTicket(target: String): String {
        val current = _session.value ?: throw AccountException(REASON_NOT_LOGGED_IN)
        return api.requestWebTicket(current.accessToken, target)
    }

    /** 本人自助下线某台在线设备（只能下线自己的会话）。 */
    suspend fun kickDeviceSession(sessionId: Long) {
        val current = _session.value ?: throw AccountException(REASON_NOT_LOGGED_IN)
        api.kickDeviceSession(current.accessToken, sessionId)
    }

    /**
     * 设备会话心跳（方案 §8.2，6 小时一次 + 启动校验）。
     *
     * @return true 会话仍有效；false 被踢/额度回收（调用方静默登出）。
     *   网络不可达按 true 处理，离线不误踢。
     */
    suspend fun heartbeat(): Boolean {
        val current = _session.value ?: return false
        return try {
            api.checkClientSession(current.accessToken)
            true
        } catch (e: AccountException) {
            !e.reason.equals("REASON_UNAUTHORIZED", ignoreCase = true)
        }
    }

    /** 退出登录：会话与卡密一起清空（换号不得继承上一账号的卡密额度）。 */
    fun logout() {
        prefs.clearSession()
        prefs.clearCardKey()
        prefs.clearSnapshots()
        _session.value = null
        RpaUserScope.switchTo(context, 0L)
    }

    /**
     * 会话失效（服务端 401）：只清登录态，保留已落盘的卡密——
     * AI 网关凭证与登录解耦（[applyGateway]），token 过期不应顺带中断已购额度。
     */
    fun expireSession() {
        prefs.clearSession()
        _session.value = null
        RpaUserScope.switchTo(context, 0L)
    }

    /**
     * 新用户注册奖励开箱即用（方案 2026-12-12）：本地没有已绑卡密时，
     * 向服务端领取本人注册赠送卡（SB 前缀）的网关密钥并落成默认供应商凭证。
     *
     * 只在「从未绑定过卡密 且 默认供应商没有可用密钥」时执行——用户手工配置过的
     * 密钥绝不覆盖（只有已经配好 key 的供应商才跳过）；失败静默降级
     * （不影响登录，仍可在账户页手工绑卡）。
     */
    private suspend fun ensureSignupGateway() {
        if (prefs.loadCardKey() != null) return
        val existing = agentRepository.getDefaultAgent()
        if (existing != null) {
            // 已有默认供应商：仅当它没有可解密的密钥时才补（避免覆盖用户自有 key）
            val configuredKey = runCatching { agentRepository.resolveConfig(existing.id)?.apiKey }.getOrNull()
            if (!configuredKey.isNullOrBlank()) return
        }
        val token = _session.value?.accessToken ?: return
        val cardKey = runCatching { api.ensureSignupCardKey(token) }.getOrNull() ?: return
        applyGateway(cardKey)
    }

    /**
     * 把 [cardKey] 落成 AI 网关凭证：默认供应商 baseUrl 指向
     * [AccountApi.gatewayBaseUrl]、apiKey=卡密（Bearer 鉴权，LiteLLM 虚拟 key）。
     *
     * 成功返回 null 并持久化卡密；失败返回 `REASON_*` 常量（不落盘、不改供应商）。
     */
    suspend fun applyGateway(cardKey: String, model: String = DEFAULT_GATEWAY_MODEL): String? {
        if (cardKey.isBlank()) return REASON_CARD_INVALID
        return runCatching {
            val existing = agentRepository.getDefaultAgent()
            if (existing == null) {
                // 首次绑定卡密：直接创建云端默认 Agent（用户无需再手填 key/地址）。
                agentRepository.save(
                    Agent(
                        name = DEFAULT_AGENT_NAME,
                        provider = ProviderId.OPENAI_COMPATIBLE,
                        baseUrl = api.gatewayBaseUrl(),
                        model = model,
                        isDefault = true,
                    ),
                    cardKey,
                )
            } else {
                agentRepository.update(
                    existing.copy(baseUrl = api.gatewayBaseUrl(), model = model),
                    newPlaintextApiKey = cardKey,
                )
            }
            prefs.saveCardKey(cardKey)
            null
        }.getOrElse { REASON_GATEWAY }
    }

    /**
     * 注册好参谋账号（productId=haocanmou，需邮箱验证后激活）。成功返回服务端结果；
     * 失败抛 [AccountException]（REASON_* + 服务端原因），由展示层映射文案。
     * 注册不自动登录——验证邮箱后再由用户登录（登录门口径不变）。
     */
    suspend fun register(
        email: String,
        phone: String,
        smsCode: String,
        password: String,
        confirmPassword: String,
        code: String?,
        uuid: String?,
    ): AccountApi.RegisterResult =
        api.register(email, phone, smsCode, password, confirmPassword, code, uuid)

    /** 发送注册短信验证码（图形验证码开启时 [code]/[uuid] 必填，仅校验不消费）。 */
    suspend fun sendSmsCode(phone: String, code: String?, uuid: String?) =
        api.sendSmsCode(phone, code, uuid)

    /** 重发邮箱验证邮件（注册成功卡片上用户未收到邮件时使用）。 */
    suspend fun resendActivation(email: String) = api.resendActivation(email)

    /**
     * 装包登录门：仅“全新安装”强制先登录；覆盖升级必须保留登录态。
     * 规则：
     *  - 本机已有登录过的时间戳（非 0）→ 永不因安装/升级触发登录门；
     *  - 时间戳为 0 且当前无会话 → 全新安装，触发登录门；
     *  - 时间戳为 0 但已有有效会话 → 旧版本遗留升级，按升级处理，补记时间戳。
     *
     * 旧实现比较包 `lastUpdateTime`，任何安装/升级都会强制重登；本方法改为
     * 只认“本机是否登录过”，从根上满足升级不重登。
     */
    fun installGatePending(): Boolean =
        prefs.loadInstallGateTime() == 0L && !isLoggedIn

    /** 消费装包登录门（登录成功后调用）。 */
    fun consumeInstallGate() {
        prefs.saveInstallGateTime(System.currentTimeMillis())
    }

    /** 旧版本升级兼容：已有会话但从未记录过时间戳时，静默补记一次。 */
    fun ensureInstallGateRecorded() {
        if (prefs.loadInstallGateTime() == 0L) {
            prefs.saveInstallGateTime(System.currentTimeMillis())
        }
    }

    /**
     * 绑定使用卡密：服务端绑定归属 + 面额入账成功后把卡密落成 AI 网关凭证。
     * 成功返回该卡信息（含该卡余额/到期）；失败抛 [AccountException]（REASON_*）。
     */
    suspend fun enableCard(cardKey: String): AccountApi.CardInfo {
        val token = _session.value?.accessToken ?: throw AccountException(REASON_NOT_LOGGED_IN)
        val info = api.enableCard(token, cardKey.trim())
        applyGateway(cardKey.trim())?.let { reason ->
            // 服务端已入账但本地网关落盘失败：不回滚入账（积分是用户的），
            // 报因让用户重试绑定（服务端幂等，重试安全）。
            throw AccountException(reason)
        }
        return info
    }

    /**
     * 我的已绑定卡密列表（服务端实时余额/到期）；未登录抛 [AccountException]。
     * 成功即覆盖离线快照，供断网时继续展示存量卡密。
     */
    suspend fun myCards(): List<AccountApi.MyCard> {
        val token = _session.value?.accessToken ?: throw AccountException(REASON_NOT_LOGGED_IN)
        val cards = api.fetchMyCards(token)
        runCatching { prefs.saveCardsSnapshot(json.encodeToString(cards)) }
        return cards
    }

    /**
     * 查询积分钱包；未登录抛 [AccountException]，网络/服务端错误同。
     * 成功即覆盖离线快照，供断网时继续展示存量积分。
     */
    suspend fun wallet(): AccountApi.Wallet {
        val token = _session.value?.accessToken ?: throw AccountException(REASON_NOT_LOGGED_IN)
        val wallet = api.fetchWallet(token)
        runCatching { prefs.saveWalletSnapshot(json.encodeToString(wallet)) }
        return wallet
    }

    /** 离线兜底的最近一次成功钱包快照；无缓存或解析失败返回 null。 */
    fun cachedWallet(): AccountApi.Wallet? =
        prefs.loadWalletSnapshot()?.let { raw ->
            runCatching { json.decodeFromString<AccountApi.Wallet>(raw) }.getOrNull()
        }

    /** 离线兜底的最近一次成功卡密快照；无缓存或解析失败返回空列表。 */
    fun cachedCards(): List<AccountApi.MyCard> =
        prefs.loadCardsSnapshot()?.let { raw ->
            runCatching { json.decodeFromString<List<AccountApi.MyCard>>(raw) }.getOrNull()
        }.orEmpty()

    /**
     * 测试免登录（仅 [AccountApi.TEST_LOGIN_ENABLED] 构建放行）：
     * `am start --es debugToken <token> [--es debugUsername <name>] [--es debugRefreshToken <rt>]
     * [--el debugExpireSeconds <s>]` 直接注入登录会话，跳过登录框，供自动化测试用。
     *
     * 成功返回 true（会话已落盘并刷新 [session]，装包登录门一并消费）；
     * 开关关闭或未带 debugToken 返回 false（完全走正常登录门）。
     * 生产 https 构建恒不放行，不留绕过入口。
     */
    fun debugInjectFromIntent(
        context: android.content.Context,
        intent: android.content.Intent?,
    ): Boolean {
        if (!AccountApi.TEST_LOGIN_ENABLED) return false
        val token = intent?.getStringExtra("debugToken")?.takeIf { it.isNotBlank() } ?: return false
        val session = AccountPrefs.Session(
            username = intent.getStringExtra("debugUsername")?.takeIf { it.isNotBlank() }
                ?: "test-account",
            accessToken = token,
            refreshToken = intent.getStringExtra("debugRefreshToken")?.takeIf { it.isNotBlank() },
            expireAtMs = System.currentTimeMillis() +
                (intent.getLongExtra("debugExpireSeconds", 30L * 24 * 60 * 60) * 1_000L),
        )
        prefs.saveSession(session)
        _session.value = session
        // RPA 库按 userId 分区（多产品方案 §4.10.4）：注入会话不带 userId，先与
        // 退出登录同口径切回共享 legacy 库，再补一次 /getInfo 回填 userId 并切到
        // 该用户库——与正式登录一致，避免多账号共用 legacy 目录。
        RpaUserScope.switchTo(context, 0L)
        ioScope.launch { refreshAccountInfo(session) }
        // 自动化测试一并注入卡密与模型（等价于用户绑定卡密后的网关落盘），
        // 读不到卡密或默认 Agent 缺失时静默跳过，不阻断登录注入本身。
        intent.getStringExtra("debugCardKey")?.takeIf { it.isNotBlank() }?.let { cardKey ->
            val model = intent.getStringExtra("debugModel")?.takeIf { it.isNotBlank() }
                ?: DEFAULT_GATEWAY_MODEL
            ioScope.launch { applyGateway(cardKey, model) }
        }
        // 免登录即视为已过装包登录门，否则首启仍会被门拦回登录页。
        consumeInstallGate()
        return true
    }

    companion object {
        /** 错误原因常量（展示层映射 strings.xml 文案）。 */
        const val REASON_NO_AGENT = "REASON_NO_AGENT"
        const val REASON_CARD_INVALID = "REASON_CARD_INVALID"
        const val REASON_GATEWAY = "REASON_GATEWAY"
        const val REASON_NOT_LOGGED_IN = "REASON_NOT_LOGGED_IN"

        /** 默认云端模型（与 service 端 defaultModel 一致）。 */
        const val DEFAULT_GATEWAY_MODEL = "deepseek-flash"

        /** 首次绑定卡密时自动创建的默认 Agent 名称（不暴露给配置向导的卡片文案）。 */
        const val DEFAULT_AGENT_NAME = "好参谋 AI"

        /** 设备会话心跳间隔（6 小时，方案 §8.2；服务端 30 天无心跳才回收席位）。 */
        const val HEARTBEAT_INTERVAL_MS = 6L * 60L * 60L * 1000L
    }
}
