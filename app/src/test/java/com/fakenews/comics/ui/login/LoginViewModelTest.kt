package com.fakenews.comics.ui.login

import com.fakenews.comics.data.net.ApiRunner
import com.fakenews.comics.data.net.FakenewsApi
import com.fakenews.comics.data.session.SessionBus
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import java.util.concurrent.TimeUnit

/**
 * 登录页「首次设号 / 普通登录」双形态的状态机测试。
 *
 * 回归背景：服务端 2.1.7 起默认开启登录保护且尚无凭据，Android 旧版登录页只会调
 * `POST /api/auth/login`（服务端回 400 account setup required），新装用户永远登不进。
 * 这里锁住三件事：
 *   1. authStatus 返回 enabled && !hasCredential → 进设号形态，提交走 PUT /api/auth/credentials
 *   2. authStatus 返回 enabled && hasCredential → 普通登录形态，提交走 POST /api/auth/login
 *   3. 服务端回 400 account setup required → 自动切到设号形态（状态过期也能纠正）
 *
 * 用 runBlocking + 真实 Main 调度（不是 runTest 的虚拟时间）：请求走 OkHttp 真实线程，
 * 虚拟时间下 advanceUntilIdle 不会等网络回调，takeRequest 会永久阻塞。
 * ViewModel 在 init 里就会发一次 authStatus，所以每个用例先 enqueue 状态响应再构造 VM。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {
    private lateinit var server: MockWebServer
    private lateinit var api: FakenewsApi

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        server = MockWebServer()
        server.start()
        api = Retrofit.Builder()
            .baseUrl(server.url("/").toString())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(FakenewsApi::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun jsonResponse(body: String, code: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("content-type", "application/json")
            .setBody(body)

    private fun authStatus(enabled: Boolean, hasCredential: Boolean, authenticated: Boolean = false) =
        jsonResponse(
            """{"code":0,"data":{"enabled":$enabled,"hasCredential":$hasCredential,"authenticated":$authenticated}}""",
        )

    /** 先排好 init 的 authStatus 响应再构造 VM。 */
    private fun newVm(status: MockResponse): LoginViewModel {
        server.enqueue(status)
        return LoginViewModel(api, ApiRunner(json, SessionBus()))
    }

    /** 轮询等待条件成立（真实时间，最多 5 秒）。 */
    private suspend fun awaitUntil(label: String, cond: () -> Boolean) {
        withTimeout(5000) {
            while (!cond()) delay(10)
        }
        assertTrue(label, cond())
    }

    /** 取出下一条请求（5 秒超时，避免测试永久阻塞）。 */
    private fun takeRequest(): RecordedRequest {
        val req = server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue("5 秒内没有收到请求", req != null)
        return req!!
    }

    @Test
    fun `尚无凭据时进入首次设号形态`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = false))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        val st = vm.state.value
        assertTrue("应进入设号形态", st.setupMode)
    }

    @Test
    fun `已有凭据时进入普通登录形态`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = true))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        val st = vm.state.value
        assertFalse("不应进入设号形态", st.setupMode)
    }

    @Test
    fun `首次设号提交走 credentials 接口并校验确认密码`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = false))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        takeRequest() // 消费 init 的 authStatus

        vm.onUsernameChange("admin")
        vm.onPasswordChange("pass123")
        vm.onPassword2Change("pass124")
        vm.login()
        assertEquals("两次输入的密码不一致", vm.state.value.error)
        assertEquals("不一致时不应发请求", 1, server.requestCount)

        vm.onPassword2Change("pass123")
        server.enqueue(jsonResponse("""{"code":0,"data":{"ok":true}}"""))
        var done = false
        val job = launch {
            vm.loggedIn.first()
            done = true
        }
        vm.login()
        awaitUntil("设号成功应通知已登录") { done }
        job.join()
        val req = takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/api/auth/credentials", req.path)
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"username\":\"admin\""))
        assertTrue(body.contains("\"password\":\"pass123\""))
        assertFalse("首次设号不需要 currentPassword", body.contains("currentPassword"))
    }

    @Test
    fun `普通登录提交走 login 接口`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = true))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        takeRequest()

        vm.onUsernameChange("admin")
        vm.onPasswordChange("secret1")
        server.enqueue(jsonResponse("""{"code":0,"data":{"ok":true,"username":"admin"}}"""))
        vm.login()
        val req = takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/auth/login", req.path)
        // 登录成功即通过 loggedIn 事件通知界面跳转（submitting 保持 true 直到页面销毁，与旧实现一致）
        awaitUntil("登录成功应发事件") { server.requestCount == 2 }
    }

    @Test
    fun `登录返回 account setup required 时切到设号形态并提示`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = true))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        takeRequest()

        vm.onUsernameChange("admin")
        vm.onPasswordChange("secret1")
        server.enqueue(
            jsonResponse("""{"code":4000,"message":"account setup required"}""", code = 400),
        )
        vm.login()
        awaitUntil("应切到设号形态") { vm.state.value.setupMode && !vm.state.value.submitting }
        val st = vm.state.value
        assertTrue("应给出中文提示", st.error?.contains("尚未设置管理员账号") == true)
    }

    @Test
    fun `设号竞态被 401 拒绝时切回登录形态`() = runBlocking {
        val vm = newVm(authStatus(enabled = true, hasCredential = false))
        awaitUntil("应完成状态检查") { !vm.state.value.checking }
        takeRequest()

        vm.onUsernameChange("admin")
        vm.onPasswordChange("pass123")
        vm.onPassword2Change("pass123")
        server.enqueue(
            jsonResponse("""{"code":4010,"message":"login required"}""", code = 401),
        )
        vm.login()
        awaitUntil("应切回普通登录") { !vm.state.value.setupMode && !vm.state.value.submitting }
        val st = vm.state.value
        assertEquals("密码应被清空", "", st.password)
        assertTrue(st.error?.contains("其他设备") == true)
    }
}
