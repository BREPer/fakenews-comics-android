package com.fakenews.comics.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fakenews.comics.data.model.CredentialsBody
import com.fakenews.comics.data.model.LoginRequest
import com.fakenews.comics.data.net.ApiException
import com.fakenews.comics.data.net.ApiRunner
import com.fakenews.comics.data.net.FakenewsApi
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 登录页两种形态（对齐 Web `pages/Login.tsx`）：
 *   - setupMode = true：服务端「已开启登录保护 + 尚无凭据」→ 首次使用，创建管理员账号
 *     （用户名 + 密码 + 确认密码，PUT /api/auth/credentials，成功后服务端直接种会话）
 *   - setupMode = false：门禁开启且已有凭据 → 普通登录
 *
 * 为什么不在 Boot/Setup 里分两个路由：服务端 2.1.7 起默认开启门禁且尚无凭据，
 * 而 Web 只用同一个 /login 页面按 authStatus 切换形态。客户端进登录页时自己查一次
 * authStatus 决定形态，另一台设备刚建完号、或状态过期时也能自动纠正。
 */
data class LoginUiState(
    /** 首次 authStatus 查询中：先不画表单，避免普通登录表单闪一下再变设号表单 */
    val checking: Boolean = true,
    val setupMode: Boolean = false,
    val username: String = "",
    val password: String = "",
    val password2: String = "",
    val submitting: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val api: FakenewsApi,
    private val runner: ApiRunner,
) : ViewModel() {
    private val _state = MutableStateFlow(LoginUiState())
    val state: StateFlow<LoginUiState> = _state.asStateFlow()

    private val _loggedIn = Channel<Unit>(Channel.BUFFERED)
    val loggedIn = _loggedIn.receiveAsFlow()

    init {
        refreshMode()
    }

    /** 查询服务端认证状态，决定显示「创建管理员账号」还是「登录」。 */
    fun refreshMode() {
        viewModelScope.launch {
            try {
                val st = runner.call { api.authStatus() }
                _state.update {
                    it.copy(
                        checking = false,
                        setupMode = st.enabled && !st.hasCredential,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 状态查不到时退回普通登录表单；提交时服务端会给出具体错误
                _state.update { it.copy(checking = false) }
            }
        }
    }

    fun onUsernameChange(value: String) {
        _state.update { it.copy(username = value, error = null) }
    }

    fun onPasswordChange(value: String) {
        _state.update { it.copy(password = value, error = null) }
    }

    fun onPassword2Change(value: String) {
        _state.update { it.copy(password2 = value, error = null) }
    }

    fun login() {
        val current = _state.value
        if (current.submitting || current.checking) return
        if (current.username.isBlank() || current.password.isEmpty()) {
            _state.update { it.copy(error = "请输入用户名和密码") }
            return
        }
        if (current.setupMode) {
            if (current.password.length < 6) {
                _state.update { it.copy(error = "密码至少 6 位") }
                return
            }
            if (current.password != current.password2) {
                _state.update { it.copy(error = "两次输入的密码不一致") }
                return
            }
        }
        viewModelScope.launch {
            _state.update { it.copy(submitting = true, error = null) }
            try {
                if (current.setupMode) {
                    // 首次初始化成功时服务端会直接下发会话 Cookie，无需再调登录
                    runner.call {
                        api.setCredentials(CredentialsBody(current.username.trim(), current.password))
                    }
                } else {
                    runner.call {
                        api.login(LoginRequest(current.username.trim(), current.password))
                    }
                }
                _loggedIn.send(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                val msg = e.message
                // 首设竞态：另一台设备已先建好账号 → 切回登录形态
                if (current.setupMode && e.status == 401) {
                    _state.update {
                        it.copy(
                            submitting = false,
                            setupMode = false,
                            password = "",
                            password2 = "",
                            error = "管理员账号已由其他设备创建，请直接登录",
                        )
                    }
                    return@launch
                }
                // 服务端尚无凭据（状态查询过期 / 刚被清空）→ 切到首次设号表单
                if (e.status == 400 && msg.contains("setup", ignoreCase = true)) {
                    _state.update {
                        it.copy(
                            submitting = false,
                            setupMode = true,
                            password = "",
                            password2 = "",
                            error = "这台设备尚未设置管理员账号，请先创建",
                        )
                    }
                    return@launch
                }
                val text = when {
                    e.status == 401 -> "用户名或密码错误"
                    e.status == 429 -> "尝试次数过多，请稍后再试"
                    e.status == 400 && msg.contains("not enabled", ignoreCase = true) ->
                        "登录保护未开启，请重新进入应用"
                    e.status == 400 && msg.contains("password", ignoreCase = true) -> "密码至少 6 位"
                    e.status == 400 && msg.contains("username", ignoreCase = true) -> "用户名需为 1-64 个字符"
                    else -> msg
                }
                _state.update { it.copy(submitting = false, error = text) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        submitting = false,
                        error = e.message ?: if (current.setupMode) "设置失败" else "登录失败",
                    )
                }
            }
        }
    }
}
