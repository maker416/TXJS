/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.account

import io.github.rwpp.config.Config
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.net.shop.OfficialShopClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OfficialShopVisibilityTest {
    @Test
    fun pollAndResumeRespectForegroundAndRestoreOfflineVisibilityPerPlatform() = runBlocking {
        val previous = System.getProperty("rwjs.openPlatform.url")
        val previousVisibility = OfficialShopVisibility.visible
        val config = MemoryConfig()
        val clock = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(clock)
        val foreground = MutableStateFlow(false)
        var observer: Job? = null
        suspend fun await(advancePoll: Boolean = false, check: () -> Boolean) = withTimeout(5_000) {
            while (true) {
                clock.runCurrent()
                if (check()) break
                if (advancePoll) clock.advanceTimeBy(60_000)
                delay(5)
            }
        }
        suspend fun observe(server: MockWebServer) {
            observer?.let {
                it.cancel()
                await { it.isCompleted }
            }
            val platform = "http://127.0.0.1:${server.port}"
            System.setProperty("rwjs.openPlatform.url", platform)
            val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            observer = launch(dispatcher) {
                OfficialShopVisibility.observe(platform, OfficialShopClient(platform, http), config, foreground)
            }
            await { foreground.subscriptionCount.value == 1 }
        }
        fun visibleResponse(visible: Boolean) = MockResponse().setBody("""{"data":{"client_visible":$visible}}""")
        try {
            MockWebServer().use { first -> MockWebServer().use { second ->
                observe(first)
                assertFalse(OfficialShopVisibility.visible)
                clock.advanceTimeBy(120_000)
                clock.runCurrent()
                assertEquals(0, first.requestCount)

                first.enqueue(visibleResponse(true))
                foreground.value = true
                await { OfficialShopVisibility.visible && config.values.containsValue("true") }
                assertEquals("/api/v1/shop/visibility", first.takeRequest().path)

                foreground.value = false
                clock.runCurrent()
                first.enqueue(visibleResponse(false))
                clock.advanceTimeBy(120_000)
                clock.runCurrent()
                assertTrue(OfficialShopVisibility.visible)
                assertEquals(1, first.requestCount)
                foreground.value = true
                await { !OfficialShopVisibility.visible && config.values.containsValue("false") }
                assertEquals(2, first.requestCount)

                first.enqueue(visibleResponse(true))
                await(advancePoll = true) { OfficialShopVisibility.visible && config.values.containsValue("true") }
                first.enqueue(visibleResponse(false))
                await(advancePoll = true) { !OfficialShopVisibility.visible && config.values.containsValue("false") }

                second.enqueue(visibleResponse(true))
                observe(second)
                await { OfficialShopVisibility.visible && config.values.size == 2 }
                assertEquals(setOf("true", "false"), config.values.values.toSet())
                foreground.value = false
                clock.runCurrent()
                observe(first)
                assertFalse(OfficialShopVisibility.visible)
                first.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                foreground.value = true
                await { first.requestCount == 5 }
                assertFalse(OfficialShopVisibility.visible)
                foreground.value = false
                clock.runCurrent()
                observe(second)
                assertTrue(OfficialShopVisibility.visible)
                assertEquals(1, second.requestCount)
            } }
        } finally {
            observer?.cancel()
            observer?.let { job -> await { job.isCompleted } }
            if (previous == null) System.clearProperty("rwjs.openPlatform.url")
            else System.setProperty("rwjs.openPlatform.url", previous)
            OfficialShopVisibility.record(resolveOpenPlatformUrl(), previousVisibility)
        }
    }

    private class MemoryConfig : ConfigIO {
        val values = ConcurrentHashMap<Pair<String, String>, String>()
        override fun readSingleConfig(group: String, key: String): String? = values[group to key]
        override fun saveSingleConfig(group: String, key: String, value: Any?) {
            values[group to key] = value.toString()
        }
        override fun saveConfig(config: Config) = error("Unexpected config write")
        override fun <T : Config> readConfig(clazz: KClass<T>): T? = error("Unexpected config read")
        override fun <T : Config> deleteConfig(clazz: KClass<T>) = error("Unexpected config deletion")
        override fun <T> getGameConfig(name: String): T = error("Unexpected game config read")
        override fun setGameConfig(name: String, value: Any?) = error("Unexpected game config write")
    }
}
