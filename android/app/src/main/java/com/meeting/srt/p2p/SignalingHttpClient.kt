package com.meeting.srt.p2p

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal object SignalingHttpClient {
    val instance: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
