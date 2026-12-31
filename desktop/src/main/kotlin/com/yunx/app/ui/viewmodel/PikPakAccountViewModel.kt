package com.yunx.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.yunx.app.data.db.PikPakAccountEntity
import com.yunx.app.data.network.PikPakWebCredential
import com.yunx.app.data.repository.PikPakAccountRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/**
 * PikPak 云盘账号 ViewModel：支持 JCEF 网页登录（Cookie 桥自动识别）、手动粘贴凭据与邮箱密码登录。
 */
class PikPakAccountViewModel(
    private val repository: PikPakAccountRepository
) : ViewModel() {

    val pikpakAccount: StateFlow<PikPakAccountEntity?> = repository.observeAccount()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    private var addNewAccount = false

    val isAddingAccount: Boolean
        get() = addNewAccount

    fun beginAddAccount() { addNewAccount = true }

    fun cancelAddAccount() { addNewAccount = false }

    /** 解析并保存网页登录凭据（localStorage JSON 或裸 refresh_token） */
    suspend fun saveWebCredential(raw: String): Boolean {
        val parsed = PikPakWebCredential.parse(raw) ?: return false
        val result = repository.saveFromWeb(
            accessToken = parsed.accessToken,
            refreshToken = parsed.refreshToken,
            deviceId = parsed.deviceId,
            newAccount = addNewAccount
        )
        if (result.isSuccess) addNewAccount = false
        return result.isSuccess
    }

    suspend fun login(username: String, password: String): Pair<Boolean, String> = try {
        if (username.isBlank() || password.isBlank()) {
            false to "请输入 PikPak 邮箱/账号和密码"
        } else {
            val result = repository.login(username, password, newAccount = addNewAccount)
            result.getOrThrow()
            addNewAccount = false
            true to "登录成功"
        }
    } catch (e: Exception) {
        false to (e.message ?: "PikPak 登录失败，请确认代理已开启或改用网页登录")
    }

    suspend fun loginWithRefreshToken(
        refreshToken: String,
        deviceId: String = ""
    ): Pair<Boolean, String> = try {
        if (refreshToken.isBlank()) {
            false to "请粘贴 Refresh Token"
        } else {
            val result = repository.loginWithRefreshToken(refreshToken, deviceId, newAccount = addNewAccount)
            result.getOrThrow()
            addNewAccount = false
            true to "登录成功"
        }
    } catch (e: Exception) {
        false to (e.message ?: "Refresh Token 登录失败，请检查令牌是否有效及代理设置")
    }

    fun logout() {
        viewModelScope.launch { repository.logout() }
    }

    class Factory(
        private val repository: PikPakAccountRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T {
            require(modelClass == PikPakAccountViewModel::class)
            return PikPakAccountViewModel(repository) as T
        }
    }
}
