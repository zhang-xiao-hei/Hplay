package com.hpplay.carlink.auth

import android.util.Log
import com.hpplay.carlink.channel.CarlinkChannel
import com.hpplay.carlink.proto.CarlinkCodec
import com.hpplay.carlink.proto.CarlinkFrame
import com.hpplay.carlink.proto.ChannelCategory
import com.hpplay.carlink.proto.MsgType
import com.ucar.databus.proto.UCarProto
import java.net.Socket
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature

/**
 * CarLink AUTH 握手（车机侧），逐字节对齐蒲公英 I0/f + I0/a。
 *
 * 流程：
 *  1. 手机连入 AUTH 端口 57209，发 AuthRequest（含 authPk / agreementPk / random(Na) / id / model）。
 *  2. 车机：生成 serverRandom(Nb, 32B)；用我方 agreement 私钥 + 手机 agreementPk 做 ECDH 得 shared；
 *     派生会话密钥 session_key = HKDF-SHA256(shared, SHA256(Na‖Nb), "session_key", 16B)
 *     （uibc_session_key 与 session_key 是**同一把**）。
 *  3. 车机回 AuthResponse：version(0x701)、authPk(我方 EC 公钥)、
 *     authPkHmac = HMAC-SHA256(SHA256(Nb‖PIN), authPkBytes)、
 *     agreementPk、agreementPkSig = SHA256withECDSA(authPk ‖ Nb ‖ Na)、random=Nb、result=0。
 *  4. 手机回 AuthConfirm（用 session_key 以 pgy 分帧 GCM 加密的本地 IP），车机解密得手机 IP。
 *
 * PIN 用于 authPkHmac/agreementPkSig，向手机证明"车机知道当前热点密码"，防中间人；
 * AP 模式下最常见的口径就是热点密码（与 ServerInfo.psk 一致）。
 *
 * 但"手机用哪个密钥算 HMAC"在不同 ICCOA 实现里并不统一：有的把**手机自己生成的配对码**
 * 通过 BLE ClientInfo.pinCodeOrAuthentication 写给车机，有的直接用**WiFi PSK**。车机无法预先
 * 得知手机选的是哪一个，所以这里不猜——由 [pinProvider] 逐次给出候选（本类只负责按当次拿到的
 * 候选计算），轮换与"命中即锁定"由上层 [com.hpplay.carlink.conn.CarlinkConnection] 完成。
 */
class CarlinkAuth(
    private val socket: Socket,
    /** 提供本次 AUTH 握手使用的 PIN；返回 null 表示暂不可用。 */
    private val pinProvider: () -> String?,
    private val onHandshakeDone: (AuthResult) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    data class AuthResult(
        val phoneIp: String,
        val sessionKey: ByteArray,
        val uibcSessionKey: ByteArray,
        val phoneId: ByteArray,
        val phoneModel: String,
        val workModes: Int,
    )

    /** 本次握手实际使用的 PIN（上层据此把"命中"的候选锁定下来）。 */
    @Volatile var pinUsed: String? = null
        private set

    private val tag = "CarlinkAuth"
    private var channel: CarlinkChannel? = null
    private lateinit var authKeyPair: KeyPair
    private lateinit var agreementKeyPair: KeyPair
    @Volatile private var sessionKey: ByteArray? = null
    @Volatile private var uibcSessionKey: ByteArray? = null
    @Volatile private var serverRandom: ByteArray = ByteArray(0)
    @Volatile private var pendingId: ByteArray = ByteArray(0)
    @Volatile private var pendingModel: String = ""
    @Volatile private var pendingWorkModes: Int = 0

    fun start() {
        authKeyPair = CarlinkCrypto.generateKeyPair()
        agreementKeyPair = CarlinkCrypto.generateKeyPair()
        val ch = CarlinkChannel("auth", socket, ::onFrame, ::onClosed)
        channel = ch
        ch.start()
        Log.i(tag, "AUTH channel started, waiting for AuthRequest")
    }

    private fun logSession(message: String) {
        runCatching { com.hpplay.SessionLogger.log("carlink", message) }
    }

    private fun onFrame(ch: CarlinkChannel, frame: CarlinkFrame, body: ByteArray) {
        try {
            when (frame.category) {
                ChannelCategory.AUTH -> handleAuthBody(frame, body)
                else -> Log.w(tag, "unexpected category ${frame.category} on AUTH channel")
            }
        } catch (t: Throwable) {
            Log.e(tag, "handle frame failed", t)
            onError(t)
        }
    }

    private fun handleAuthBody(frame: CarlinkFrame, body: ByteArray) {
        // method 号来自 AuthIndex 字段：1=auth_request, 2=auth_response, 3=auth_confirm
        when (frame.method) {
            1 -> handleAuthRequest(frame, body)
            3 -> handleAuthConfirm(frame, body)
            else -> Log.w(tag, "unexpected auth method ${frame.method}")
        }
    }

    private fun handleAuthRequest(frame: CarlinkFrame, body: ByteArray) {
        val req = CarlinkCodec.decodeAuthRequest(body)
        Log.i(
            tag,
            "AuthRequest version=${req.version} model=${req.model} idLen=${req.id.size()} " +
                "authPkLen=${req.authPk.size()} agreementPkLen=${req.agreementPk.size()} " +
                "randomLen=${req.random.size()} userConfirmed=${req.userConfirmed} workModes=${req.workModes}",
        )
        pendingId = req.id.toByteArray()
        pendingModel = req.model
        pendingWorkModes = req.workModes

        logSession(
            "AuthRequest v=${req.version} model=${req.model} id=${req.id.size()}B " +
                "authPk=${req.authPk.size()}B agreementPk=${req.agreementPk.size()}B " +
                "random=${req.random.size()}B userConfirmed=${req.userConfirmed} workModes=${req.workModes}",
        )
        val phoneRandom = req.random.toByteArray()
        serverRandom = randomBytes(32)

        // ECDH：我方 agreement 私钥 + 手机 agreement 公钥。
        val peerAgreementPk = CarlinkCrypto.decodePublicKey(req.agreementPk.toByteArray())
        val shared = CarlinkCrypto.ecdh(agreementKeyPair.private, peerAgreementPk)

        // 会话密钥（pgy：salt=SHA256(Na‖Nb)，info="session_key"，16B；uibc 用同一把）。
        val key = CarlinkCrypto.deriveSessionKey(shared, phoneRandom, serverRandom)
        sessionKey = key
        uibcSessionKey = key
        Log.i(tag, "derived session_key (${key.size}B); uibc uses same key")

        val authPkBytes = CarlinkCrypto.encodePublicKey(authKeyPair.public)
        val agreementPkBytes = CarlinkCrypto.encodePublicKey(agreementKeyPair.public)

        // 本次使用的 PIN 由上层轮换给出（不同 ICCOA 实现的密钥口径并不一致，见类注释）。
        val pinText = pinProvider()?.trim()?.takeIf { it.length >= MIN_PIN_LENGTH }
        pinUsed = pinText
        val pin = pinText?.toByteArray(Charsets.UTF_8)
        val pinOk = pin != null

        // authPkHmac = HMAC-SHA256(SHA256(Nb‖PIN), authPkBytes)
        val authPkHmac: ByteArray = if (pinOk) {
            val hmacKey = CarlinkCrypto.sha256(serverRandom + pin!!)
            CarlinkCrypto.hmacSha256(hmacKey, authPkBytes)
        } else {
            ByteArray(0)
        }

        // agreementPkSig = SHA256withECDSA(authPk ‖ Nb ‖ Na)，用我方 auth 私钥签名。
        val agreementPkSig: ByteArray = if (pinOk) {
            signEcdsa(authKeyPair, authPkBytes + serverRandom + phoneRandom)
        } else {
            ByteArray(0)
        }

        // AuthResponse.workModes 是「车机端**选择**的工作模式」，不是手机端那串候选取并集。
        // 参考 MiAuto 的 onSelectWorkMode：优先普通投屏；我们只会这一种，所以只回它。
        val chosenWorkMode = chooseWorkMode(pendingWorkModes)
        val resp = UCarProto.AuthResponse.newBuilder()
            .setVersion(PROTOCOL_VERSION)
            .setAuthPk(com.google.protobuf.ByteString.copyFrom(authPkBytes))
            .setAuthPkHmac(com.google.protobuf.ByteString.copyFrom(authPkHmac))
            .setAgreementPk(com.google.protobuf.ByteString.copyFrom(agreementPkBytes))
            .setAgreementPkSig(com.google.protobuf.ByteString.copyFrom(agreementPkSig))
            .setRandom(com.google.protobuf.ByteString.copyFrom(serverRandom))
            .setResult(RESULT_OK)
            .setWorkModes(chosenWorkMode)
            .setDayOrNightMode(DAY_MODE)
            .setScreenInfo(screenInfo)
            .build()
        val out = CarlinkCodec.encodeAuthResponse(resp)
        channel?.send(ChannelCategory.AUTH, 2, out, MsgType.RES)
        logSession(
            "AuthResponse sent result=$RESULT_OK pin=${if (pinOk) "yes(len=${pinText?.length})" else "none"} " +
                "hmac=${authPkHmac.size}B sig=${agreementPkSig.size}B",
        )
        Log.i(
            tag,
            "AuthResponse sent (result=$RESULT_OK, pinUsed=$pinOk(len=${pinText?.length ?: 0}), " +
                "authPkHmac=${authPkHmac.size}B, agreementPkSig=${agreementPkSig.size}B)",
        )
    }

    private fun handleAuthConfirm(frame: CarlinkFrame, body: ByteArray) {
        val confirm = CarlinkCodec.decodeAuthConfirm(body)
        val key = sessionKey ?: run {
            onError(IllegalStateException("AuthConfirm before key derivation"))
            return
        }
        val phoneIp = try {
            String(CarlinkCrypto.aesGcmDecrypt(key, confirm.cipher.toByteArray()))
        } catch (t: Throwable) {
            // 解不开 AuthConfirm = 双方算出的 session_key 不一致（口令/派生参数不同）。以前这里
            // 吞掉异常、用 socket 对端 IP 顶替然后照常上报"认证成功"，结果 CONTROL 的每一帧都
            // 解不开，界面却是"已连接"，把真正的失败点彻底藏起来了。
            onError(IllegalStateException("AuthConfirm 解密失败：session_key 不一致（${t.message}）", t))
            return
        }
        Log.i(tag, "AuthConfirm -> phoneIp=$phoneIp")
        logSession("AuthConfirm ok, session_key matches, phoneIp=$phoneIp")
        onHandshakeDone(
            AuthResult(
                phoneIp = phoneIp,
                sessionKey = key,
                uibcSessionKey = uibcSessionKey ?: key,
                phoneId = pendingId,
                phoneModel = pendingModel,
                workModes = pendingWorkModes,
            ),
        )
    }

    /**
     * 从手机声明的候选取一个我们真能做的模式。
     *
     * 手机端 `workModes` 是位集合；车机只能整屏普通投屏，所以：
     *  - 手机声明里含 NORMAL_CAST(0x1) → 回 0x1；
     *  - 手机没声明（0）→ 也回 0x1（协议里这是"默认普通投屏"）；
     *  - 只声明了别的位 → 只保留最低位，绝不做"把整串集合原样回给手机"那种事，
     *    否则手机可能按集合里的「应用窗口」模式去协商，而我们根本没有那个能力。
     */
    private fun chooseWorkMode(phoneModes: Int): Int {
        val normal = com.hpplay.carlink.channel.CarlinkControl.WORK_MODE_NORMAL_CAST
        val chosen = when {
            phoneModes == 0 -> normal
            phoneModes and normal != 0 -> normal
            else -> phoneModes and -phoneModes
        }
        Log.i(
            tag,
            "workMode select: phone=$phoneModes -> $chosen (NORMAL_CAST=$normal)",
        )
        logSession("workMode select: phone=$phoneModes -> chosen=$chosen")
        return chosen
    }

    private fun signEcdsa(kp: KeyPair, data: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(kp.private)
        sig.update(data)
        return sig.sign()
    }

    private fun onClosed(ch: CarlinkChannel, t: Throwable?) {
        if (t != null) Log.w(tag, "AUTH channel closed: ${t.message}")
    }

    fun close() {
        channel?.close()
    }

    private fun randomBytes(n: Int): ByteArray =
        ByteArray(n).also { SecureRandom().nextBytes(it) }

    companion object {
        const val PROTOCOL_VERSION = 1793 // 0x0701，蒲公英 AuthResponse.version
        const val RESULT_OK = 0
        const val DAY_MODE = 1

        /** 低于这个长度的"口令"视为没有口令（宁可降级为空字段，也不拿垃圾值算 HMAC）。 */
        const val MIN_PIN_LENGTH = 4

        // 屏幕信息格式 w_h_dpi_sww_swh（由宿主经 [applyCanvas] 覆盖）
        @Volatile var screenInfo: String = "1280_720_240_1280_720"

        /**
         * 车机把"我打算用的画布"写给 AUTH。
         *
         * 参考 MiAuto：手机拿到 screenInfo 后按这个尺寸协商编码，如果这里写死 1280_720，
         * 车机是 1920x720 时手机就会按 1280x720 编，画面被拉伸；所以画布一变必须同步。
         */
        fun applyCanvas(c: com.hpplay.carlink.channel.CarlinkControl.CarConfig) {
            val dpi = if (c.realDpi > 0) c.realDpi else c.dpi
            screenInfo = "${c.screenWidth}_${c.screenHeight}_${dpi}_${c.videoWidth}_${c.videoHeight}"
        }
    }
}
