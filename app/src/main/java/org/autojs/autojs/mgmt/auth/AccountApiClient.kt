package org.autojs.autojs.mgmt.auth

import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.autojs.autojs.mgmt.client.MgmtApiHttp
import org.autojs.autojs.mgmt.client.MgmtApiHttp.apiV1
import org.autojs.autojs.mgmt.client.MgmtApiHttp.callOnMain
import org.autojs.autojs.mgmt.client.MgmtApiHttp.client
import org.autojs.autojs.mgmt.client.MgmtApiHttp.executor
import org.autojs.autojs.mgmt.client.MgmtApiHttp.parseEnvelope
import org.autojs.autojs.mgmt.core.DeviceFingerprint
import org.json.JSONObject

/**
 * 基座账号体系 HTTP 客户端 (方案 §7.1, 零新增认证通道):
 *
 * - GET  /auth/code   获取图形验证码 (数学表达式, SVG data URI; 开关关闭时不展示);
 * - POST /auth/login  租户账号密码登录, 返回 access_token / refresh_token;
 * - POST /auth/logout 令牌加入黑名单 (最佳努力, 失败不影响本地清理)。
 *
 * 设备端以 clientId=autojs6 标识（产品角色门禁：autojs6 或 qunkong 任一即可登录）;
 * 不加 isEncrypt 头, 服务端明文 JSON 校验
 * (与 AGENTS.md §13.1 浏览器冒烟同一通道)。
 *
 * 设备授权（额度 = 产品套餐 `seats + bonusSeats`，按产品独立；旧积分折算已废止）：
 * - 登录必须带稳定 deviceId（与市场核销同一 DeviceFingerprint，换机才占新席位）；
 * - 7169 = 无可用额度（登录失败），7170 = 池满可踢（需确认框 + confirmTicket 重试），
 *   7171 = 占位并发冲突（稍后重试）。
 */
internal object AccountApiClient {

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    data class Captcha(val enabled: Boolean, val uuid: String, val img: String)

    data class LoginTokens(
        val accessToken: String,
        val refreshToken: String,
        /** access_token 有效期秒数 (服务端缺省按 3600；设备额度到期会截断此值)。 */
        val expiresInSeconds: Long,
        /** 本次登录占用的席位类型：FREE / PAID / LEGACY（旧服务端为 null）。 */
        val seatType: String? = null,
        /** 席位到期时刻（ISO-8601；免费位为 null）。 */
        val seatExpiresAt: String? = null,
        /** 7170 确认后真正被下线的最早授权设备名（提示用）。 */
        val kickedDeviceName: String? = null,
    )

    /** 7170 待下线设备（服务端 data.kickDevice + 单次 confirmTicket）。 */
    data class DeviceKick(
        val sessionId: Long,
        val deviceName: String,
        val productKey: String,
        val loginAt: String?,
        val confirmTicket: String?,
    )

    /** 服务端业务码异常：保留 code 与 data，UI 据此区分 7169/7170/7171。 */
    class ApiException(
        val code: Int,
        message: String,
        val data: JSONObject?,
    ) : Exception(message)

    fun deviceId(): String = "autojs6-${DeviceFingerprint.get()}"

    private fun deviceName(): String =
        listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { !it.isNullOrBlank() }
            .joinToString(" ")
            .take(64)

    /** 7170 → 待下线设备；其它错误返回 null（按普通登录失败处理）。 */
    fun deviceKick(error: Throwable): DeviceKick? {
        val api = error as? ApiException ?: return null
        if (api.code != CODE_DEVICE_QUOTA_CONFIRM) return null
        val data = api.data ?: return null
        val kick = data.optJSONObject("kickDevice") ?: return null
        return DeviceKick(
            sessionId = kick.optLong("sessionId", 0L),
            deviceName = kick.optString("deviceName"),
            productKey = kick.optString("productKey"),
            loginAt = kick.optString("loginAt").takeIf { it.isNotEmpty() },
            confirmTicket = data.optString("confirmTicket").takeIf { it.isNotEmpty() },
        )
    }

    fun fetchCaptcha(callback: (Result<Captcha>) -> Unit) {
        executor.execute {
            val result = runCatching {
                val request = Request.Builder().url(apiV1("/auth/code")).get().build()
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string()
                    val envelope = parseEnvelope(body)
                    require(envelope?.code == 200) { envelope?.msg ?: "验证码获取失败 (HTTP ${response.code})" }
                    val data = envelope.data ?: error("验证码响应为空")
                    Captcha(
                        enabled = data.optBoolean("captchaEnabled", false),
                        uuid = data.optString("uuid"),
                        img = data.optString("img"),
                    )
                }
            }
            callOnMain(callback, result)
        }
    }

    fun login(
        username: String,
        password: String,
        code: String,
        uuid: String,
        confirmKick: Boolean = false,
        confirmTicket: String? = null,
        callback: (Result<LoginTokens>) -> Unit,
    ) {
        executor.execute {
            val result = runCatching {
                val payload = JSONObject()
                    .put("username", username)
                    .put("password", password)
                    .put("code", code)
                    .put("uuid", uuid)
                    .put("clientId", "autojs6")
                    // 设备授权（方案 §6.3/§10.1）：productKey 只做一致性校验，
                    // deviceId 缺省会被服务端拒登（不得把「无 deviceId」当免额度通道）。
                    .put("productKey", "autojs6")
                    .put("deviceId", deviceId())
                    .put("deviceName", deviceName())
                if (confirmKick) {
                    payload.put("confirmKick", true)
                    if (!confirmTicket.isNullOrBlank()) payload.put("confirmTicket", confirmTicket)
                }
                val request = Request.Builder()
                    .url(apiV1("/auth/login"))
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(request).execute().use { response ->
                    val envelope = parseEnvelope(response.body?.string())
                    require(envelope != null) { "登录响应解析失败 (HTTP ${response.code})" }
                    if (envelope.code != 200) {
                        // 业务码与 data 一并带出：7170 需要 kickDevice/confirmTicket
                        throw ApiException(
                            envelope.code,
                            envelope.msg ?: "登录失败 (${envelope.code})",
                            envelope.data,
                        )
                    }
                    val data = envelope.data ?: error("登录响应为空")
                    val token = data.optString("access_token").takeIf { it.isNotEmpty() }
                        ?: error("登录响应缺少令牌")
                    LoginTokens(
                        accessToken = token,
                        refreshToken = data.optString("refresh_token").ifEmpty { token },
                        expiresInSeconds = data.optLong("expire_in", 3600L),
                        seatType = data.optJSONObject("deviceQuota")?.optString("seatType")
                            ?.takeIf { it.isNotEmpty() },
                        seatExpiresAt = data.optJSONObject("deviceQuota")?.optString("expiresAt")
                            ?.takeIf { it.isNotEmpty() },
                        kickedDeviceName = data.optJSONObject("kickedDevice")?.optString("deviceName")
                            ?.takeIf { it.isNotEmpty() },
                    )
                }
            }
            callOnMain(callback, result)
        }
    }

    /**
     * 设备会话心跳 (`POST /auth/client-session/check`, 方案 §8.2)。
     *
     * 服务端校验会话行 + deviceId 并刷新 lastSeenAt；被踢/额度回收返回 401。
     * 调用方对 ApiException(401)/网络错误分别处理（离线忽略、失效登出）。
     */
    fun checkClientSession(accessToken: String, callback: (Result<Unit>) -> Unit) {
        executor.execute {
            val result = runCatching {
                val payload = JSONObject().put("deviceId", deviceId()).toString()
                val request = Request.Builder()
                    .url(apiV1("/auth/client-session/check"))
                    .header("Authorization", "Bearer $accessToken")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(request).execute().use { response ->
                    val envelope = parseEnvelope(response.body?.string())
                    if (response.code == 401 || envelope?.code == 401) {
                        throw ApiException(401, envelope?.msg ?: "登录已失效", envelope?.data)
                    }
                    if (envelope == null || envelope.code != 200) {
                        throw ApiException(
                            envelope?.code ?: -1,
                            envelope?.msg ?: "心跳失败 (HTTP ${response.code})",
                            envelope?.data,
                        )
                    }
                    Unit
                }
            }
            callOnMain(callback, result)
        }
    }

    /**
     * 产品套餐购买链接 (`GET /commerce/product-plans/pay-url`)。
     *
     * 商品 ID 由服务端 `product_plan.pay_product_id` 定义，客户端不得写死 80fafa 商品；
     * 未配置商品 ID 时服务端返回 7187，这里按 [ApiException] 抛给 UI 提示联系运营。
     */
    fun requestPlanPayUrl(
        accessToken: String,
        productKey: String,
        callback: (Result<String>) -> Unit,
    ) {
        executor.execute {
            val result = runCatching {
                val query = java.net.URLEncoder.encode(productKey, "UTF-8")
                val request = Request.Builder()
                    .url(apiV1("/commerce/product-plans/pay-url?productKey=$query"))
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    val envelope = parseEnvelope(response.body?.string())
                    require(envelope != null) { "购买链接响应解析失败 (HTTP ${response.code})" }
                    if (envelope.code != 200) {
                        throw ApiException(
                            envelope.code,
                            envelope.msg ?: "购买链接获取失败 (${envelope.code})",
                            envelope.data,
                        )
                    }
                    val data = envelope.data ?: error("购买链接响应为空")
                    data.optString("payUrl").takeIf { it.isNotEmpty() } ?: error("购买链接响应缺少 payUrl")
                }
            }
            callOnMain(callback, result)
        }
    }

    /**
     * 申请 Web 单点登录一次性 ticket (`POST /auth/web-ticket`, 60 秒、一次性)。
     *
     * 用于在系统浏览器打开平台站内页（套餐/订阅页等），免去二次登录；
     * `target` 必须是 `/admin/` 开头的站内路径，由服务端强校验。
     */
    fun requestWebTicket(
        accessToken: String,
        target: String,
        callback: (Result<String>) -> Unit,
    ) {
        executor.execute {
            val result = runCatching {
                val payload = JSONObject()
                    .put("target", target)
                    .put("clientId", "autojs6")
                val request = Request.Builder()
                    .url(apiV1("/auth/web-ticket"))
                    .header("Authorization", "Bearer $accessToken")
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                client.newCall(request).execute().use { response ->
                    val envelope = parseEnvelope(response.body?.string())
                    require(envelope != null) { "SSO 响应解析失败 (HTTP ${response.code})" }
                    if (envelope.code != 200) {
                        throw ApiException(
                            envelope.code,
                            envelope.msg ?: "SSO 申请失败 (${envelope.code})",
                            envelope.data,
                        )
                    }
                    val data = envelope.data ?: error("SSO 响应为空")
                    data.optString("ticket").takeIf { it.isNotEmpty() } ?: error("SSO 响应缺少 ticket")
                }
            }
            callOnMain(callback, result)
        }
    }

    /**
     * 积分钱包 (`GET /point-card/wallet`, 登录态)。
     *
     * 与好参谋共用同一服务端契约：`pointsBalanceMilli` 为毫积分字符串
     * (BigInt 序列化，1000 毫积分 = 1 积分)，展示层除以 1000。
     */
    data class Wallet(val pointsBalanceMilli: String, val pointsExpireAt: String?)

    /** 查询积分余额；401 等业务错误保留 [ApiException] 供调用方区分。 */
    fun fetchWallet(accessToken: String, callback: (Result<Wallet>) -> Unit) {
        executor.execute {
            val result = runCatching {
                val request = Request.Builder()
                    .url(apiV1("/point-card/wallet"))
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    val envelope = parseEnvelope(response.body?.string())
                    require(envelope != null) { "积分查询响应解析失败 (HTTP ${response.code})" }
                    if (envelope.code != 200) {
                        throw ApiException(
                            envelope.code,
                            envelope.msg ?: "积分查询失败 (${envelope.code})",
                            envelope.data,
                        )
                    }
                    val data = envelope.data ?: error("积分查询响应为空")
                    Wallet(
                        pointsBalanceMilli = data.optString("pointsBalanceMilli"),
                        pointsExpireAt = data.optString("pointsExpireAt").takeIf { it.isNotEmpty() },
                    )
                }
            }
            callOnMain(callback, result)
        }
    }

    /** 退出登录: 最佳努力。任何网络错误都回调成功 (本地凭证随后照常清除)。 */
    fun logout(accessToken: String, callback: () -> Unit) {
        executor.execute {
            runCatching {
                val request = Request.Builder()
                    .url(apiV1("/auth/logout"))
                    .header("Authorization", "Bearer $accessToken")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                client.newCall(request).execute().close()
            }
            org.autojs.autojs.mgmt.client.MgmtApiHttp.mainHandler.post { runCatching { callback() } }
        }
    }

    /** 设备授权：无可用额度（免费位已占用且无付费额度）。 */
    const val CODE_DEVICE_QUOTA_EXHAUSTED = 7169

    /** 设备授权：池满可踢，需用户确认后带 confirmTicket 重试。 */
    const val CODE_DEVICE_QUOTA_CONFIRM = 7170

    /** 设备授权：占位并发冲突，稍后重试即可。 */
    const val CODE_DEVICE_QUOTA_BUSY = 7171
}
