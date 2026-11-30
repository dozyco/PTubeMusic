/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.spare

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder

// 예비 구성요소 (2026-11-28). 설치 없는 업데이트(boot/PatchBoot)는 매니페스트를 바꿀 수 없어서, 나중 패치가 새 화면·작업·수신기가
// 필요하면 이 클래스들의 내용을 채워 쓴다. 매니페스트에 이름·속성(내보내지 않음, SpareService 는 dataSync 전경 서비스 가능)이 고정돼 있다.
// 지금은 아무 일도 하지 않는다.

class SpareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}

class SpareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

class SpareReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) = Unit
}
