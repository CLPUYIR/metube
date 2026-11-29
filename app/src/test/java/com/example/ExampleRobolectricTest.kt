package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("MeTube", appName)
  }

  @Test
  fun `adblock engine detects ad urls`() {
    val doubleClickUri = android.net.Uri.parse("https://googleads.g.doubleclick.net/pagead/ads")
    val regularUri = android.net.Uri.parse("https://music.youtube.com/watch?v=12345")
    val ytTelemetryUri = android.net.Uri.parse("https://www.youtube.com/api/stats/ads?v=12345")

    org.junit.Assert.assertTrue(AdBlockEngine.shouldBlock(doubleClickUri))
    org.junit.Assert.assertTrue(AdBlockEngine.shouldBlock(ytTelemetryUri))
    org.junit.Assert.assertFalse(AdBlockEngine.shouldBlock(regularUri))
  }

  @Test
  fun `stream capture registry strictly isolates video ids and strips range`() {
    val urlA = "https://rr1---sn.googlevideo.com/videoplayback?itag=140&mime=audio%2Fmp4&range=0-1000&rn=1&sq=0&rbuf=0&id=aaa"
    com.example.data.downloader.StreamCaptureRegistry.registerStream(urlA, "VIDEO_A_1111")

    val foundA = com.example.data.downloader.StreamCaptureRegistry.getBestAudioStream("VIDEO_A_1111")
    org.junit.Assert.assertNotNull(foundA)
    org.junit.Assert.assertFalse(foundA!!.contains("range="))
    org.junit.Assert.assertFalse(foundA.contains("sq="))
    org.junit.Assert.assertTrue(foundA.contains("ratebypass=yes"))

    // Querying a different videoId must NOT leak VIDEO_A_1111's stream
    val foundB = com.example.data.downloader.StreamCaptureRegistry.getBestAudioStream("VIDEO_B_2222")
    org.junit.Assert.assertNull(foundB)
  }

  @Test
  fun `custom webview keeps window visibility visible`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val wv = YMusicCustomWebView(context)
    wv.dispatchWindowVisibilityChanged(android.view.View.GONE)
    wv.onScreenStateChanged(android.view.View.SCREEN_STATE_OFF)
    assertEquals(android.view.View.VISIBLE, wv.windowVisibility)
  }
}
