/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.xqdk.chess.R
import com.xqdk.chess.views.WebviewActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * 帮助页里的引导入口：WebviewActivity 的客户端只拦截两个引导地址并触发本地动作
 * （随后关掉帮助页，让引导落在底下的落地页）；其余地址保持 WebView 默认行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuideLinkTest {

    /** 最小的链接请求桩（只用到 url） */
    private class LinkRequest(url: String) : WebResourceRequest {
        private val uri = Uri.parse(url)
        override fun getUrl(): Uri = uri
        override fun isForMainFrame(): Boolean = true
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = true
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    private var controller: ActivityController<WebviewActivity>? = null
    private lateinit var activity: WebviewActivity
    private lateinit var webView: WebView
    private lateinit var client: WebViewClient

    @Before
    fun setUp() {
        GuideTestSupport.resetAll()
        GuideTestSupport.injectGuide(freshInstall = true, signals = GuideSignals(true, true))
        val intent = Intent(RuntimeEnvironment.getApplication(), WebviewActivity::class.java)
            .putExtra("url", "file:///android_asset/help.html")
        val c = Robolectric.buildActivity(WebviewActivity::class.java, intent).setup()
        controller = c
        activity = c.get()
        webView = activity.findViewById(R.id.webview)
        client = webView.webViewClient
    }

    @After
    fun tearDown() {
        controller?.close()
        GuideTestSupport.resetAll()
    }

    @Test
    fun `「跟着做一遍新手引导」：启动引导并关掉帮助页`() {
        assertTrue(client.shouldOverrideUrlLoading(webView, LinkRequest("xqdk://guide/start")))
        assertTrue("帮助页自行关闭，引导落在底下的落地页", activity.isFinishing)
        assertTrue(GuideHost.isActive())
        assertEquals(GuideEngine.Mode.GUIDE, GuideHost.engineForTest().mode)
        assertEquals(0, GuideHost.engineForTest().index)
    }

    @Test
    fun `「悬浮窗按钮说明」：启动按钮说明并关掉帮助页`() {
        assertTrue(client.shouldOverrideUrlLoading(webView, LinkRequest("xqdk://guide/tour")))
        assertTrue(activity.isFinishing)
        assertEquals(GuideEngine.Mode.TOUR, GuideHost.engineForTest().mode)
    }

    @Test
    fun `其他地址保持 WebView 默认行为：放行、页面不关、引导不动`() {
        val urls = listOf(
            "file:///android_asset/help.html#连线",
            "file:///android_asset/other.html",
            "https://example.com/",
            "xqdk://guide/start/", // 形似入口的地址不认
            null,
        )
        for (u in urls) {
            assertFalse("应放行：$u", client.shouldOverrideUrlLoading(webView, LinkRequest(u ?: "about:blank")))
        }
        assertFalse(activity.isFinishing)
        assertFalse(GuideHost.isActive())
    }
}
