package com.yunx.app.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.yunx.app.data.db.AlipanAccountEntity
import com.yunx.app.data.repository.AlipanAccountRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/**
 * 阿里云盘账号状态管理：监听主账号登录态、校验并保存登录凭证（网页捕获或手动导入 Token）、退出登录。
 */
class AlipanAccountViewModel(
    private val repository: AlipanAccountRepository
) : ViewModel() {

    val account: StateFlow<AlipanAccountEntity?> = repository.observeAccount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    var verifying by mutableStateOf(false)
        private set

    var errorMsg by mutableStateOf<String?>(null)
        private set

    /** 是否处于「添加新账号」流程（用于网页登录先清 localStorage 旧会话）。 */
    var isAddingAccount by mutableStateOf(false)
        private set

    fun beginAddAccount() {
        isAddingAccount = true
        errorMsg = null
    }

    fun cancelAddAccount() {
        isAddingAccount = false
    }

    fun clearError() {
        errorMsg = null
    }

    /** 校验并保存阿里云盘凭证（支持 refresh_token、access_token 或 localStorage.token JSON）。 */
    fun loginWithInput(rawInput: String, onSuccess: () -> Unit = {}) {
        if (verifying) return
        viewModelScope.launch {
            verifying = true
            errorMsg = null
            repository.loginWithInput(rawInput, newAccount = isAddingAccount)
                .onSuccess {
                    isAddingAccount = false
                    onSuccess()
                }
                .onFailure { errorMsg = it.message ?: "阿里云盘登录失败" }
            verifying = false
        }
    }

    /** 供网页登录自动捕获协程挂起调用：校验并保存凭证，返回是否成功。 */
    suspend fun saveCredential(rawInput: String): Boolean {
        verifying = true
        errorMsg = null
        val result = repository.loginWithInput(rawInput, newAccount = isAddingAccount)
        verifying = false
        return result.fold(
            onSuccess = {
                isAddingAccount = false
                true
            },
            onFailure = {
                errorMsg = it.message ?: "阿里云盘登录失败"
                false
            }
        )
    }

    fun logout() {
        viewModelScope.launch { repository.logout() }
    }

    class Factory(private val repository: AlipanAccountRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T {
            return AlipanAccountViewModel(repository) as T
        }
    }
}
