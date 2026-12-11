package io.smartdns.android.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.smartdns.android.core.AppState
import io.smartdns.android.core.RuntimeConfigReader
import io.smartdns.android.core.SmartDnsService

/**
 * WebUI 容器：直接加载 smartdns 内置 Dashboard（127.0.0.1:6080）。
 *
 * 之所以不自己写一套配置界面：上游 Dashboard 就是 OpenWrt/桌面端看到的那套
 * 查询日志、上游服务、客户端、日志、Terminal、设置页面，跟着上游升级自动获益，
 * 我们完全不需要维护前端。
 */
class WebUiActivity : ComponentActivity() {

    private var webView: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            SmartDnsTheme {
                val engineRunning by AppState.engineRunning.collectAsState()
                var loadError by remember { mutableStateOf<String?>(null) }
                // 控制台地址取自 conf/smartdns.conf 的 smartdns-ui.ip
                val cfg = remember { RuntimeConfigReader.read(this@WebUiActivity) }
                // 标题栏显示配置里写的那一行（原样），实际打开用映射过回环的地址
                val consoleUrl = cfg.uiUrl

                Column(Modifier.fillMaxSize()) {
                    Toolbar(
                        subtitle = cfg.uiDisplay,
                        onReload = { webView?.reload() },
                        onOpenBrowser = {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(consoleUrl))) }
                        }
                    )

                    if (!engineRunning) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "内核没有在运行，控制台无法加载。回到首页启动内核后点右上角刷新。",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    loadError?.let { err ->
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "页面加载失败：$err\n可以点右上角刷新重试，或先启动内核。",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    databaseEnabled = true
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    cacheMode = WebSettings.LOAD_DEFAULT
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        loadError = null
                                    }

                                    /**
                                     * smartdns-ui.ip 填 https:// 时，证书由内核自动生成
                                     * （CN=SmartDNS Root 的自签证书链），浏览器默认会拦。
                                     * 这里只对**本机回环**放行，其它站点仍然报错。
                                     */
                                    override fun onReceivedSslError(
                                        view: WebView?,
                                        handler: SslErrorHandler?,
                                        error: SslError?
                                    ) {
                                        val host = runCatching { Uri.parse(error?.url).host }.getOrNull()
                                        val loopback = host == "127.0.0.1" || host == "::1" ||
                                            host == "[::1]" || host == "localhost"
                                        if (loopback) handler?.proceed() else handler?.cancel()
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            loadError = error?.description?.toString() ?: "未知错误"
                                        }
                                    }
                                }
                                loadUrl(consoleUrl)
                                webView = this
                            }
                        }
                    )
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (!AppState.engineRunning.value) {
            runCatching { SmartDnsService.start(this) }
        }
    }

    override fun onDestroy() {
        webView?.let { wv ->
            runCatching {
                wv.loadUrl("about:blank")
                wv.destroy()
            }
        }
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SmartDNS-WebUi"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Toolbar(subtitle: String, onReload: () -> Unit, onOpenBrowser: () -> Unit) {
    TopAppBar(
        title = {
            Column {
                Text("SmartDNS 控制台")
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        actions = {
            IconButton(onClick = onReload) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
            }
            IconButton(onClick = onOpenBrowser) {
                Text("外部打开", style = MaterialTheme.typography.labelSmall)
            }
        }
    )
}