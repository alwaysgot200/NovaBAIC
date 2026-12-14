/*
 * Copyright (C) 2026 Verlintas
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * This file is part of BetterAIChat2.
 *
 * BetterAIChat2 is free software: you can redistribute it and/or modify it under the terms of the GNU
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

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.verlintas.baic2.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 账号接口错误。[reason] 为 `REASON_*` 常量（展示层映射 strings.xml 文案）；
 * [serverMsg] 为服务端动态中文原因（DTO 校验/业务报错原文），有值时优先展示。
 * [code] / [data] 保留服务端业务码与 `data`——设备授权 7170 的 `kickDevice` 与
 * `confirmTicket` 都在 data 里，丢字段会导致「确认下线」弹窗拿不到设备名。
 */
class AccountException(
    val reason: String,
    val serverMsg: String? = null,
    val code: Int? = null,
    val data: JsonObject? = null,
    cause: Throwable? = null,
) : Exception(serverMsg ?: reason, cause)

/**
 * 好参谋账号服务端接口（autojs6_Management，Result 信封 {code,msg,data}）。
 *
 * 覆盖登录链路（验证码获取、账号密码登录）与注册链路（[register]，productId=haocanmou，
 * 注册即用、只绑好参谋产品角色）。注册在 App 内走原生表单直连本接口，不再内嵌站点
 * WebView 页面（WebView 的输入法插入点异常与软键盘遮挡在客户端无法可靠修复）。
 * 复用 Hilt 注入的共享 OkHttpClient / Json，不自行 new；失败统一抛 [AccountException]，
 * 由 UI 映射文案。生产环境接口加密关闭（CRYPTO_ENABLED=false），明文 JSON 即契约。
 * 服务器根地址按环境分流（[SERVER_ORIGIN]，debug=测试、release=生产），
 * 由 server-config.properties 构建注入，不向用户暴露。
 */
@Singleton
class AccountApi @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    @ApplicationContext private val context: Context,
) {

    /**
     * 登录图形验证码（服务端开关关闭时 [enabled]=false，登录不带验证码）。
     * [image] 为服务端 svg-captcha 的 SVG 原文（`<svg` 开头）或 base64 位图，
     * 与 Web 端 toDataUrl 的判别口径一致，展示层按前缀分流渲染。
     */
    data class Captcha(val enabled: Boolean, val uuid: String, val image: String)

    data class LoginResult(
        val accessToken: String,
        val refreshToken: String?,
        val expireInSeconds: Long,
        val refreshExpireInSeconds: Long?,
        /** 本次登录占用的设备席位（设备授权方案 §10.1；旧服务端为 null）。 */
        val seatType: String? = null,
        /** 席位到期时刻（ISO-8601；免费位为 null）。 */
        val seatExpiresAt: String? = null,
        /** 7170 确认后真正被下线的最早授权设备名（提示用）。 */
        val kickedDeviceName: String? = null,
    )

    /**
     * 设备池已满时的待下线设备（7170 响应 `data.kickDevice`，方案 §7.2）。
     *
     * [confirmTicket] 是服务端下发的单次确认票据：图形验证码已被上一轮登录消费，
     * 用户点「确认下线」后必须带票据重试，否则会卡在验证码错误。
     */
    data class DeviceKick(
        val sessionId: Long,
        val deviceName: String,
        val productKey: String,
        val loginAt: String?,
        val confirmTicket: String?,
    )

    /**
     * 当前登录人（`GET /api/v1/getInfo`，非 Result 信封）。
     * [userId] 用于本机 RPA 库分区（多产品方案 §4.10.4）；旧会话升级后靠它补齐。
     */
    data class AccountInfo(val userId: Long, val tenantId: String?)

    /**
     * 注册结果（`POST /api/v1/auth/register-company`）。
     * 服务端统一要求邮箱验证：[activationRequired] 恒为 true，
     * [mailSent] 表示本轮验证邮件是否发出，[message] 为服务端成功文案。
     */
    data class RegisterResult(
        val tenantId: String?,
        val activationRequired: Boolean,
        /** 验证邮件是否发送成功（false 时引导用户重发） */
        val mailSent: Boolean,
        val message: String?,
    )

    /**
     * 积分钱包（毫积分字符串，BigInt 序列化为字符串的契约）。
     * [pointsExpireAt] 为 ISO-8601 或 null（无过期）。
     */
    @Serializable
    data class Wallet(
        val pointsBalanceMilli: String,
        val pointsExpireAt: String? = null,
    )

    /** 卡密启用结果：入账凭证 + 钱包快照 + 该卡余额/到期（绑定后就地展示用）。 */
    data class CardInfo(
        val cardNo: String,
        val wallet: Wallet,
        val activatedAt: String?,
        val cardBalanceMilli: String,
        val cardExpireAt: String?,
    )

    /**
     * 我的已绑定卡密（[GET /api/v1/point-card/my-cards]，服务端实时值）。
     * 服务端只回**有效卡**（ACTIVE / 未过期 / 仍有余额）且按 `boundAt` 升序，
     * 首张即当前正在消耗的卡（账户总积分按绑定先后逐卡扣，用完自动溢到下一张）。
     * [balanceMilli] 为该卡剩余额度（毫积分字符串，由时间轴水位法派生；
     * 卡到 [expireAt] 后冻结剩余，不再参与扣点）。
     */
    @Serializable
    data class MyCard(
        val cardNo: String,
        val facePoints: Int,
        val balanceMilli: String,
        val expireAt: String? = null,
        val activatedAt: String? = null,
        val boundAt: String? = null,
        val status: String,
    )

    /** App 端输出精细度档位。 */
    @Serializable
    data class GatewayMode(
        val key: String,
        val label: String = "",
        val maxTokens: Int = 4096,
    )

    /** App 端模型目录项（服务端只回展示信息，无 key/上游地址）。 */
    @Serializable
    data class GatewayModel(
        val key: String,
        val displayName: String = "",
        val coefficientMilli: Int = 1000,
        val coefficientLabel: String = "",
        val supportsReasoning: Boolean = false,
        val modes: List<GatewayMode> = emptyList(),
    )

    /** App 端 LLM 网关配置（baseUrl 为相对路径，调用方拼绝对地址）。 */
    data class GatewayConfig(
        val baseUrl: String,
        val defaultModel: String,
        val models: List<GatewayModel>,
    )

    /** 当前服务端根地址（[SERVER_ORIGIN]，环境配置文件注入，用户不可见）。 */
    private fun origin(): String = SERVER_ORIGIN

    /** LiteLLM 网关 OpenAI 兼容前缀（nginx /llm/ 剥前缀转发，商业化方案 §6.3）。 */
    fun gatewayBaseUrl(): String = "${origin()}/llm/v1"

    /** 获取登录验证码；网络失败返回 disabled 验证码（登录由服务端兜底校验开关）。 */
    suspend fun fetchCaptcha(): Captcha = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${origin()}/api/v1/auth/code").get().build()
        runCatching {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                val obj = data.jsonObject
                Captcha(
                    enabled = obj["captchaEnabled"]?.jsonPrimitive?.content == "true",
                    uuid = obj["uuid"]?.jsonPrimitive?.content.orEmpty(),
                    image = obj["img"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
        }.getOrElse { Captcha(enabled = false, uuid = "", image = "") }
    }

    /**
     * 发送注册短信验证码（`POST /api/v1/auth/sms-code`，scene=register 免登录）。
     *
     * 服务端在开启图形验证码时只校验不消费 [code]/[uuid]（注册提交时同一张图再用一次），
     * 同一手机号 60 秒冷却、每日与每 IP 均有限流；失败抛 [AccountException]，
     * [AccountException.serverMsg] 为「发送过于频繁」「验证码错误」等服务端原因原文。
     */
    suspend fun sendSmsCode(
        phone: String,
        code: String?,
        uuid: String?,
    ): Unit = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("phone", phone)
            put("scene", SMS_SCENE_REGISTER)
            if (!code.isNullOrBlank()) put("code", code)
            if (!uuid.isNullOrBlank()) put("uuid", uuid)
        }
        val request = Request.Builder()
            .url("${origin()}/api/v1/auth/sms-code")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                envelope(response.code, response.body?.string().orEmpty())
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    suspend fun login(
        username: String,
        password: String,
        code: String?,
        uuid: String?,
        confirmKick: Boolean = false,
        confirmTicket: String? = null,
    ): LoginResult = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("username", username)
            put("password", password)
            if (!code.isNullOrBlank()) put("code", code)
            if (!uuid.isNullOrBlank()) put("uuid", uuid)
            put("clientId", CLIENT_ID)
            put("grantType", GRANT_TYPE)
            // 设备授权（方案 §6.3/§10.1）：productKey 服务端只做一致性校验，
            // deviceId 用于「同机重登去重 + 额度占位」，缺失会被拒登。
            put("productKey", CLIENT_ID)
            put("deviceId", deviceId())
            put("deviceName", deviceName())
            if (confirmKick) {
                put("confirmKick", true)
                if (!confirmTicket.isNullOrBlank()) put("confirmTicket", confirmTicket)
            }
        }
        val request = Request.Builder()
            .url("${origin()}/api/v1/auth/login")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                val obj = data.jsonObject
                val accessToken = obj["access_token"]?.jsonPrimitive?.content
                    ?: throw AccountException(REASON_BAD_RESPONSE)
                val seat = obj["deviceQuota"] as? JsonObject
                val kicked = obj["kickedDevice"] as? JsonObject
                LoginResult(
                    accessToken = accessToken,
                    refreshToken = obj["refresh_token"]?.jsonPrimitive?.content,
                    expireInSeconds = obj["expire_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3_600L,
                    refreshExpireInSeconds = obj["refresh_expire_in"]?.jsonPrimitive?.content?.toLongOrNull(),
                    seatType = seat?.str("seatType"),
                    seatExpiresAt = seat?.str("expiresAt"),
                    kickedDeviceName = kicked?.str("deviceName"),
                )
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * 从 7170（设备额度已满可踢）错误里取出待下线设备与确认票据。
     *
     * @return 非 7170 或 data 缺字段时返回 null（调用方按普通登录失败处理）。
     */
    fun deviceKick(error: AccountException): DeviceKick? {
        if (error.code != CODE_DEVICE_QUOTA_CONFIRM) return null
        val kick = error.data?.get("kickDevice") as? JsonObject ?: return null
        val ticket = error.data?.str("confirmTicket")
        return DeviceKick(
            sessionId = kick.str("sessionId")?.toLongOrNull() ?: 0L,
            deviceName = kick.str("deviceName").orEmpty(),
            productKey = kick.str("productKey").orEmpty(),
            loginAt = kick.str("loginAt"),
            confirmTicket = ticket,
        )
    }

    /**
     * 设备会话心跳（`POST /api/v1/auth/client-session/check`，方案 §8.2）。
     *
     * 服务端校验会话行 + deviceId 并刷新 lastSeenAt；被踢/额度回收返回 401，
     * 调用方据此静默登出。网络不可达由调用方忽略（离线仍可用）。
     */
    suspend fun checkClientSession(accessToken: String) = withContext(Dispatchers.IO) {
        val payload = buildJsonObject { put("deviceId", deviceId()) }
        val request = Request.Builder()
            .url("${origin()}/api/v1/auth/client-session/check")
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                envelope(response.code, response.body?.string().orEmpty())
                Unit
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /** 在线设备（额度总览 sessions 项）。 */
    data class QuotaSession(
        val id: Long,
        val productKey: String,
        val deviceName: String,
        val seatType: String,
        val loginAt: String?,
        val expiresAt: String?,
        val current: Boolean,
    )

    /** 设备额度总览（`GET /device/quota`，方案 §10.2）。 */
    data class Quota(
        val capacity: Long,
        val paidUsed: Long,
        val used: Long,
        val maxDevices: Long,
        val nextExpiresAt: String?,
        val sessions: List<QuotaSession>,
    )

    /**
     * 设备额度总览（各产品套餐 `seats + bonusSeats`；旧免费位 + 共享付费池口径已废止）。
     *
     * 展示「每产品 1 台免费位 / 共享付费池容量 / 在线设备」，并提供自助下线。
     */
    suspend fun deviceQuota(accessToken: String): Quota = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/device/quota")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val root = envelope(response.code, response.body?.string().orEmpty()).jsonObject
                val sessions = root["sessions"]?.jsonArray?.mapNotNull { item ->
                    val obj = item as? JsonObject ?: return@mapNotNull null
                    QuotaSession(
                        id = obj.str("id")?.toLongOrNull() ?: 0L,
                        productKey = obj.str("productKey").orEmpty(),
                        deviceName = obj.str("deviceName").orEmpty(),
                        seatType = obj.str("seatType").orEmpty(),
                        loginAt = obj.str("loginAt"),
                        expiresAt = obj.str("expiresAt"),
                        current = obj.str("current")?.toBooleanStrictOrNull() ?: false,
                    )
                } ?: emptyList()
                Quota(
                    capacity = root.str("capacity")?.toLongOrNull() ?: 0L,
                    paidUsed = root.str("paidUsed")?.toLongOrNull() ?: 0L,
                    used = root.str("used")?.toLongOrNull() ?: 0L,
                    maxDevices = root.str("maxDevices")?.toLongOrNull() ?: 0L,
                    nextExpiresAt = root.str("nextExpiresAt"),
                    sessions = sessions,
                )
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * 产品套餐购买链接（`GET /commerce/product-plans/pay-url`）。
     *
     * 商品 ID 由服务端 `product_plan.pay_product_id` 定义（80fafa 商品页），
     * 客户端不得写死；未配置商品 ID 时服务端返回 7187。
     */
    suspend fun planPayUrl(accessToken: String, productKey: String, planId: String? = null): String =
        withContext(Dispatchers.IO) {
            val productQuery = java.net.URLEncoder.encode(productKey, "UTF-8")
            val planQuery = planId?.takeIf { it.isNotBlank() }
                ?.let { "&planId=" + java.net.URLEncoder.encode(it, "UTF-8") }
                .orEmpty()
            val request = Request.Builder()
                .url("${origin()}/api/v1/commerce/product-plans/pay-url?productKey=$productQuery$planQuery")
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                data.jsonObject["payUrl"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: throw AccountException(REASON_BAD_RESPONSE)
            }
        }

    /** 自有设备下线（只能下线自己的会话，方案 §10.2）。 */
    suspend fun kickDeviceSession(accessToken: String, sessionId: Long) =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${origin()}/api/v1/device/quota/sessions/$sessionId/kick")
                .header("Authorization", "Bearer $accessToken")
                .post("{}".toRequestBody(JSON_MEDIA))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    envelope(response.code, response.body?.string().orEmpty())
                    Unit
                }
            } catch (e: AccountException) {
                throw e
            } catch (e: Exception) {
                throw AccountException(REASON_NETWORK, cause = e)
            }
        }

    /** 稳定设备标识（与服务端额度占位绑定；不含硬件序列号）。 */
    @SuppressLint("HardwareIds")
    private fun deviceId(): String {
        val raw = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() } ?: "unknown"
        return "$CLIENT_ID-$raw"
    }

    /** 设备名（服务端审计/踢人弹窗展示用）。 */
    private fun deviceName(): String =
        listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .take(64)

    /** 当前登录人资料（`GET /api/v1/getInfo`，返回体无 `data` 信封）。 */
    suspend fun getInfo(accessToken: String): AccountInfo = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/getInfo")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw AccountException(REASON_NETWORK)
                val root = json.parseToJsonElement(body).jsonObject
                val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull()
                if (code != null && code != 200) {
                    throw AccountException(REASON_BAD_RESPONSE, root["msg"]?.jsonPrimitive?.content)
                }
                // 兼容直接返回 user 与 Result 信封两种形态（服务端历史实现差异）。
                val user = root["user"]?.jsonObject
                    ?: root["data"]?.jsonObject?.get("user")?.jsonObject
                    ?: throw AccountException(REASON_BAD_RESPONSE)
                val userId = user["userId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                if (userId <= 0) throw AccountException(REASON_BAD_RESPONSE)
                AccountInfo(
                    userId = userId,
                    tenantId = user["tenantId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                )
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * 申请 Web 单点登录一次性 ticket（`POST /api/v1/auth/web-ticket`）。
     *
     * 需登录态；`target` 只允许 `/admin/` 站内路径，由服务端校验（多产品方案 §4.11）。
     * ticket 60 秒内有效且只能兑换一次，WebView 用 `#ticket=` 打开并换取正常会话。
     */
    suspend fun requestWebTicket(accessToken: String, target: String): String =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("target", target)
                put("clientId", CLIENT_ID)
            }
            val request = Request.Builder()
                .url("${origin()}/api/v1/auth/web-ticket")
                .header("Authorization", "Bearer $accessToken")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val data = envelope(response.code, response.body?.string().orEmpty())
                    data.jsonObject["ticket"]?.jsonPrimitive?.content
                        ?.takeIf { it.isNotBlank() }
                        ?: throw AccountException(REASON_BAD_RESPONSE)
                }
            } catch (e: AccountException) {
                throw e
            } catch (e: Exception) {
                throw AccountException(REASON_NETWORK, cause = e)
            }
        }

    /**
     * 注册好参谋账号（`POST /api/v1/auth/register-company`）。
     *
     * 只提交产品注册必需字段：邮箱（即登录账号）、手机号 + 短信验证码、密码、确认密码、
     * 图形验证码；昵称/企业名称由服务端按邮箱前缀生成默认值。服务端注册后统一
     * 签发激活令牌并发送验证邮件，**邮箱验证通过后才可登录**（activationRequired）。
     * 服务端限流每分钟 5 次；失败抛 [AccountException]（[AccountException.serverMsg]
     * 为 DTO 校验/业务原因原文，UI 直接展示）。
     */
    suspend fun register(
        email: String,
        phone: String,
        smsCode: String,
        password: String,
        confirmPassword: String,
        code: String?,
        uuid: String?,
    ): RegisterResult = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("email", email)
            put("phone", phone)
            put("smsCode", smsCode)
            put("password", password)
            put("confirmPassword", confirmPassword)
            put("productId", PRODUCT_ID)
            if (!code.isNullOrBlank()) put("code", code)
            if (!uuid.isNullOrBlank()) put("uuid", uuid)
        }
        val request = Request.Builder()
            .url("${origin()}/api/v1/auth/register-company")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val message = runCatching {
                    json.parseToJsonElement(body).jsonObject["msg"]?.jsonPrimitive?.content
                }.getOrNull()
                val obj = envelope(response.code, body).jsonObject
                RegisterResult(
                    tenantId = obj["tenantId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    activationRequired = obj["activationRequired"]?.jsonPrimitive?.content != "false",
                    mailSent = obj["mailSent"]?.jsonPrimitive?.content != "false",
                    message = message?.takeIf { it.isNotBlank() },
                )
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * 重新发送邮箱验证邮件（`POST /api/v1/auth/activation/resend`）。
     * 服务端按邮箱重新签发令牌（旧链接作废）并限流每分钟 5 次；
     * 邮箱不存在时静默成功（防账号枚举）。
     */
    suspend fun resendActivation(email: String): Unit = withContext(Dispatchers.IO) {
        val payload = buildJsonObject { put("email", email) }
        val request = Request.Builder()
            .url("${origin()}/api/v1/auth/activation/resend")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                envelope(response.code, response.body?.string().orEmpty())
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * 绑定使用卡密（商业化方案 §5.3：卡密=入账凭证+LiteLLM 虚拟 key 凭证）。
     * 单输入框只收卡密；绑定即归属当前账号（其他账号不可再绑），多卡积分累加、
     * 有效期取最晚；服务端幂等（同一账号重复绑定返回现状）。
     */
    suspend fun enableCard(accessToken: String, cardKey: String): CardInfo =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("cardKey", cardKey)
            }
            val request = Request.Builder()
                .url("${origin()}/api/v1/point-card/enable")
                .header("Authorization", "Bearer $accessToken")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val data = envelope(response.code, response.body?.string().orEmpty())
                    cardInfoOf(data.jsonObject)
                }
            } catch (e: AccountException) {
                throw e
            } catch (e: Exception) {
                throw AccountException(REASON_NETWORK, cause = e)
            }
        }

    /**
     * 注册赠送卡密钥（`POST /api/v1/point-card/gateway/ensure-key`，登录态）。
     *
     * 新用户注册奖励开箱即用：服务端只下发当前账号的赠送卡（cardNo=SB{userId}）密钥，
     * 幂等并顺带确保 LiteLLM 虚拟 key 已生成；无赠送卡/已过期/已停用时抛
     * [AccountException]，调用方静默降级（不阻断登录，用户仍可手工绑卡）。
     */
    suspend fun ensureSignupCardKey(accessToken: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/point-card/gateway/ensure-key")
            .header("Authorization", "Bearer $accessToken")
            .post("{}".toRequestBody(JSON_MEDIA))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                data.jsonObject["cardKey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: throw AccountException(REASON_BAD_RESPONSE)
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /** 我的已绑定卡密列表（服务端实时余额/到期，进页面与刷新时拉取）。 */    suspend fun fetchMyCards(accessToken: String): List<MyCard> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/point-card/my-cards")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                data.jsonArray.map { element ->
                    val obj = element.jsonObject
                    MyCard(
                        cardNo = obj["cardNo"]?.jsonPrimitive?.content.orEmpty(),
                        facePoints = obj["facePoints"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                        balanceMilli = obj["balanceMilli"]?.jsonPrimitive?.content.orEmpty(),
                        expireAt = obj.str("expireAt"),
                        activatedAt = obj.str("activatedAt"),
                        boundAt = obj.str("boundAt"),
                        status = obj["status"]?.jsonPrimitive?.content.orEmpty(),
                    )
                }
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /**
     * App 端 LLM 网关配置（`GET /api/v1/point-card/gateway/config`，登录态）。
     * 服务端只回模型清单与网关相对路径，不含上游地址/密钥。
     */
    suspend fun fetchGatewayConfig(accessToken: String): GatewayConfig = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/point-card/gateway/config")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                val obj = data.jsonObject
                GatewayConfig(
                    baseUrl = obj.str("baseUrl") ?: "/llm/v1",
                    defaultModel = obj.str("defaultModel") ?: "deepseek-flash",
                    models = obj["models"]?.jsonArray?.map { element ->
                        val item = element.jsonObject
                        GatewayModel(
                            key = item.str("key").orEmpty(),
                            displayName = item.str("displayName") ?: item.str("key").orEmpty(),
                            coefficientMilli = item["coefficientMilli"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1000,
                            coefficientLabel = item.str("coefficientLabel")
                                ?: formatCoefficient(item["coefficientMilli"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1000),
                            supportsReasoning = item["supportsReasoning"]?.jsonPrimitive?.content == "true",
                            modes = item["modes"]?.jsonArray?.mapNotNull { modeElement ->
                                val mode = modeElement.jsonObject
                                val modeKey = mode.str("key") ?: return@mapNotNull null
                                GatewayMode(
                                    key = modeKey,
                                    label = mode.str("label") ?: modeKey,
                                    maxTokens = mode["maxTokens"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4096,
                                )
                            }.orEmpty(),
                        )
                    }.orEmpty(),
                )
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /** 查询积分钱包（毫积分字符串 + 过期时刻）。 */
    suspend fun fetchWallet(accessToken: String): Wallet = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${origin()}/api/v1/point-card/wallet")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val data = envelope(response.code, response.body?.string().orEmpty())
                walletOf(data.jsonObject)
            }
        } catch (e: AccountException) {
            throw e
        } catch (e: Exception) {
            throw AccountException(REASON_NETWORK, cause = e)
        }
    }

    /** 服务端未回 coefficientLabel 时的本地兜底格式（1000 → 1.0x）。 */
    private fun formatCoefficient(coefficientMilli: Int): String {
        val value = coefficientMilli / 1000.0
        return if (value % 1.0 == 0.0) String.format("%.1fx", value) else String.format("%.2fx", value)
    }

    private fun walletOf(obj: kotlinx.serialization.json.JsonObject): Wallet {
        val milli = obj["pointsBalanceMilli"]?.jsonPrimitive?.content
            ?: throw AccountException(REASON_BAD_RESPONSE)
        return Wallet(
            pointsBalanceMilli = milli,
            pointsExpireAt = obj.str("pointsExpireAt"),
        )
    }

    private fun cardInfoOf(obj: kotlinx.serialization.json.JsonObject): CardInfo = CardInfo(
        cardNo = obj["cardNo"]?.jsonPrimitive?.content.orEmpty(),
        wallet = walletOf(obj),
        activatedAt = obj.str("activatedAt"),
        cardBalanceMilli = obj["cardBalanceMilli"]?.jsonPrimitive?.content.orEmpty(),
        cardExpireAt = obj.str("cardExpireAt"),
    )

    /**
     * 取可空字符串字段：JSON null / 空串一律归一为 null
     * （JsonNull.content 会返回字面量 "null"，直接取会把「永不过期」显示成 null）。
     */
    private fun kotlinx.serialization.json.JsonObject.str(key: String): String? =
        (get(key) as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.content
            ?.takeIf { it.isNotBlank() }

    /** 校验 HTTP 状态与 Result 信封，返回 data 字段（调用方再按需取值）。 */
    private fun envelope(httpCode: Int, body: String) = try {
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull()
        // 401 = 会话失效（token 过期/被拒），单独归类，由展示层静默登出而非红字报错。
        if (httpCode == 401 || code == 401) {
            throw AccountException(
                REASON_UNAUTHORIZED,
                serverMsg = root["msg"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                code = code,
            )
        }
        if (httpCode !in 200..299 || code != 200) {
            // 业务码与 data 一并带出：7170 需要 kickDevice/confirmTicket 才能弹确认框。
            throw AccountException(
                REASON_SERVER,
                serverMsg = root["msg"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                code = code,
                data = root["data"] as? JsonObject,
            )
        }
        root["data"] ?: throw AccountException(REASON_BAD_RESPONSE)
    } catch (e: AccountException) {
        throw e
    } catch (e: Exception) {
        throw AccountException(REASON_BAD_RESPONSE, cause = e)
    }

    companion object {
        /**
         * 服务端站点根地址（登录/注册/Web 入口同一域名）。
         * 由 server-config.properties 经构建注入（debug=测试服务器，release=生产服务器，
         * server.env 可显式指定环境），用户不可见、无运行时入口。
         */
        val SERVER_ORIGIN: String = BuildConfig.SERVER_ORIGIN

        /**
         * 测试免登录开关（自动化测试专用）：服务器根地址非 https（测试环境明文联调）
         * 时才允许 `am start --es debugToken` 注入会话；生产 https 构建恒为 false，
         * 不留任何绕过登录门的入口。
         */
        val TEST_LOGIN_ENABLED: Boolean = !SERVER_ORIGIN.startsWith("https://")

        /** 好参谋 App 在服务端的客户端标识（登录审计/限流按客户端区分）。 */
        const val CLIENT_ID = "haocanmou"

        /** 注册产品标识：好参谋（服务端据此只绑产品角色并跳过激活邮件）。 */
        const val PRODUCT_ID = "haocanmou"

        const val GRANT_TYPE = "password"

        /** 短信验证码场景：注册（免登录，需图形验证码兜底防刷）。 */
        private const val SMS_SCENE_REGISTER = "register"

        /** 错误原因常量（展示层映射 strings.xml 文案）。 */
        const val REASON_NETWORK = "REASON_NETWORK"
        const val REASON_SERVER = "REASON_SERVER"
        const val REASON_UNAUTHORIZED = "REASON_UNAUTHORIZED"
        const val REASON_BAD_RESPONSE = "REASON_BAD_RESPONSE"

        /** 设备授权：无可用额度（免费位已占用且无付费额度），登录失败。 */
        const val CODE_DEVICE_QUOTA_EXHAUSTED = 7169

        /** 设备授权：池已满但可踢最早授权设备，需用户二次确认（带 confirmTicket 重试）。 */
        const val CODE_DEVICE_QUOTA_CONFIRM = 7170

        /** 设备授权：占位并发冲突，稍后重试即可。 */
        const val CODE_DEVICE_QUOTA_BUSY = 7171

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
