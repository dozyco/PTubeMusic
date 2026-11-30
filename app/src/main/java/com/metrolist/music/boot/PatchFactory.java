package com.metrolist.music.boot;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AppComponentFactory;
import android.app.Application;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Build;

/**
 * 앱 프로세스가 뜰 때 가장 먼저 도는 코드 (매니페스트 android:appComponentFactory, 2026-11-28).
 *
 * 프레임워크가 설치본에서 직접 만들므로 언제나 설치본의 코드다 — **차에서 고칠 길이 없으니 기능을 넣지 말 것.**
 * 여기서 잡히지 않은 예외가 나가면 앱이 영영 못 뜬다 — 그래서 패치를 못 올리면 무엇이 던져져도 기본 설치본으로 뜨게 한다.
 * 패치의 앱·구성요소를 만들다 실패하면 그 패치를 바로 거부한다(이 프로세스는 죽고 다음 시작은 이전 판으로).
 */
@TargetApi(Build.VERSION_CODES.P)
public final class PatchFactory extends AppComponentFactory {
    private static ClassLoader chosen;

    @Override
    public ClassLoader instantiateClassLoader(ClassLoader cl, ApplicationInfo aInfo) {
        synchronized (PatchFactory.class) {
            if (chosen != null) return chosen; // 프로세스마다 한 번만 판정한다 (두 번 세면 시작 횟수가 틀린다)
            ClassLoader result = cl;
            try {
                ClassLoader patched = PatchBoot.load(cl, aInfo);
                if (patched != null) result = patched;
            } catch (Throwable t) {
                PatchBoot.loadFailed(aInfo, t);
            }
            chosen = result;
            return result;
        }
    }

    @Override
    public Application instantiateApplication(ClassLoader cl, String className)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        try {
            return super.instantiateApplication(cl, className);
        } catch (Throwable t) {
            PatchBoot.onStartFailure(t);
            throw t;
        }
    }

    @Override
    public Activity instantiateActivity(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        try {
            return super.instantiateActivity(cl, className, intent);
        } catch (Throwable t) {
            PatchBoot.onStartFailure(t);
            throw t;
        }
    }

    @Override
    public Service instantiateService(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        try {
            return super.instantiateService(cl, className, intent);
        } catch (Throwable t) {
            PatchBoot.onStartFailure(t);
            throw t;
        }
    }

    @Override
    public BroadcastReceiver instantiateReceiver(ClassLoader cl, String className, Intent intent)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        try {
            return super.instantiateReceiver(cl, className, intent);
        } catch (Throwable t) {
            PatchBoot.onStartFailure(t);
            throw t;
        }
    }

    @Override
    public ContentProvider instantiateProvider(ClassLoader cl, String className)
        throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        try {
            return super.instantiateProvider(cl, className);
        } catch (Throwable t) {
            PatchBoot.onStartFailure(t);
            throw t;
        }
    }
}
