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
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * BetterAIChat2. If not, see <https://www.gnu.org/licenses/>.
 */

package com.verlintas.baic2.floatball.account

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.verlintas.baic2.R
import com.verlintas.baic2.core.data.prefs.AppLocaleStore
import com.verlintas.baic2.core.data.prefs.SettingsRepository
import com.verlintas.baic2.core.model.AccentColor
import com.verlintas.baic2.core.model.ThemeMode
import com.verlintas.baic2.designsystem.Baic2Theme
import com.verlintas.baic2.floatball.AdvisorPage
import com.verlintas.baic2.floatball.community.CommunityUrls
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import javax.inject.Inject

/**
 * 购买充值页（商业化方案 §5）：余额不足提示「充值」链接的落地页。
 *
 * 地址优先取调用方传入的 [EXTRA_URL]（套餐页 SSO 链接）；未传时向服务端要
 * `GET /commerce/product-plans/pay-url` 返回的 80fafa 商品页（商品 ID 由
 * `product_plan.pay_product_id` 定义，客户端不写死），失败降级到站内「我的订阅」页。
 * 主题包装与 [AccountActivity] 同构（AppLocaleStore 语言 + Baic2Theme + 状态栏图标色），
 * 页面骨架走 AdvisorPage；WebView 写法镜像登录页的注册 WebView。
 */
@AndroidEntryPoint
class RechargeActivity : ComponentActivity() {

    @Inject
    lateinit var accountManager: AccountManager

    @Inject
    lateinit var settingsRepository: SettingsRepository

    override fun attachBaseContext(newBase: Context) {
        val language = AppLocaleStore.readFrom(newBase)
        val tag = language.languageTag
        super.attachBaseContext(
            if (tag == null) newBase else newBase.withLocale(Locale.forLanguageTag(tag)),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val themeMode by settingsRepository.themeMode
                .collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val accent by settingsRepository.accentColor
                .collectAsStateWithLifecycle(initialValue = AccentColor.BLUE)
            val darkTheme = when (themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val view = LocalView.current
            SideEffect {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            Baic2Theme(darkTheme = darkTheme, accent = accent) {
                val planPage = intent.getBooleanExtra(EXTRA_PLAN, false)
                val titleRes = if (planPage) R.string.float_account_plan_web else R.string.float_recharge_title
                var url by remember {
                    mutableStateOf(intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() })
                }
                LaunchedEffect(Unit) {
                    if (url == null) {
                        url = runCatching { accountManager.planPayUrl() }.getOrNull()
                            ?: CommunityUrls.subscriptions(AccountApi.SERVER_ORIGIN)
                    }
                }
                val target = url
                if (target != null) {
                    RechargeScreen(titleRes = titleRes, url = target, onBack = { finish() })
                } else {
                    // 拉取收银台链接的短暂过渡（正常几十毫秒，失败会立即降级到站内页面）
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }

    companion object {
        /** 覆盖 WebView 加载地址（缺省由服务端返回 80fafa 商品页，失败降级站内订阅页）。 */
        const val EXTRA_URL = "extra_url"

        /** true = 套餐/订阅页（标题用「我的套餐」，地址由调用方经 EXTRA_URL 传入）。 */
        const val EXTRA_PLAN = "extra_plan"
    }
}

/** 购买充值/套餐 WebView 页：站点商城或 SSO 租约页（需 JS/本地存储跑结算页）。 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun RechargeScreen(titleRes: Int, url: String, onBack: () -> Unit) {
    AdvisorPage(
        title = stringResource(titleRes),
        onBack = onBack,
    ) { innerPadding ->
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = WebViewClient()
                    loadUrl(url)
                }
            },
        )
    }
}

private fun Context.withLocale(locale: Locale): Context {
    Locale.setDefault(locale)
    val configuration = Configuration(resources.configuration)
    configuration.setLocale(locale)
    configuration.setLayoutDirection(locale)
    return createConfigurationContext(configuration)
}
