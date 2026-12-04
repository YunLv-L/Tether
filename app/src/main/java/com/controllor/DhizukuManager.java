package com.tether.controller;

import android.content.Context;
import android.util.Log;

import com.rosan.dhizuku.api.Dhizuku;
import com.rosan.dhizuku.api.DhizukuRemoteProcess;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Dhizuku 执行通道（设备所有者模式）。
 *
 * 注意：stdout / stderr 必须并发读取，否则管道缓冲写满后会阻塞子进程并触发超时。
 */
public class DhizukuManager {
    private static final String TAG = "DhizukuManager";
    private static final long TIMEOUT_SECONDS = 5;

    private static boolean isAvailable = false;
    private static boolean isPermissionGranted = false;

    public static boolean init(Context context) {
        try {
            isAvailable = Dhizuku.init(context.getApplicationContext());
            isPermissionGranted = isAvailable && Dhizuku.isPermissionGranted();
            Log.d(TAG, "Dhizuku 可用=" + isAvailable + "，权限=" + isPermissionGranted);
            return isAvailable;
        } catch (Throwable e) {
            Log.w(TAG, "Dhizuku 初始化失败（未安装或被禁用）: " + e.getMessage());
            isAvailable = false;
            isPermissionGranted = false;
            return false;
        }
    }

    public static boolean isAvailable() {
        return isAvailable;
    }

    public static boolean isPermissionGranted() {
        return isAvailable && isPermissionGranted;
    }

    public static String executeCommand(String command) {
        if (!isPermissionGranted()) {
            Log.w(TAG, "Dhizuku 不可用或未授权");
            return "";
        }
        if (command == null || command.isEmpty()) return "";

        DhizukuRemoteProcess process = null;
        try {
            process = Dhizuku.newProcess(new String[]{"sh", "-c", command}, null, null);

            final InputStream stdout = process.getInputStream();
            final InputStream stderr = process.getErrorStream();
            final StringBuilder out = new StringBuilder();
            final StringBuilder err = new StringBuilder();

            Thread outReader = new Thread(() -> readInto(stdout, out), "dhizuku-out");
            Thread errReader = new Thread(() -> readInto(stderr, err), "dhizuku-err");
            outReader.start();
            errReader.start();

            boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                Log.w(TAG, "Dhizuku 执行超时: " + command);
            }
            outReader.join(500);
            errReader.join(500);

            if (err.length() > 0) {
                Log.d(TAG, "stderr: " + err.toString().trim());
            }
            return out.toString().trim();
        } catch (Throwable e) {
            Log.e(TAG, "Dhizuku 执行失败: " + command, e);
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

    private static void readInto(InputStream input, StringBuilder target) {
        if (input == null) return;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (target) {
                    target.append(line).append('\n');
                }
            }
        } catch (Exception ignored) {
        }
    }

    public static String getStatus() {
        return "Dhizuku: " + (isAvailable ? "可用" : "不可用")
                + " | 权限: " + (isPermissionGranted ? "已授权" : "未授权");
    }
}