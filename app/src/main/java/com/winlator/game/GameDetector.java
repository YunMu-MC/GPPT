package com.winlator.game;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.winlator.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 游戏自动侦测与列表管理接口
 * 提供前后端解耦的统一回调体系，后续底层扫描只需实现或替换 scanInstalledGames 逻辑。
 */
public class GameDetector {

    public interface DetectionListener {
        void onScanStarted();
        void onGameFound(GameInfo game);
        void onScanFinished(List<GameInfo> games);
        void onError(String message);
    }

    /**
     * 获取初始/默认游戏列表（预置推荐库）
     */
    public static List<GameInfo> getDefaultGames(Context context) {
        List<GameInfo> list = new ArrayList<>();
        boolean paReady = GameProvisioner.isReady(context);

        // 主打游戏：监狱建筑师
        list.add(new GameInfo(
                "prison_architect",
                "监狱建筑师",
                "独立经典 · 深度模拟经营",
                "LOCAL · v1.0.4",
                R.drawable.cover_prison_architect,
                true,
                paReady,
                paReady ? "已就绪 · 点击即玩" : "运行环境配置中",
                new String[]{"64位", "OpenGL", "官方中文"}
        ));

        // 预置检测项：环世界 RimWorld（云电脑游戏库扩展）
        list.add(new GameInfo(
                "rimworld",
                "环世界 RimWorld",
                "科幻殖民地模拟 · 建造生存",
                "云端兼容 · v1.5",
                R.drawable.cover_rimworld,
                false,
                false,
                "未安装 · 支持自动扫描",
                new String[]{"64位", "DirectX 11", "模组支持"}
        ));

        // 预置检测项：空洞骑士 Hollow Knight
        list.add(new GameInfo(
                "hollow_knight",
                "空洞骑士 Hollow Knight",
                "银河恶魔城冒险 · 极致动作手感",
                "云端兼容 · v1.5.78",
                R.drawable.cover_hollow_knight,
                false,
                false,
                "未安装 · 放入存储目录自动侦测",
                new String[]{"64位", "DirectX 11", "动作冒险"}
        ));

        return list;
    }

    /**
     * 自动侦测游戏安装状态接口
     * 后续系统检测逻辑（例如扫描 SDCard/Winlator/Containers/或特定游戏安装目录）
     * 直接挂接到此接口实现即可，UI 层已留出完整生命周期回调。
     */
    public static void scanInstalledGames(Context context, DetectionListener listener) {
        if (listener == null) return;
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        listener.onScanStarted();

        // 异步扫描预留通道（当前模拟后台极速探针与容器检索）
        new Thread(() -> {
            try {
                // 模拟扫描耗时，展示云电脑刷新动效
                Thread.sleep(600);

                List<GameInfo> results = getDefaultGames(context);

                // 实际探针检测：若本地环境已就绪，实时更新状态
                boolean paReady = GameProvisioner.isReady(context);
                for (GameInfo g : results) {
                    if ("prison_architect".equals(g.id)) {
                        g.installed = true;
                        g.ready = paReady;
                        g.statusText = paReady ? "已就绪 · 点击即玩" : "运行环境需配置";
                    }
                }

                mainHandler.post(() -> listener.onScanFinished(results));
            } catch (Exception e) {
                mainHandler.post(() -> listener.onError(e.getMessage() != null ? e.getMessage() : "扫描出错"));
            }
        }).start();
    }
}
