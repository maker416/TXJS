/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.awt.ComposeDialog
import com.sun.net.httpserver.HttpServer
import io.github.rwpp.widget.LocalDialogInteractive
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.cef.CefApp
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JDialog
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real CEF proof of cookie persistence and isolation, plus the main-frame bridge contract. */
class GamePortalBrowserNativeTest {
    @Test fun isolatedContextsAndMainFrameBridgePreserveTheNormalBrowser() {
        assumeTrue(System.getenv("RWJS_BROWSER_NATIVE_TEST") == "1")
        assumeFalse(GraphicsEnvironment.isHeadless())
        System.setProperty("compose.layers.type", "WINDOW")
        val layers = Class.forName("io.github.rwpp.desktop.DesktopWindowLayers")
        layers.getMethod("install").invoke(layers.getField("INSTANCE").get(null))
        prepareDesktopKernelForTest()
        val avatar = portalAvatarDataUrl(ByteArrayOutputStream().also {
            check(ImageIO.write(BufferedImage(512, 256, BufferedImage.TYPE_INT_RGB), "jpeg", it))
        }.toByteArray())
        val probes = LinkedBlockingQueue<JsonObject>()
        val externalNavigations = LinkedBlockingQueue<String>()
        val externalNavigation: (String) -> Unit = { externalNavigations.offer(it) }
        val roomPhase = AtomicReference("initial")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun html(exchange: com.sun.net.httpserver.HttpExchange, body: String) {
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }; exchange.close()
        }
        val storageScript = """
            function storageProbe(marker){return new Promise((resolve,reject)=>{
              const request=indexedDB.open('rwGame-isolation',1);
              request.onupgradeneeded=()=>request.result.createObjectStore('values');
              request.onerror=()=>reject(new Error('indexeddb'));
              request.onsuccess=()=>{const db=request.result,tx=db.transaction('values','readwrite'),store=tx.objectStore('values'),read=store.get('marker');
                read.onsuccess=()=>{const before=read.result||null;store.put(marker,'marker');tx.oncomplete=()=>{db.close();resolve(before);};};};
            });}
            async function report(marker,extra){const cookies=document.cookie,local=localStorage.getItem('marker'),indexed=await storageProbe(marker);
              document.cookie='marker='+marker+';path=/;SameSite=Lax;Max-Age=3600';localStorage.setItem('marker',marker);
              await fetch('/probe',{method:'POST',body:JSON.stringify({marker,cookies,local,indexed,...extra})});}
        """.trimIndent()
        server.createContext("/probe") { exchange ->
            probes.offer(Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()) as JsonObject)
            exchange.sendResponseHeaders(204, -1); exchange.close()
        }
        server.createContext("/room-phase") { exchange ->
            val body = roomPhase.get().encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/normal") { exchange ->
            val marker = exchange.requestURI.query?.substringAfter("stage=") ?: "normal"
            val requestCookies = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            html(exchange, """<!doctype html><html><body style="background:#245f87"><script>$storageScript report('$marker',{bridge:typeof window.rwGame,requestCookies:${JsonPrimitive(requestCookies)}});</script></body></html>""")
        }
        server.createContext("/portal") { exchange ->
            val marker = exchange.requestURI.query?.substringAfter("stage=") ?: "portal"
            val requestCookies = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            if (marker == "portal-first") {
                exchange.responseHeaders.add("Set-Cookie", "portalLogin=fixture; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax")
                exchange.responseHeaders.add("Set-Cookie", "portalSession=fixture; Path=/; HttpOnly; SameSite=Lax")
            }
            if (marker == "portal-logout") {
                exchange.responseHeaders.add("Set-Cookie", "portalLogin=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")
                exchange.responseHeaders.add("Set-Cookie", "portalSession=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")
            }
            html(exchange, """<!doctype html><html><body style="background:#245f87"><script>
                $storageScript
                const diagnostic=value=>fetch('/probe',{method:'POST',body:JSON.stringify({marker:'diagnostic',stage:'$marker',...value})});
                window.addEventListener('error',e=>diagnostic({error:e.message}));
                window.addEventListener('unhandledrejection',e=>diagnostic({rejection:String(e.reason)}));
                diagnostic({loaded:true});
                setTimeout(()=>diagnostic({bridge:typeof window.rwGame,query:typeof window.rwGameQuery}),2000);
                async function start(){const player=await rwGame.getPlayer(),servers=await rwGame.getServers();
                  const image=new Image();image.src=(await rwGame.getAvatar()).dataUrl;await image.decode();
                  const auth=await rwGame.authorize({nonce:'a'.repeat(64)});
                  const payment=await rwGame.openPayment({paymentId:'11111111-2222-3333-4444-555555555555'});
                  await report('$marker',{bridge:typeof rwGame,player,avatarWidth:image.naturalWidth,servers,auth,payment,requestCookies:${JsonPrimitive(requestCookies)}});
                  const iframe=document.createElement('iframe');iframe.src='/frame';document.body.appendChild(iframe);
                  const popup=window.open('about:blank','portal-bridge-test');
                  fetch('/probe',{method:'POST',body:JSON.stringify({marker:'popup',bridge:popup?typeof popup.rwGame:'blocked',closed:popup?popup.closed:true})});
                  if(popup)popup.close();
                  location.assign('http://127.0.0.1:9/game-portal-outside');
                  setTimeout(()=>fetch('/probe',{method:'POST',body:JSON.stringify({marker:'origin-retained',origin:location.origin,bridge:typeof window.rwGame})}),300);}
                if(window.rwGame)start();else window.addEventListener('rwGameReady',start,{once:true});
                if ('$marker' === 'portal-first') {
                  const documentId=String(Math.random());
                  let previousPhase='initial';
                  setInterval(async()=>{
                    const phase=await fetch('/room-phase',{cache:'no-store'}).then(r=>r.text());
                    if(phase===previousPhase)return;
                    previousPhase=phase;
                    const bridge=await rwGame.getPlayer().then(()=> 'ready', error=>error.code);
                    await fetch('/probe',{method:'POST',body:JSON.stringify({marker:phase,documentId,bridge})});
                  },250);
                }
                </script></body></html>""")
        }
        server.createContext("/frame") { exchange -> html(exchange, """<!doctype html><script>
            fetch('/probe',{method:'POST',body:JSON.stringify({marker:'frame',bridge:typeof window.rwGame})});
            if(typeof window.rwGameQuery==='function')window.rwGameQuery({request:JSON.stringify({v:1,id:'frame-request',method:'getPlayer',params:{}}),persistent:false,
              onSuccess:()=>fetch('/probe',{method:'POST',body:JSON.stringify({marker:'frame-allowed'})}),
              onFailure:()=>fetch('/probe',{method:'POST',body:JSON.stringify({marker:'frame-denied'})})});
            </script>""") }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val selected = mutableStateOf<EmbeddedBrowserState?>(null)
        val pageVisible = mutableStateOf(true)
        val browserViewport = mutableStateOf<Rectangle?>(null)
        var frame: JDialog? = null
        val evidence = mutableListOf<JsonObject>()
        val unmatched = mutableListOf<JsonObject>()
        val platform = "https://platform.example/${UUID.randomUUID()}"
        fun binding(generation: String, account: Long, game: String) = object : GamePortalBridge {
            override val origin = base
            override val generation = generation
            override val storageKey = gamePortalStorageKey(platform, "https://accounts.example", "rwjs", account, game, base)
            override fun isActive() = true
            override fun isInteractive() = pageVisible.value
            override suspend fun request(method: String, params: JsonObject): JsonObject = when (method) {
                "getPlayer" -> buildJsonObject { put("account_id", "123456789012345678"); put("nickname", "测试玩家"); put("has_avatar", true) }
                "getAvatar" -> buildJsonObject { put("data_url", avatar) }
                "authorize" -> buildJsonObject { put("code", "one-use-native-test"); put("expires_at", 1800000000); put("game_app_id", "game-native-test") }
                "openPayment" -> {
                    assertEquals(buildJsonObject { put("payment_id", "11111111-2222-3333-4444-555555555555") }, params)
                    buildJsonObject { put("opened", true) }
                }
                "getServers" -> Json.parseToJsonElement("""{"servers":[{"server_id":"server-1","name":"一区","available":true,"online":true,"current_players":1,"max_players":10,"closed_message":"","endpoint":"must-not-expose"}]}""") as JsonObject
                else -> error("Unexpected method")
            }
        }
        fun probe(marker: String): JsonObject {
            unmatched.firstOrNull { it["marker"]?.jsonPrimitive?.content == marker }?.let { unmatched.remove(it); return it }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
            while (System.nanoTime() < deadline) {
                val found = probes.poll(500, TimeUnit.MILLISECONDS) ?: continue
                evidence.add(found)
                if (found["marker"]?.jsonPrimitive?.content == marker) return found
                check(found["marker"]?.jsonPrimitive?.content != "frame-allowed") { "Subframe reached native bridge" }
                unmatched.add(found)
            }
            error("Timed out waiting for $marker; browser error=${selected.value?.error}; probes=$evidence")
        }
        try {
            onEdt {
                val panel = ComposePanel()
                val owner = JDialog().apply { title = "Game portal isolation verification" }.also { frame = it }
                val browserHost = DesktopBrowserPageHost(owner, browserViewport)
                panel.setContent {
                    MaterialTheme {
                        Surface {
                            CompositionLocalProvider(LocalDialogInteractive provides true,
                                LocalGamePortalDesktopExternalNavigation provides externalNavigation,
                                LocalDesktopBrowserPageHost provides browserHost,
                                LocalGamePortalPageVisible provides pageVisible.value) {
                                selected.value?.let { state -> key(state) {
                                    if (state.gamePortalBridge == null) EmbeddedBrowser(state, Modifier.fillMaxSize())
                                    else BrowserPageWindow(pageVisible.value) { EmbeddedBrowser(state, Modifier.fillMaxSize()) }
                                } }
                            }
                        }
                    }
                }
                owner.apply { contentPane = panel; setSize(640, 480); isVisible = true }
                browserViewport.value = owner.bounds
                selected.value = EmbeddedBrowserState("$base/normal?stage=normal-first")
            }
            assertEquals("undefined", probe("normal-first")["bridge"]?.jsonPrimitive?.content)
            fun replace(next: EmbeddedBrowserState) {
                val previous = onEdt { selected.value.also { selected.value = null } }
                runBlocking { withTimeout(15_000) { while (onEdt { previous?.controller != null }) delay(25) } }
                onEdt { selected.value = next }
            }
            val visits = listOf(
                Triple("portal-first", 1L, "game-a"),
                Triple("portal-reopen", 1L, "game-a"),
                Triple("portal-other-account", 2L, "game-a"),
                Triple("portal-other-game", 1L, "game-b"),
                Triple("portal-logout", 1L, "game-a"),
                Triple("portal-after-logout", 1L, "game-a"),
            )
            for ((stage, account, game) in visits) {
                replace(EmbeddedBrowserState("$base/portal?stage=$stage", gamePortalBridge = binding(stage, account, game)))
                val found = probe(stage)
                val before = when (stage) {
                    "portal-reopen" -> "portal-first"
                    "portal-logout" -> "portal-reopen"
                    "portal-after-logout" -> "portal-logout"
                    else -> null
                }
                val visible = found.getValue("cookies").jsonPrimitive.content
                val request = found.getValue("requestCookies").jsonPrimitive.content
                assertEquals(before?.let { "marker=$it" }.orEmpty(), visible)
                val expectLogin = stage == "portal-reopen" || stage == "portal-logout"
                assertEquals(expectLogin, request.contains("portalLogin=fixture"), "$stage persistent login")
                assertEquals(expectLogin, request.contains("portalSession=fixture"), "$stage session login")
                assertEquals(JsonPrimitive(null as String?), found["local"])
                assertEquals(JsonPrimitive(null as String?), found["indexed"])
                assertEquals("123456789012345678", (found["player"] as JsonObject)["accountId"]?.jsonPrimitive?.content)
                assertEquals(JsonPrimitive(true), (found["player"] as JsonObject)["hasAvatar"])
                assertEquals(JsonPrimitive(256), found["avatarWidth"])
                assertEquals(buildJsonObject { put("opened", true) }, found["payment"])
                assertTrue(!found.toString().contains("must-not-expose"))
                assertEquals("undefined", probe("frame")["bridge"]?.jsonPrimitive?.content)
                probe("frame-denied")
                val popup = probe("popup")
                assertTrue(popup["bridge"]?.jsonPrimitive?.content in setOf("blocked", "undefined"))
                assertEquals("http://127.0.0.1:9/game-portal-outside", externalNavigations.poll(15, TimeUnit.SECONDS))
                val retained = probe("origin-retained")
                assertEquals(base, retained["origin"]?.jsonPrimitive?.content)
                assertEquals("object", retained["bridge"]?.jsonPrimitive?.content)
                assertEquals(false, onEdt { selected.value?.canGoBack })
                if (stage == "portal-first") {
                    val (controller, browserWindow) = onEdt {
                        requireNotNull(selected.value?.controller) to ownerBrowserWindow(requireNotNull(frame))
                    }
                    onEdt { pageVisible.value = false }
                    runBlocking { withTimeout(5_000) { while (onEdt { browserWindow.isShowing }) delay(25) } }
                    val (oldBounds, newViewport) = onEdt {
                        val owner = requireNotNull(frame)
                        owner.isVisible = false
                        browserViewport.value = null
                        owner.bounds.let { it to Rectangle(it).apply { setSize(820, 600) } }
                    }
                    roomPhase.set("in-room")
                    val hidden = probe("in-room")
                    assertEquals("portal_in_background", hidden["bridge"]?.jsonPrimitive?.content)
                    // 主窗口客户区已变大，菜单窗口仍保留旧尺寸，网页恢复不能依赖菜单 resize。
                    onEdt {
                        frame?.isVisible = true
                        browserViewport.value = newViewport
                        pageVisible.value = true
                    }
                    runBlocking {
                        withTimeout(5_000) {
                            while (!onEdt { browserWindow.isShowing && browserWindow.bounds == newViewport }) delay(25)
                        }
                    }
                    assertEquals(oldBounds, onEdt { requireNotNull(frame).bounds })
                    roomPhase.set("returned")
                    val shown = probe("returned")
                    assertEquals("ready", shown["bridge"]?.jsonPrimitive?.content)
                    assertEquals(hidden.getValue("documentId"), shown.getValue("documentId"))
                    assertTrue(onEdt { selected.value?.controller === controller })
                }
            }
            replace(EmbeddedBrowserState("$base/normal?stage=normal-return"))
            val normal = probe("normal-return")
            assertTrue(normal["cookies"]?.jsonPrimitive?.content.orEmpty().contains("marker=normal-first"))
            val normalRequest = normal.getValue("requestCookies").jsonPrimitive.content
            assertTrue(!normalRequest.contains("portalLogin=") && !normalRequest.contains("portalSession="))
            assertEquals("normal-first", normal["local"]?.jsonPrimitive?.content)
            assertEquals("normal-first", normal["indexed"]?.jsonPrimitive?.content)
            File("build/reports/game-portal/native-isolation.json").apply { parentFile.mkdirs(); writeText(evidence.joinToString(prefix = "[", postfix = "]")) }
        } finally {
            onEdt { selected.value = null; frame?.dispose() }
            if (CefApp.getState() == CefApp.CefAppState.INITIALIZED) CefApp.getInstance().dispose()
            server.stop(0)
        }
    }
    private fun ownerBrowserWindow(frame: JDialog) = frame.ownedWindows.single { it is ComposeDialog && it.isShowing }
    private fun <T> onEdt(action: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return action()
        var result: T? = null; var failure: Throwable? = null
        SwingUtilities.invokeAndWait { try { result = action() } catch (error: Throwable) { failure = error } }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST") return result as T
    }
}
