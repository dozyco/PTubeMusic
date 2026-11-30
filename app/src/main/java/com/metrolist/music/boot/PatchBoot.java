package com.metrolist.music.boot;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.loader.ResourcesLoader;
import android.content.res.loader.ResourcesProvider;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.metrolist.music.BuildConfig;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import dalvik.system.DelegateLastClassLoader;

/**
 * 설치 없는 업데이트(앱 안 패치)의 바탕 (2026-11-28).
 *
 * 왜 설치가 아닌가: 폴스타 P4.3.0(Android 15)에서는 사이드로드 앱을 새로 깔거나 덮어 깔 수 없다. 이미 깔린 앱은 남으므로,
 * 그 앱이 자기 안에서 코드·화면을 바꾸는 것만 살아남는다. 패치 = 뒤에 빌드한 같은 변형의 APK(네이티브 라이브러리 등 설치본과 같은 것은 뺀 것).
 * 앱이 받아 검사한 뒤 비공개 폴더(slot)에 풀어 두고, 다음에 프로세스가 뜰 때 그 dex 를 {@link DelegateLastClassLoader} 로,
 * 리소스·assets 를 {@link ResourcesLoader} 로 읽는다. 바꿀 수 없는 것: 매니페스트(권한·구성요소·targetSdk·앱 아이콘·이름), 시스템이 그리는 리소스.
 *
 * **이 패키지(boot)는 차에서 고칠 수 없다.** 프로세스 시작 판단({@link PatchFactory} → {@link #load})은 언제나 설치본의 코드가 하고,
 * 패치에 든 boot 사본은 설치본과 소스가 같을 때만 받는다(부트 해시). 그래서:
 * <ul>
 *   <li>프레임워크 외의 클래스(앱·androidx·Kotlin)를 참조하지 않는다 — Java 로, 작게.</li>
 *   <li>프로세스 안에서 나눠 쓸 상태는 System 속성으로만 넘긴다. 패치가 돌 때 앱 코드가 부르는 이 클래스는 패치 쪽 사본이라
 *       설치본 사본의 정적 필드를 보지 못한다. 설치본이 누구인지(릴리즈·부트 해시)도 그래서 속성으로 읽는다 — 상수는 부르는 쪽 빌드의 값이다.</li>
 *   <li>공개 메서드의 이름·인자는 앞으로의 모든 패치가 부르므로 바꾸지 않는다. 새 기능은 새 메서드로, {@link #apiLevel} 을 올려서.</li>
 * </ul>
 *
 * 상태는 전부 no_backup/ptube_patch/ 의 작은 글자 파일 (쓰기는 임시 파일 + rename):
 * <pre>
 *   cur       다음 시작 때 올릴 패치 릴리즈
 *   good      30분을 살아남은 마지막 패치 — cur 가 실패하면 여기로 돌아간다
 *   tries     45초를 못 넘긴 시작 횟수 (올리기 전에 하나 더한다 — 네이티브 충돌·강제 종료도 세려고)
 *   crashes   잡히지 않은 예외의 시각 (7일 안에 3번이면 거부)
 *   bad       거부된 패치 릴리즈 (자동으로 다시 받지 않는다)
 *   note      여기서 생긴 일 — 앱이 꺼내 화면·로그에 보인다 ({@link #takeNotes})
 *   slot-릴리즈/  patch.apk(리소스) · dex/classes*.dex · javares.jar · lib/*.so · files.txt(목록·크기, 맨 마지막에 씀)
 * </pre>
 */
public final class PatchBoot {
    private PatchBoot() {}

    private static final String TAG = "PTubePatch";

    /** 이 부트 코드의 API 판. 메서드를 더하면 올린다 (패치는 {@link #apiLevel} 을 보고 부를 수 있는 것만 부른다) */
    private static final int API = 1;

    /** 자바 예외는 crashes 가 잡으니 tries 는 네이티브 충돌·멈춘 시작용 뒷문이다. 시동을 금방 끈 시작까지 세므로 넉넉히 */
    private static final int MAX_TRIES = 8;
    private static final int MAX_CRASHES = 3;
    private static final long HEALTHY_MS = 45_000L;
    private static final long GOOD_MS = 30 * 60_000L;
    private static final long CRASH_WINDOW_MS = 7 * 24 * 60 * 60_000L;

    private static final String DIR_NAME = "ptube_patch";
    private static final String SLOT_HEADER = "ptube-slot 1";
    private static final Pattern RELEASE = Pattern.compile("\\d{1,6}(\\.\\d{1,12})?");

    // 프로세스 안에서 설치본 사본 ↔ 패치 사본이 나눠 쓰는 값
    private static final String P_API = "ptube.boot.api";
    private static final String P_BASE = "ptube.boot.base";
    private static final String P_HASH = "ptube.boot.hash";
    private static final String P_RUNNING = "ptube.boot.running";
    private static final String P_SLOT = "ptube.boot.slot";
    private static final String P_MAIN = "ptube.boot.main";
    private static final String P_DIR = "ptube.boot.dir";
    private static final String P_CRASHED = "ptube.boot.crashed";
    private static final String P_REJECTED = "ptube.boot.rejected";

    /** 패치 리소스 묶음. {@link #attachResources} 와 액티비티 확인이 같은 사본(PatchApp 이 부르는 쪽)에서 쓴다 */
    private static volatile ResourcesLoader resourcesLoader;

    // ---------- 프로세스 시작 (PatchFactory — 언제나 설치본의 코드) ----------

    /** 올릴 패치가 있으면 그 클래스 로더, 없으면 null. 무엇을 던져도 PatchFactory 가 기본 설치본으로 잇는다 */
    @TargetApi(Build.VERSION_CODES.R)
    static ClassLoader load(ClassLoader parent, ApplicationInfo ai) {
        System.setProperty(P_API, Integer.toString(API));
        System.setProperty(P_BASE, BuildConfig.PTUBE_RELEASE);
        System.setProperty(P_HASH, BuildConfig.PTUBE_BOOT_HASH);
        System.setProperty(P_RUNNING, "");
        System.setProperty(P_SLOT, "");
        if (Build.VERSION.SDK_INT < 30) return null; // ResourcesLoader 가 30 부터
        File dir = new File(new File(ai.dataDir, "no_backup"), DIR_NAME);
        boolean main = isMainProcess(ai);
        System.setProperty(P_DIR, dir.getPath());
        System.setProperty(P_MAIN, main ? "1" : "0");
        if (!dir.isDirectory()) return null;
        for (int i = 0; i < 3; i++) { // 거부되면 good 으로 한 번 더 — 많아야 cur·good·기본 설치본
            String rel = readLine(new File(dir, "cur"));
            if (rel == null) return null;
            if (compare(rel, BuildConfig.PTUBE_RELEASE) <= 0) { // USB 로 더 새 앱을 깔았다 → 이 패치는 낡았다
                if (main) {
                    wipe(dir);
                    noteQuiet(dir, "설치된 앱(" + BuildConfig.PTUBE_RELEASE + ")이 패치 " + rel + " 보다 새것이라 패치를 지움");
                }
                return null;
            }
            int tries = readInt(new File(dir, "tries"));
            int crashes = crashCount(new File(dir, "crashes"));
            File slotDir = slotDir(dir, rel);
            Slot slot = null;
            String why = null;
            if (tries >= MAX_TRIES) {
                why = "시작 실패 " + tries + "회";
            } else if (crashes >= MAX_CRASHES) {
                why = "오류 종료 " + crashes + "회";
            } else if ((slot = Slot.read(slotDir, rel)) == null) {
                why = "패치 파일이 없거나 손상됨";
            } else if (!BuildConfig.PTUBE_BOOT_HASH.equals(slot.boot)) {
                why = "설치본과 부트 코드가 다름";
            }
            if (why != null) {
                if (!main) return null; // 판정은 주 프로세스만 한다
                reject(dir, rel, why);
                continue;
            }
            if (main) {
                try {
                    writeText(new File(dir, "tries"), Integer.toString(tries + 1));
                } catch (IOException e) {
                    noteQuiet(dir, "시작 횟수를 적지 못해 기본 설치본으로 시작: " + e);
                    return null; // 세지 못하면 고장 난 패치에서 못 빠져나온다
                }
            }
            ClassLoader loader = new DelegateLastClassLoader(slot.dexPath(slotDir), libraryPath(slotDir, ai), parent);
            System.setProperty(P_RUNNING, rel);
            System.setProperty(P_SLOT, slotDir.getPath());
            if (main) watchCrashes();
            Log.i(TAG, "패치 " + rel + " 로 시작 (설치본 " + BuildConfig.PTUBE_RELEASE + ", 시작 " + (tries + 1) + "회째)");
            return loader;
        }
        return null;
    }

    /** load 가 던졌을 때 (PatchFactory): 기본 설치본으로 시작한다고 적는다 */
    static void loadFailed(ApplicationInfo ai, Throwable t) {
        System.setProperty(P_RUNNING, "");
        System.setProperty(P_SLOT, "");
        noteQuiet(new File(new File(ai.dataDir, "no_backup"), DIR_NAME), "패치 불러오기 실패, 기본 설치본으로 시작: " + t);
    }

    /** 앱·구성요소를 만들지 못했거나 리소스를 붙이지 못했다: 패치가 고장 났으니 바로 거부한다 (프로세스는 곧 죽는다) */
    static void onStartFailure(Throwable t) {
        String rel = runningRelease();
        File dir = stateDirFromProperty();
        if (rel.isEmpty() || dir == null || !isMain()) return;
        System.setProperty(P_REJECTED, "1");
        reject(dir, rel, "시작 실패: " + firstLines(t));
    }

    /** 패치의 리소스·assets 를 붙인다 (PatchApp.attachBaseContext). 실패하면 코드만 새것이라 어차피 못 돈다 → 거부하고 죽는다 */
    @TargetApi(Build.VERSION_CODES.R)
    static void attachResources(Context base) {
        String slot = System.getProperty(P_SLOT, "");
        if (slot.isEmpty() || Build.VERSION.SDK_INT < 30) return;
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(slot, "patch.apk"), ParcelFileDescriptor.MODE_READ_ONLY)) {
            ResourcesLoader loader = new ResourcesLoader();
            loader.addProvider(ResourcesProvider.loadFromApk(fd));
            base.getResources().addLoaders(loader);
            resourcesLoader = loader;
        } catch (Throwable t) {
            onStartFailure(t);
            throw new RuntimeException("패치 리소스를 붙이지 못함", t);
        }
    }

    /** Application.onCreate 뒤 (PatchApp): 액티비티 리소스 확인 · 살아남았는지 재기 · 바깥 예외 처리기 */
    @TargetApi(Build.VERSION_CODES.R)
    static void onAppCreated(Application app) {
        if (runningRelease().isEmpty()) return;
        final ResourcesLoader loader = resourcesLoader;
        if (loader != null) app.registerActivityLifecycleCallbacks(new ResourcesGuard(loader));
        if (!isMain()) return;
        startHealthTimers();
        // 앱의 예외 처리기는 처리 뒤 프로세스를 끝내며 앞 처리기를 부르지 않는다 → onCreate 가 끝난 뒤 그 바깥을 한 번 더 감싼다
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { watchCrashes(); }
        });
    }

    /** 앱 리소스에 붙인 묶음은 보통 액티비티에도 이어지지만, 판마다 다를 수 있어 만들기 직전에 확인한다 */
    @TargetApi(Build.VERSION_CODES.R)
    private static final class ResourcesGuard implements Application.ActivityLifecycleCallbacks {
        private final ResourcesLoader loader;

        ResourcesGuard(ResourcesLoader loader) { this.loader = loader; }

        @Override public void onActivityPreCreated(Activity activity, Bundle savedInstanceState) {
            activity.getResources().addLoaders(loader); // 이미 있으면 그대로 둔다 (Resources.addLoaders 규약)
        }

        @Override public void onActivityCreated(Activity activity, Bundle savedInstanceState) { }
        @Override public void onActivityStarted(Activity activity) { }
        @Override public void onActivityResumed(Activity activity) { }
        @Override public void onActivityPaused(Activity activity) { }
        @Override public void onActivityStopped(Activity activity) { }
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) { }
        @Override public void onActivityDestroyed(Activity activity) { }
    }

    /** 45초 살면 시작 실패 횟수를 지우고, 30분 살면 돌아갈 곳(good)으로 삼는다 */
    private static void startHealthTimers() {
        final String rel = runningRelease();
        final File dir = stateDirFromProperty();
        if (rel.isEmpty() || dir == null) return;
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() { new File(dir, "tries").delete(); }
        }, HEALTHY_MS);
        h.postDelayed(new Runnable() {
            @Override public void run() {
                // 그 사이 거부됐거나 [기본 버전으로]를 눌렀으면 돌아갈 곳으로 남기지 않는다. 더 새 판이 대기 중인 것은 괜찮다
                if ("1".equals(System.getProperty(P_REJECTED))) return;
                String cur = readLine(new File(dir, "cur"));
                if (cur == null || compare(cur, rel) < 0) return;
                try { writeText(new File(dir, "good"), rel); } catch (IOException ignored) { }
            }
        }, GOOD_MS);
    }

    private static void watchCrashes() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                onUncaughtException(e);
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    @TargetApi(Build.VERSION_CODES.R)
    private static boolean isMainProcess(ApplicationInfo ai) {
        String name = Application.getProcessName();
        String main = ai.processName != null ? ai.processName : ai.packageName;
        return name == null || name.equals(main);
    }

    private static boolean isMain() { return "1".equals(System.getProperty(P_MAIN)); }

    /** 패치가 넣은 .so → 설치본이 풀어 둔 .so → 설치본 APK 안 (풀지 않는 설치일 때) */
    private static String libraryPath(File slotDir, ApplicationInfo ai) {
        StringBuilder sb = new StringBuilder();
        File lib = new File(slotDir, "lib");
        if (lib.isDirectory()) sb.append(lib.getPath());
        appendPath(sb, ai.nativeLibraryDir);
        String abi = abiOf(ai.nativeLibraryDir);
        if (abi != null && ai.sourceDir != null) appendPath(sb, ai.sourceDir + "!/lib/" + abi);
        return sb.toString();
    }

    private static void appendPath(StringBuilder sb, String path) {
        if (path == null || path.isEmpty()) return;
        if (sb.length() > 0) sb.append(File.pathSeparatorChar);
        sb.append(path);
    }

    /** nativeLibraryDir 끝의 명령어 집합 이름(arm64…)을 APK 안의 폴더 이름(arm64-v8a…)으로 */
    public static String abiOf(String nativeLibraryDir) {
        if (nativeLibraryDir == null) return null;
        switch (new File(nativeLibraryDir).getName()) {
            case "arm64": return "arm64-v8a";
            case "arm": return "armeabi-v7a";
            case "x86_64": return "x86_64";
            case "x86": return "x86";
            default: return null;
        }
    }

    // ---------- 앱 코드가 쓰는 것 (모든 패치가 부르므로 이름·인자를 바꾸지 말 것) ----------

    /** 설치본 부트 코드의 API 판 */
    public static int apiLevel() { return parseInt(System.getProperty(P_API, Integer.toString(API))); }

    /** 설치본의 릴리즈 번호 (개발 빌드는 빈 글자) */
    public static String baseRelease() { return System.getProperty(P_BASE, BuildConfig.PTUBE_RELEASE); }

    /** 설치본 부트 코드의 해시 — 패치는 이 값과 같은 boot 로 빌드된 것만 받는다 */
    public static String bootHash() { return System.getProperty(P_HASH, BuildConfig.PTUBE_BOOT_HASH); }

    /** 지금 프로세스가 돌리는 패치 릴리즈. 빈 글자 = 기본 설치본 */
    public static String runningRelease() { return System.getProperty(P_RUNNING, ""); }

    /** 다음 시작 때 올릴 패치 릴리즈. 빈 글자 = 없음(기본 설치본) */
    public static String pendingRelease(Context c) {
        String rel = readLine(new File(dir(c), "cur"));
        return rel == null ? "" : rel;
    }

    /** 새 패치를 풀 빈 폴더. 지금 도는 판의 폴더는 줄 수 없다 */
    public static File newSlotDir(Context c, String release) throws IOException {
        if (!isRelease(release)) throw new IOException("릴리즈 번호가 이상함: " + release);
        if (release.equals(runningRelease())) throw new IOException("지금 도는 판이라 덮을 수 없음: " + release);
        File d = ensureDir(c);
        // 같은 판을 다시 받는 중이면 먼저 내려놓는다 — 풀다 끊기면 cur 가 반쯤 지운 폴더를 가리켜 그 판이 '거부됨'으로 남는다
        if (release.equals(pendingRelease(c))) new File(d, "cur").delete();
        File slot = slotDir(d, release);
        deleteTree(slot);
        if (!slot.mkdirs()) throw new IOException("폴더를 만들지 못함: " + slot);
        return slot;
    }

    /** 다 푼 폴더를 읽기 전용으로 바꾸고 목록(files.txt)을 쓴다. {@link #activate} 전에 부른다 */
    public static void sealSlot(File slot, String release, String bootHash) throws IOException {
        List<String> files = new ArrayList<>();
        collect(slot, "", files);
        Collections.sort(files);
        StringBuilder sb = new StringBuilder(SLOT_HEADER).append("\nrelease ").append(release).append("\nboot ").append(bootHash).append('\n');
        for (String rel : files) {
            File f = new File(slot, rel);
            if (!f.setReadOnly()) throw new IOException("읽기 전용으로 바꾸지 못함: " + rel); // Android 14+ 는 쓸 수 있는 dex 를 거부한다
            sb.append("f ").append(rel).append(' ').append(f.length()).append('\n');
        }
        File index = new File(slot, "files.txt");
        writeText(index, sb.toString());
        index.setReadOnly();
    }

    /** 다음 시작부터 이 패치를 올린다. 폴더가 온전하지 않거나 설치본보다 새것이 아니면 던진다. 시작 실패 횟수는 새로 센다 */
    public static void activate(Context c, String release) throws IOException {
        File d = ensureDir(c);
        if (compare(release, baseRelease()) <= 0) throw new IOException("설치본보다 새 판이 아님: " + release);
        Slot slot = Slot.read(slotDir(d, release), release);
        if (slot == null) throw new IOException("패치 폴더가 온전하지 않음: " + release);
        if (!slot.boot.equals(bootHash())) throw new IOException("설치본과 부트 코드가 다름");
        new File(d, "tries").delete();
        new File(d, "crashes").delete();
        writeText(new File(d, "cur"), release);
    }

    /** 다음 시작부터 기본 설치본으로 (사용자가 [기본 버전으로]). 패치 폴더는 {@link #prune} 이 지운다 */
    public static void deactivate(Context c) {
        File d = dir(c);
        new File(d, "cur").delete();
        new File(d, "good").delete();
        new File(d, "tries").delete();
        new File(d, "crashes").delete();
    }

    /** 실패해서 거부된 판인가 — 자동으로 다시 받지 않는다 */
    public static boolean isRejected(Context c, String release) { return isBadIn(dir(c), release); }

    /** 거부 기록을 지운다 — 사용자가 다시 시도할 때. 정말 고장 난 판이면 안전장치가 또 되돌린다 */
    public static void clearRejected(Context c) { new File(dir(c), "bad").delete(); }

    /** 앱이 지금 도는 패치가 고장 났다고 판단했을 때: 거부하고 다음 시작부터 직전 정상 판(없으면 기본 설치본)으로 */
    public static void rejectRunning(Context c, String why) {
        String rel = runningRelease();
        if (rel.isEmpty()) return;
        System.setProperty(P_REJECTED, "1");
        reject(dir(c), rel, why); // 패치가 돌고 있으면 폴더는 있다
    }

    /** 안 쓰는 패치 폴더를 지운다 (지금 도는 것 · 다음에 올릴 것 · 돌아갈 곳은 남긴다) */
    public static void prune(Context c) {
        File d = dir(c);
        File[] fs = d.listFiles();
        if (fs == null) return;
        String running = runningRelease();
        String next = pendingRelease(c);
        String good = readLine(new File(d, "good"));
        for (File f : fs) {
            String n = f.getName();
            if (!n.startsWith("slot-")) continue;
            String rel = n.substring(5);
            if (rel.equals(running) || rel.equals(next) || rel.equals(good)) continue;
            deleteTree(f);
        }
    }

    /** 여기서 생긴 일을 꺼낸다 (꺼내면 지워진다) */
    public static String takeNotes(Context c) {
        File f = new File(dir(c), "note");
        String s = readText(f, 16 * 1024);
        f.delete();
        return s == null ? "" : s;
    }

    /** 잡히지 않은 예외 — 앱의 예외 처리기도 부른다. 한 프로세스에서 한 번만 센다 */
    public static void onUncaughtException(Throwable e) {
        String rel = runningRelease();
        File dir = stateDirFromProperty();
        if (rel.isEmpty() || dir == null || !isMain()) return;
        synchronized (PatchBoot.class) {
            if ("1".equals(System.getProperty(P_CRASHED))) return;
            System.setProperty(P_CRASHED, "1");
        }
        try {
            appendText(new File(dir, "crashes"), System.currentTimeMillis() + "\n");
            note(dir, "패치 " + rel + " 오류 종료: " + firstLines(e));
        } catch (Throwable ignored) {
            // 죽어 가는 중이다 — 못 적으면 tries 가 센다
        }
    }

    // ---------- 판정 ----------

    private static void reject(File dir, String rel, String why) {
        try {
            appendText(new File(dir, "bad"), rel + "\n");
            new File(dir, "tries").delete();
            new File(dir, "crashes").delete();
            String good = readLine(new File(dir, "good"));
            if (good != null && !good.equals(rel) && compare(good, baseRelease()) > 0 && !isBadIn(dir, good)
                && Slot.read(slotDir(dir, good), good) != null) {
                writeText(new File(dir, "cur"), good);
                note(dir, "패치 " + rel + " 거부 (" + why + ") → 전에 잘 돌던 " + good + " 로 돌아감");
            } else {
                new File(dir, "good").delete();
                new File(dir, "cur").delete();
                note(dir, "패치 " + rel + " 거부 (" + why + ") → 기본 설치본으로 돌아감");
            }
            Log.w(TAG, "패치 " + rel + " 거부: " + why);
        } catch (Throwable ignored) {
            // 상태 파일을 못 쓰면 다음 시작이 tries 로 다시 판정한다
        }
    }

    private static boolean isBadIn(File dir, String rel) {
        String s = readText(new File(dir, "bad"), 16 * 1024);
        if (s == null || rel == null || rel.isEmpty()) return false;
        for (String line : s.split("\n")) if (line.trim().equals(rel)) return true;
        return false;
    }

    /** 최근 7일 안의 예외 횟수. 헤드유닛 시계가 틀어져 미래 시각이 된 줄도 친다 */
    private static int crashCount(File f) {
        String s = readText(f, 16 * 1024);
        if (s == null) return 0;
        long now = System.currentTimeMillis();
        int n = 0;
        for (String line : s.split("\n")) {
            try {
                if (now - Long.parseLong(line.trim()) < CRASH_WINDOW_MS) n++;
            } catch (NumberFormatException ignored) {
                // 쓰다 끊긴 줄
            }
        }
        return n;
    }

    /** 릴리즈 번호를 소수로 비교한다 (v0.18 > v0.171). 번호가 아니면 0 */
    static int compare(String a, String b) { return toNumber(a).compareTo(toNumber(b)); }

    private static BigDecimal toNumber(String s) {
        if (!isRelease(s)) return BigDecimal.ZERO;
        return new BigDecimal(s);
    }

    private static boolean isRelease(String s) { return s != null && RELEASE.matcher(s).matches(); }

    // ---------- 패치 폴더 ----------

    /** files.txt 로 확인한 패치 폴더 */
    static final class Slot {
        final String boot;
        final List<String> dex = new ArrayList<>();
        boolean javaResources;

        private Slot(String boot) { this.boot = boot; }

        /** 목록의 파일이 전부 같은 크기로, 읽기 전용으로 있으면 그 폴더. 아니면 null */
        static Slot read(File slotDir, String release) {
            String text = readText(new File(slotDir, "files.txt"), 256 * 1024);
            if (text == null) return null;
            String[] lines = text.split("\n");
            if (lines.length < 4 || !lines[0].equals(SLOT_HEADER) || !lines[1].equals("release " + release) || !lines[2].startsWith("boot ")) return null;
            Slot slot = new Slot(lines[2].substring(5));
            boolean apk = false;
            for (int i = 3; i < lines.length; i++) {
                if (lines[i].isEmpty()) continue;
                String[] p = lines[i].split(" ");
                if (p.length != 3 || !p[0].equals("f") || !safeName(p[1])) return null;
                File f = new File(slotDir, p[1]);
                if (!f.isFile() || f.length() != parseLong(p[2]) || f.canWrite()) return null;
                if (p[1].equals("patch.apk")) apk = true;
                else if (p[1].equals("javares.jar")) slot.javaResources = true;
                else if (p[1].startsWith("dex/") && dexIndex(p[1].substring(4)) > 0) slot.dex.add(p[1]);
            }
            if (!apk || !slot.dex.contains("dex/classes.dex")) return null;
            Collections.sort(slot.dex, new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    return Integer.compare(dexIndex(a.substring(4)), dexIndex(b.substring(4)));
                }
            });
            return slot;
        }

        /** classes.dex, classes2.dex … 순서 (안드로이드가 APK 를 읽는 순서와 같게) + Java 리소스 묶음 */
        String dexPath(File slotDir) {
            StringBuilder sb = new StringBuilder();
            for (String d : dex) appendPath(sb, new File(slotDir, d).getPath());
            if (javaResources) appendPath(sb, new File(slotDir, "javares.jar").getPath());
            return sb.toString();
        }
    }

    /** classes.dex = 1, classesN.dex = N, 그 밖 = 0 */
    static int dexIndex(String name) {
        if (name.equals("classes.dex")) return 1;
        if (!name.startsWith("classes") || !name.endsWith(".dex")) return 0;
        int n = parseInt(name.substring(7, name.length() - 4));
        return n >= 2 ? n : 0;
    }

    private static boolean safeName(String rel) {
        return !rel.isEmpty() && !rel.startsWith("/") && !rel.contains("..") && !rel.contains("\\");
    }

    private static File slotDir(File dir, String release) { return new File(dir, "slot-" + release); }

    private static void collect(File dir, String prefix, List<String> out) throws IOException {
        File[] fs = dir.listFiles();
        if (fs == null) throw new IOException("폴더를 읽지 못함: " + dir);
        for (File f : fs) {
            String rel = prefix + f.getName();
            if (rel.equals("files.txt")) continue;
            if (f.isDirectory()) {
                collect(f, rel + "/", out);
            } else {
                if (rel.contains(" ") || rel.contains("\n") || !safeName(rel)) throw new IOException("쓸 수 없는 파일 이름: " + rel);
                out.add(rel);
            }
        }
    }

    private static void wipe(File dir) {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) if (!f.getName().equals("note")) deleteTree(f);
    }

    private static void deleteTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        if (!f.delete() && f.exists()) {
            f.setWritable(true); // 읽기 전용 파일을 못 지우는 파일 시스템용 (안드로이드는 폴더 권한만 본다)
            f.delete();
        }
    }

    // ---------- 파일 ----------

    /** 상태 폴더. 읽기만 할 때는 만들지 않는다 — 폴더가 없으면 시작 판정이 파일을 하나도 읽지 않고 끝난다 */
    private static File dir(Context c) { return new File(c.getNoBackupFilesDir(), DIR_NAME); }

    private static File ensureDir(Context c) throws IOException {
        File d = dir(c);
        if (!d.isDirectory() && !d.mkdirs()) throw new IOException("폴더를 만들지 못함: " + d);
        return d;
    }

    private static File stateDirFromProperty() {
        String p = System.getProperty(P_DIR, "");
        return p.isEmpty() ? null : new File(p);
    }

    private static void noteQuiet(File dir, String msg) {
        try {
            dir.mkdirs();
            note(dir, msg);
        } catch (Throwable ignored) {
            // 적지 못해도 시작은 해야 한다
        }
        Log.w(TAG, msg);
    }

    private static void note(File dir, String msg) throws IOException {
        File f = new File(dir, "note");
        if (f.length() > 8000) return; // 무한 재시작에서 끝없이 자라지 않게
        appendText(f, System.currentTimeMillis() + " " + msg.replace('\n', ' ') + "\n");
    }

    private static String firstLines(Throwable e) {
        StringBuilder sb = new StringBuilder(String.valueOf(e));
        StackTraceElement[] st = e.getStackTrace();
        for (int i = 0; i < st.length && i < 4; i++) sb.append(" @").append(st[i]);
        return sb.length() > 400 ? sb.substring(0, 400) : sb.toString();
    }

    private static String readLine(File f) {
        String s = readText(f, 256);
        if (s == null) return null;
        s = s.trim();
        return isRelease(s) ? s : null;
    }

    private static int readInt(File f) {
        String s = readText(f, 64);
        return s == null ? 0 : parseInt(s.trim());
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 0; }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return -1L; }
    }

    private static String readText(File f, int max) {
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), max)];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r < 0) break;
                n += r;
            }
            return new String(b, 0, n, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeText(File f, String s) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void appendText(File f, String s) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }
}
