package com.winlator.core;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashSet;

/**
 * 资源读取统一入口：**模块目录优先，APK 内 assets 兜底**。
 *
 * 以前引擎相关的大文件（rootfs.tzst、box64、wincomponents、dxwrapper、graphics_driver）
 * 只能跟着 APK 一起发，用户每版都要重下 160MB。现在这些文件走 "engine 模块"：
 * 下载到 files/modules/engine/ 下，读取时先看这里，没有才回落到 assets。
 * 这样引擎更新只需下改动的文件，且不需要重装 APK。
 */
public final class AssetSource {
    /** 引擎模块名（服务端 module 参数） */
    public static final String MODULE_ENGINE = "engine";

    private AssetSource() {}

    /** 模块根目录：/data/user/0/<pkg>/files/modules/engine */
    public static File moduleRoot(Context context) {
        return new File(context.getFilesDir(), "modules/" + MODULE_ENGINE);
    }

    /**
     * 游戏模块根目录：/data/user/0/<pkg>/files/modules/game
     * 游戏本体（约 419.7 MB）不放 APK，走云端下发，改了哪个文件就只更新哪个。
     */
    public static File gameModuleRoot(Context context) {
        return new File(context.getFilesDir(), "modules/game");
    }

    /** 模块内的某个文件；不存在时返回不存在的 File */
    public static File moduleFile(Context context, String name) {
        return new File(moduleRoot(context), name);
    }

    /** 打开资源：模块有就用模块，否则用 assets */
    public static InputStream open(Context context, String name) throws IOException {
        File f = moduleFile(context, name);
        if (f.isFile()) return new BufferedInputStream(new FileInputStream(f));
        return context.getAssets().open(name);
    }

    /** 资源大小（优先模块） */
    public static long size(Context context, String name) {
        File f = moduleFile(context, name);
        if (f.isFile()) return f.length();
        try (InputStream in = context.getAssets().open(name)) {
            return in.available();
        }
        catch (IOException e) {
            return 0;
        }
    }

    /** 列目录：模块目录与 assets 合并（同名以模块为准） */
    public static String[] list(Context context, String dir) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        File[] kids = moduleFile(context, dir).listFiles();
        if (kids != null) {
            for (File k : kids) names.add(k.getName());
        }
        try {
            String[] fromAssets = context.getAssets().list(dir);
            if (fromAssets != null) Collections.addAll(names, fromAssets);
        }
        catch (IOException ignored) {}
        return names.toArray(new String[0]);
    }

    /** 是否是目录（模块或 assets 任一存在即可） */
    public static boolean isDirectory(Context context, String dir) {
        if (moduleFile(context, dir).isDirectory()) return true;
        try {
            String[] fromAssets = context.getAssets().list(dir);
            return fromAssets != null && fromAssets.length > 0;
        }
        catch (IOException e) {
            return false;
        }
    }

    /** 该资源是否已经由模块提供（用于日志/诊断） */
    public static boolean fromModule(Context context, String name) {
        return moduleFile(context, name).isFile();
    }
}