package com.myreader.feature.reader.scraper

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.myreader.core.storage.BookSourceEntity
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class SourcePageElement(val selector: String, val tag: String, val preview: String)

@Composable
internal fun SourceElementPicker(
    scraper: NovelScraperEngine,
    pageUrl: String,
    onSelect: (SourcePageElement) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(pageUrl) }
    var loading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var elements by remember { mutableStateOf<List<SourcePageElement>>(emptyList()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("点选页面元素") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(url, { url = it }, label = { Text("示例页面 URL") }, singleLine = true)
                TextButton(enabled = !loading && url.toHttpUrlOrNull() != null, onClick = {
                    loading = true
                    elements = emptyList()
                    scope.launch {
                        scraper.inspectSourcePage(url).onSuccess {
                            elements = it
                            status = if (it.isEmpty()) "此页面没有匹配元素" else ""
                        }.onFailure { status = "页面加载失败" }
                        loading = false
                    }
                }) { Text(if (loading) "加载中…" else "加载元素") }
                if (status.isNotEmpty()) Text(status)
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                    items(elements) { element ->
                        Column(Modifier.fillMaxWidth().clickable { onSelect(element) }.padding(8.dp)) {
                            Text(element.preview.ifBlank { "<${element.tag}>" }, maxLines = 2)
                            Text(element.selector, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
internal fun SourceSearchTest(source: BookSourceEntity, scraper: NovelScraperEngine, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var keyword by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("测试书源规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(keyword, { keyword = it }, label = { Text("测试关键词") }, singleLine = true)
                if (preview.isNotBlank()) Text(preview)
            }
        },
        confirmButton = {
            TextButton(enabled = keyword.isNotBlank() && !running, onClick = {
                running = true
                scope.launch {
                    val report = scraper.searchMultipleSources(listOf(source.copy(enabled = true)), keyword.trim())
                    preview = report.results.take(5).joinToString("\n") { it.title }.ifBlank {
                        report.failedSources.firstOrNull()?.second ?: "没有匹配结果"
                    }
                    running = false
                }
            }) { Text(if (running) "测试中…" else "运行测试") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
internal fun SourceLoginDialog(url: HttpUrl, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val login = remember(context) { DiscoveryWebLogin(context.applicationContext) }
    val cookies = remember(url) { runCatching { CookieManager.getInstance() }.getOrNull() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("登录 ${url.host}") },
        text = {
            if (cookies == null) {
                Text("系统 WebView 不可用")
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 480.dp),
                    factory = { viewContext ->
                        WebView(viewContext).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            cookies.setAcceptThirdPartyCookies(this, false)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                    request.url.scheme != "https"
                            }
                            loadUrl(url.toString())
                        }
                    },
                    onRelease = { view -> view.destroy() }
                )
            }
        },
        confirmButton = {
            TextButton(enabled = cookies != null, onClick = {
                login.approve(url)
                Toast.makeText(context, "书源已启用站点登录态", Toast.LENGTH_SHORT).show()
                onDismiss()
            }) { Text("使用登录态") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
