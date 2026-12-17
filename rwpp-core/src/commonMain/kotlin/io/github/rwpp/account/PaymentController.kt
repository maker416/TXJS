/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.account

import io.github.rwpp.appKoin
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.resolveAccountApiUrl
import io.github.rwpp.config.resolveAccountAppKey
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.net.Net
import io.github.rwpp.net.payment.*
import io.github.rwpp.net.shop.ShopItem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

data class ShopCheckout(val platform: String, val slot: String, val itemId: String)

data class PaymentUiState(
    val visible: Boolean = false,
    val openedFromShop: Boolean = false,
    val portalAppId: String? = null,
    val instance: Long = 0,
    val paymentId: String = "",
    val order: ClientPayment? = null,
    val security: PaymentPasswordStatus? = null,
    val busy: Boolean = false,
    val editor: String? = null,
    val error: String = "",
    val notice: String = "",
    val resendAt: Long = 0,
    val shopCheckout: ShopCheckout? = null,
) {
    internal val expectedAppId: String? get() = if (shopCheckout != null) "rwjs-official-shop" else portalAppId
}

/** No PIN, code, JWT or ticket is kept in UI state, preferences or logs. */
object PaymentController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val epoch = AtomicLong()
    @Volatile private var requestJob: Job? = null
    private val mutable = MutableStateFlow(PaymentUiState())
    val state: StateFlow<PaymentUiState> = mutable
    // Only a non-secret order/account reference survives the email-bind re-login, never credentials.
    private data class PendingLogin(
        val paymentId: String, val accountId: String, val fromShop: Boolean,
        val portalAppId: String?, val shopCheckout: ShopCheckout?,
    )
    @Volatile private var resumeAfterLogin: PendingLogin? = null
    private var portalOpening = false

    private data class Identity(
        val session: AccountSessionSnapshot,
        val accountId: String,
        val uasUrl: String,
        val platformUrl: String,
        val appKey: String,
    )

    private fun identity(): Identity {
        val snapshot = AccountSession.sessionSnapshotOrNull() ?: throw PaymentApiException("payment_login_required")
        val account = AccountSession.user?.accountId?.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) }
            ?: throw PaymentApiException("payment_login_required")
        val prefs = appKoin.get<AccountPreferences>()
        return Identity(snapshot, account, resolveAccountApiUrl(prefs.apiUrl), resolveOpenPlatformUrl(), resolveAccountAppKey(prefs.appKey))
    }

    private fun current(expected: Identity, generation: Long): Boolean = epoch.get() == generation &&
        AccountSession.isCurrentSession(expected.session) && runCatching {
            val now = identity()
            expected.accountId == now.accountId && expected.uasUrl == now.uasUrl &&
                expected.platformUrl == now.platformUrl && expected.appKey == now.appKey
        }.getOrDefault(false)

    private fun clients(i: Identity): Pair<PaymentSecurityClient, PaymentClient> {
        val http = AccountSession.httpOverride ?: appKoin.get<Net>().client
        return PaymentSecurityClient(i.uasUrl, i.appKey, http) to PaymentClient(i.platformUrl, i.appKey, http)
    }

    fun open(paymentId: String = "", passwordOnly: Boolean = false, fromShop: Boolean = false) {
        openDialog(paymentId, passwordOnly, fromShop, null)
    }

    internal fun openShop(paymentId: String, platform: String, item: ShopItem) {
        openDialog(paymentId, false, true, null, ShopCheckout(platform, item.slot, item.id))
    }

    private fun openDialog(
        paymentId: String, passwordOnly: Boolean, fromShop: Boolean, portalAppId: String?,
        shopCheckout: ShopCheckout? = null,
    ) {
        resumeAfterLogin = null
        onAccountInvalidated()
        mutable.value = PaymentUiState(visible = true, instance = epoch.get(), paymentId = paymentId,
            openedFromShop = fromShop, portalAppId = portalAppId, shopCheckout = shopCheckout)
        if (paymentId.isNotBlank()) load(paymentId) else if (passwordOnly) editPassword()
    }

    internal suspend fun openFromPortal(paymentId: String, appId: String, verifyPortal: suspend () -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            if (!PaymentRules.validId(paymentId)) throw PaymentApiException("invalid_payment_id")
            if (portalOpening || mutable.value.visible) throw PaymentApiException("payment_busy")
            val caller = identity()
            val generation = epoch.get()
            portalOpening = true
            try {
                val (security, platform) = clients(caller)
                val order = requireExpectedApp(platform.order(caller.session.token, paymentId, caller.accountId), appId)
                if (!current(caller, generation)) throw PaymentApiException("payment_portal_unavailable")
                val status = security.status(caller.session.token)
                verifyPortal()
                if (!current(caller, generation)) throw PaymentApiException("payment_portal_unavailable")
                resumeAfterLogin = null
                val instance = epoch.incrementAndGet()
                mutable.value = PaymentUiState(visible = true, instance = instance, paymentId = paymentId,
                    order = order, security = status, portalAppId = appId)
                requestJob = scope.launch {
                    try {
                        pollIfProcessing(caller, platform, instance)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (current(caller, instance)) mutable.value = mutable.value.copy(error = errorKey(error))
                    }
                }
            } finally {
                portalOpening = false
            }
        }

    fun close() {
        resumeAfterLogin = null
        onAccountInvalidated()
    }

    fun prepareEmailBinding() {
        val state = mutable.value
        resumeAfterLogin = state.order?.let {
            PendingLogin(it.id, it.payerAccountId, state.openedFromShop, state.portalAppId, state.shopCheckout)
        }
        onAccountInvalidated()
    }

    fun resumeForCurrentAccount() {
        val pending = resumeAfterLogin ?: return
        val account = AccountSession.user?.accountId ?: return
        resumeAfterLogin = null
        if (pending.accountId == account && AccountSession.loggedIn) {
            if (pending.shopCheckout != null && pending.shopCheckout.platform != resolveOpenPlatformUrl()) return
            openDialog(pending.paymentId, false, pending.fromShop, pending.portalAppId, pending.shopCheckout)
        }
    }

    fun onAccountInvalidated() {
        epoch.incrementAndGet()
        requestJob?.cancel()
        requestJob = null
        mutable.value = PaymentUiState(instance = epoch.get())
    }

    private fun errorKey(error: Throwable): String = when (error) {
        is PaymentApiException -> when {
            error.httpStatus == 401 -> "payment_login_required"
            error.httpStatus == 404 -> "payment_not_found"
            error.httpStatus == 429 && !error.code.contains("locked") -> "payment_rate_limited"
            else -> error.code
        }
        is IOException -> "payment_network"
        else -> "payment_unavailable"
    }

    private fun action(
        failureKey: String? = null,
        block: suspend (Identity, PaymentSecurityClient, PaymentClient, Long) -> Unit,
    ) {
        if (mutable.value.busy) return
        val generation = epoch.incrementAndGet()
        requestJob?.cancel()
        requestJob = scope.launch {
            var caller: Identity? = null
            try {
                caller = identity()
                val checkout = mutable.value.shopCheckout
                if (checkout != null && checkout.platform != caller.platformUrl) {
                    throw PaymentApiException("payment_not_found", 404)
                }
                val (security, platform) = clients(caller)
                mutable.value = mutable.value.copy(busy = true, error = "", notice = "")
                block(caller, security, platform, generation)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (epoch.get() == generation && (caller == null || current(caller, generation))) {
                    mutable.value = mutable.value.copy(error = failureKey ?: errorKey(error))
                }
            } finally {
                if (epoch.get() == generation && (caller == null || current(caller, generation))) {
                    mutable.value = mutable.value.copy(busy = false)
                }
            }
        }
    }

    fun load(paymentId: String) {
        val state = mutable.value
        if (!PaymentRules.validId(paymentId) ||
            ((state.portalAppId != null || state.shopCheckout != null) && state.paymentId != paymentId)) {
            mutable.value = mutable.value.copy(error = "payment_invalid_id")
            return
        }
        mutable.value = mutable.value.copy(paymentId = paymentId, order = null, editor = null)
        action { i, security, platform, generation ->
            val order = requireExpectedApp(platform.order(i.session.token, paymentId, i.accountId), state.expectedAppId)
            val status = if (order.terminal) null else security.status(i.session.token)
            if (!current(i, generation)) return@action
            mutable.value = mutable.value.copy(order = order, security = status)
            pollIfProcessing(i, platform, generation)
        }
    }

    fun refresh() {
        val state = mutable.value
        val id = state.paymentId
        if (!PaymentRules.validId(id)) return
        action { i, security, platform, generation ->
            val order = requireExpectedApp(platform.order(i.session.token, id, i.accountId), state.expectedAppId)
            val status = if (order.terminal) null else security.status(i.session.token)
            if (!current(i, generation)) return@action
            mutable.value = mutable.value.copy(order = order, security = status)
            pollIfProcessing(i, platform, generation)
        }
    }

    internal fun equipPurchase() {
        val state = mutable.value
        val checkout = state.shopCheckout ?: return
        val order = state.order ?: return
        if (order.status != "succeeded" || order.id != state.paymentId || order.appId != state.expectedAppId) return
        action(failureKey = "shop_equip_failed") { i, _, _, generation ->
            if (i.accountId != order.payerAccountId || !current(i, generation)) return@action
            OfficialShopSession.equip(checkout.platform, checkout.slot, checkout.itemId)
        }
    }

    fun editPassword() = action { i, security, _, generation ->
        val status = security.status(i.session.token)
        if (current(i, generation)) mutable.value = mutable.value.copy(security = status,
            editor = if (status.hasPassword) "reset" else "setup")
    }

    fun cancelEditor() {
        if (!mutable.value.busy) mutable.value = mutable.value.copy(editor = null, error = "", notice = "")
    }

    fun sendCode() {
        if (mutable.value.resendAt > System.currentTimeMillis() / 1000) return
        action { i, security, _, generation ->
            security.sendCode(i.session.token, mutable.value.editor == "reset")
            if (current(i, generation)) mutable.value = mutable.value.copy(notice = "payment_code_sent",
                resendAt = System.currentTimeMillis() / 1000 + 60)
        }
    }

    fun savePassword(code: String, password: String) {
        if (!PaymentRules.validPin(code) || !PaymentRules.validPin(password)) return
        val reset = mutable.value.editor == "reset"
        action { i, security, _, generation ->
            security.setPassword(i.session.token, code, password, reset)
            val status = security.status(i.session.token)
            if (current(i, generation)) mutable.value = mutable.value.copy(security = status,
                editor = null, notice = "payment_password_saved", resendAt = 0)
        }
    }

    fun confirm(password: String) {
        val state = mutable.value
        val order = state.order ?: return
        if (order.status != "pending" || !PaymentRules.validPin(password) || state.security?.hasPassword != true) return
        action { i, security, platform, generation ->
            val authorization = security.authorize(i.session.token, order.id, password)
            if (!current(i, generation)) return@action
            mutable.value = mutable.value.copy(order = order.copy(status = "processing"))
            try {
                val result = requireExpectedApp(platform.confirm(i.session.token, order.id, i.accountId, authorization.ticket), state.expectedAppId)
                if (current(i, generation)) mutable.value = mutable.value.copy(order = result)
            } catch (error: IOException) {
                // 结果不确定时保留 processing，由订单状态统一显示提示，仅轮询原订单。
                if (!error.retryOrderRead()) throw error
            }
            pollIfProcessing(i, platform, generation)
        }
    }

    private fun IOException.retryOrderRead(): Boolean {
        val status = (this as? PaymentApiException)?.httpStatus ?: return true
        return status == 408 || status in 500..599
    }

    private suspend fun pollIfProcessing(i: Identity, platform: PaymentClient, generation: Long) {
        // Leave controls usable while polling; close/account invalidation cancels this job and the HTTP call.
        if (current(i, generation)) mutable.value = mutable.value.copy(busy = false)
        val attempts = 30
        repeat(attempts) { attempt ->
            if (!current(i, generation) || mutable.value.order?.status !in setOf("preparing", "processing", "closing")) return
            delay(2000)
            if (!current(i, generation)) return
            val state = mutable.value
            val result = try {
                requireExpectedApp(platform.order(i.session.token, state.paymentId, i.accountId), state.expectedAppId)
            } catch (error: IOException) {
                if (!error.retryOrderRead() || attempt == attempts - 1) throw error
                return@repeat
            }
            if (!current(i, generation)) return
            mutable.value = mutable.value.copy(order = result, notice = "", error = "")
        }
    }

    private fun requireExpectedApp(order: ClientPayment, appId: String?): ClientPayment {
        if (appId != null && order.appId != appId) throw PaymentApiException("payment_not_found", 404)
        return order
    }
}
