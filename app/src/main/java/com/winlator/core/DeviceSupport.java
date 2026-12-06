package com.winlator.core;

import android.content.Context;
import android.os.Build;

import com.winlator.container.DXWrappers;
import com.winlator.container.GraphicsDrivers;

/**
 * 机型兼容判断。
 *
 * 目前只有一条规则：华为系（Kirin / Maleoon / Mali）不能走 Adreno 那套图形栈。
 *
 * 依据来自真机日志（华为 ADY-AL10 / Kirin9010E / Android 12）：
 * <pre>
 * MESA: error: ZINK: vkCreateDevice failed (VK_ERROR_EXTENSION_NOT_PRESENT)
 * X connection to ... broken
 * guest 进程退出, status=137
 * </pre>
 * Turnip 和 Vortek 都是给高通 Adreno 写的 Vulkan 驱动，在 MALI/Maleoon 上
 * zink 建不出 Vulkan device，GL 就没有了，游戏连窗口都开不出来。
 *
 * 降级目标必须是 gladio，不能是 virgl：wine 的 opengl32 经 box64 桥接时要
 * 加载 libEGL.so.1，而只有 gladio 包里带这份 EGL→GLX shim（见
 * XServerDisplayActivity.graphicsDriverFilesMissing 的注释）。virgl 只解压
 * libGL.so.1.7.0，缺 libEGL，真机上表现为：
 * <pre>
 * [guest] BOX64 Error initializing native libEGL.so.1
 *         (libEGL.so.1: cannot open shared object file: No such file or directory)
 * </pre>
 * 进程不再秒退，但 GL 起不来，画面出不来。
 *
 * 判断条件里带了「不是 Adreno」这一层：荣耀有骁龙机型，那些不该被降级。
 */
public final class DeviceSupport {

    private DeviceSupport() {}

    private static String low(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    /** 厂商或品牌属于华为 / 荣耀 */
    public static boolean isHuawei() {
        String m = low(Build.MANUFACTURER);
        String b = low(Build.BRAND);
        return m.contains("huawei") || m.contains("honor")
                || b.contains("huawei") || b.contains("honor");
    }

    /** 需要把图形栈降到 OpenGL：华为系，且不是 Adreno GPU */
    public static boolean needsOpenGLFallback(Context context) {
        if (!isHuawei()) return false;
        try {
            return GPUHelper.getAdrenoModelId(context) <= 0;
        }
        catch (Throwable t) {
            return true;   // 查不出来就按需要处理，宁可降级也别起不来
        }
    }

    // ---------------------------------------------------------------- A / B 路线

    /**
     * 两条显卡路线。
     *
     * A_VULKAN：Adreno / 骁龙 / 一切非华为 → vortek + zink，DX 走 DXVK。
     *           zink 把桌面 OpenGL 翻成 Vulkan，固定管线语义完整，贴图正确。
     *
     * B_OPENGL：华为 Kirin / Mali / Maleoon → vortek + gladio，DX 走 wined3d。
     *           Mali 上建不出 Vulkan device，zink 直接 VK_ERROR_EXTENSION_NOT_PRESENT，
     *           只能用原生 GLES；代价是 gladio 翻译固定管线时纹理坐标会错位。
     *
     * 判断只依据 GPU 是否 Adreno：荣耀也有骁龙机型，那些该走 A。
     */
    public enum Route { A_VULKAN, B_OPENGL }

    public static Route route(Context context) {
        if (isHuawei()) {
            try {
                if (GPUHelper.getAdrenoModelId(context) <= 0) return Route.B_OPENGL;
            }
            catch (Throwable t) {
                return Route.B_OPENGL;
            }
        }
        return Route.A_VULKAN;
    }

    public static String driverFor(Route route) {
        return route == Route.B_OPENGL
                ? GraphicsDrivers.VORTEK + "," + GraphicsDrivers.GLADIO
                : GraphicsDrivers.VORTEK + "," + GraphicsDrivers.ZINK;
    }

    public static String dxwrapperFor(Route route) {
        return route == Route.B_OPENGL ? DXWrappers.WINED3D : DXWrappers.DXVK;
    }

    public static String describe(Route route) {
        return route == Route.B_OPENGL
                ? "B 路线（非 Adreno → gladio + wined3d）"
                : "A 路线（Adreno → zink + dxvk）";
    }

    /**
     * GL 驱动降级。
     * zink 要 Vulkan device，华为上建不出来 → 换成 gladio（自带 libEGL）。
     * 只写了 Vulkan 驱动（turnip / vortek）的配置，补一个可用的 gladio。
     */
    public static String fixGraphicsDriver(String graphicsDriver) {
        if (graphicsDriver == null || graphicsDriver.isEmpty()) {
            return GraphicsDrivers.VORTEK + "," + GraphicsDrivers.GLADIO;
        }

        String[] parts = graphicsDriver.split(",");
        boolean changed = false;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].equalsIgnoreCase(GraphicsDrivers.ZINK)
                    || parts[i].equalsIgnoreCase(GraphicsDrivers.VIRGL)) {
                parts[i] = GraphicsDrivers.GLADIO;
                changed = true;
            }
        }
        if (changed) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(parts[i]);
            }
            return sb.toString();
        }

        // 没写 GL 侧（只有 turnip / vortek）时补上 gladio
        if (GraphicsDrivers.isVulkanDriver(graphicsDriver)) {
            return graphicsDriver + "," + GraphicsDrivers.GLADIO;
        }
        return graphicsDriver;
    }

    /** DX 包装降级：dxvk / vkd3d 都要 Vulkan，一起换成 wined3d（纯 OpenGL） */
    public static String fixDXWrapper(String dxwrapper) {
        if (dxwrapper == null || dxwrapper.isEmpty()) return DXWrappers.WINED3D;
        if (dxwrapper.equalsIgnoreCase(DXWrappers.DXVK)
                || dxwrapper.equalsIgnoreCase(DXWrappers.VKD3D)) {
            return DXWrappers.WINED3D;
        }
        return dxwrapper;
    }
}