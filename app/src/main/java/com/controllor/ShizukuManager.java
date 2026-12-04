package com.tether.controller;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * Shizuku 执行通道。
 *
 * 说明：Shizuku 并不存在名为 "shell" 的系统服务（老版本通过反射 getSystemService("shell")
 * 永远拿不到 binder，这也是之前“有权限却执行不了命令”的根因）。
 * Shizuku 13.x 将 newProcess 设为 private，这里用反射调用以 shell(uid 2000) 身份启动子进程。
 */
public class ShizukuManager {
    private static final String TAG = "ShizukuManager";
    private static final int PERMISSION_REQUEST_CODE = 1000;
    private static final long COMMAND_TIMEOUT_SECONDS = 5;

    private static boolean isInitialized = false;
    private static Context appContext;

    private static Shizuku.OnBinderReceivedListener binderReceivedListener = null;
    private static Shizuku.OnBinderDeadListener binderDeadListener = null;
    private static Shizuku.OnRequestPermissionResultListener requestPermissionResultListener = null;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    // ==================== 初始化 ====================
    public static void init(Context context) {
        appContext = context.getApplicationContext();
        if (isInitialized) return;

        try {
            binderReceivedListener = () -> Log.d(TAG, "Shizuku binder 已连接");
            binderDeadListener = () -> Log.d(TAG, "Shizuku binder 已断开");

            requestPermissionResultListener = (requestCode, grantResult) -> {
                if (requestCode == PERMISSION_REQUEST_CODE) {
                    boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
                    Log.d(TAG, granted ? "Shizuku 权限已授予" : "Shizuku 权限被拒绝");
                }
            };

            Shizuku.addBinderReceivedListener(binderReceivedListener);
            Shizuku.addBinderDeadListener(binderDeadListener);
            Shizuku.addRequestPermissionResultListener(requestPermissionResultListener);

            isInitialized = true;
            Log.d(TAG, "Shizuku 初始化完成");
        } catch (Throwable e) {
            Log.e(TAG, "Shizuku 初始化失败（可能未安装 Shizuku）", e);
            isInitialized = false;
        }
    }

    public static void destroy() {
        try {
            if (binderReceivedListener != null) {
                Shizuku.removeBinderReceivedListener(binderReceivedListener);
            }
            if (binderDeadListener != null) {
                Shizuku.removeBinderDeadListener(binderDeadListener);
            }
            if (requestPermissionResultListener != null) {
                Shizuku.removeRequestPermissionResultListener(requestPermissionResultListener);
            }
        } catch (Throwable ignored) {
        }
        binderReceivedListener = null;
        binderDeadListener = null;
        requestPermissionResultListener = null;
        isInitialized = false;
    }

    // ==================== 执行命令 ====================
    public static String executeCommand(String command) {
        if (command == null || command.isEmpty()) return "";
        if (!canUseHighPrivilege()) {
            Log.w(TAG, "Shizuku 不可用或未授权，跳过");
            return "";
        }

        Process process = null;
        try {
            process = newProcess(new String[]{"sh", "-c", command});
            String stdout = readAll(process.getInputStream());
            String stderr = readAll(process.getErrorStream());

            boolean finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                Log.w(TAG, "命令执行超时: " + command);
            }
            if (!stderr.isEmpty()) {
                Log.d(TAG, "stderr: " + stderr.trim());
            }
            return stdout.trim();
        } catch (Throwable e) {
            Log.e(TAG, "Shizuku 执行失败: " + command, e);
            return "";
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Shizuku 13.x 把 newProcess 声明为 private（仅内部使用），
     * 这里通过反射调用，避免依赖不存在的公开 API。
     */
    private static ShizukuRemoteProcess newProcess(String[] command) throws Exception {
        java.lang.reflect.Method method = Shizuku.class.getDeclaredMethod(
                "newProcess", String[].class, String[].class, String.class);
        method.setAccessible(true);
        try {
            return (ShizukuRemoteProcess) method.invoke(null, command, null, null);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw cause instanceof Exception ? (Exception) cause : e;
        }
    }

    private static String readAll(InputStream input) {
        if (input == null) return "";
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line).append('\n');
            }
        } catch (IOException e) {
            Log.w(TAG, "读取输出失败: " + e.getMessage());
        }
        return builder.toString();
    }

    // ==================== 状态 ====================
    public static boolean isAvailable() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean canUseHighPrivilege() {
        try {
            return isAvailable() && isGranted() && !Shizuku.isPreV11();
        } catch (Throwable e) {
            return false;
        }
    }

    /** 兼容旧调用：现在“就绪”等价于“可执行命令”。 */
    public static boolean isShellServiceReady() {
        return canUseHighPrivilege();
    }

    public static String getStatus() {
        return "Shizuku: " + (isAvailable() ? "可用" : "未启动")
                + " | 权限: " + (isGranted() ? "已授权" : "未授权");
    }

    // ==================== 权限请求 ====================
    public static void requestPermission(OnResultCallback callback) {
        try {
            if (!isAvailable() || Shizuku.isPreV11()) {
                if (callback != null) callback.onResult(false);
                return;
            }
            if (isGranted()) {
                if (callback != null) callback.onResult(true);
                return;
            }

            final Shizuku.OnRequestPermissionResultListener listener = (requestCode, grantResult) -> {
                if (requestCode != PERMISSION_REQUEST_CODE) return;
                boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
                if (callback != null) callback.onResult(granted);
            };
            Shizuku.addRequestPermissionResultListener(listener);
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE);
            // Shizuku 13 起支持一次性监听，这里延迟移除避免泄漏
            mainHandler.postDelayed(() -> {
                try {
                    Shizuku.removeRequestPermissionResultListener(listener);
                } catch (Throwable ignored) {
                }
            }, 60_000);
        } catch (Throwable e) {
            Log.e(TAG, "请求权限失败", e);
            if (callback != null) callback.onResult(false);
        }
    }

    // ==================== 工具方法（纯 Java 实现，不依赖 shell 命令） ====================
    public static boolean pingHost(String ip) {
        return probePort(ip, Protocol.TCP_PORT, 400);
    }

    public static boolean checkPort(String ip, int port) {
        return probePort(ip, port, 400);
    }

    private static boolean probePort(String ip, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public interface OnResultCallback {
        void onResult(boolean granted);
    }
}