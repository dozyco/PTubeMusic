package com.metrolist.music.boot;

import android.app.Application;
import android.content.Context;

/**
 * 앱(App)의 바탕 클래스 (2026-11-28). 패치의 리소스를 가장 먼저 붙이고, 패치가 살아남았는지 재기 시작할 뿐이다.
 * 다른 초기화는 앱 쪽에서 한다 — 이 패키지는 차에서 고칠 수 없다(PatchBoot 머리말).
 */
public class PatchApp extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        PatchBoot.attachResources(base);
        super.attachBaseContext(base);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        PatchBoot.onAppCreated(this);
    }
}
