package com.winlator.license;

import android.content.Context;

import java.io.File;

/**
 * 更新包相关路径的唯一出口。
 *
 * 以前这些名字散在三处：DeltaUpdater 输出 work/assembled.apk，UpdateService 挪到
 * cache/update.apk，AppUpdater 恢复进度时又去读 cache/update.apk。历史上就因为
 * 两边同名，UpdateService 在挪动前先 delete 目标，把正在拼装的成品删掉了
 * （FileNotFoundException: cache/update.apk）。名字只在这里定义一次，改也不会漏。
 */
final class UpdatePaths {
    /** 增量拼装的工作目录（cache 下，可被系统清理，丢了就重下）。沿用旧名 delta，避免升级时白白丢掉已下好的分片。 */
    private static final String WORK_DIR = "delta";
    /** 增量拼装产物：绝不能和最终包同名，否则会被 UpdateService 的 delete 掉 */
    private static final String ASSEMBLED = "assembled.apk";
    /** 最终等待安装的整包 */
    private static final String FINAL = "update.apk";
    /** 增量下载的中央目录 / 签名块等中间文件 */
    static final String CD = "cd.bin";
    static final String SIG = "sig.bin";

    private static File cache(Context ctx) {
        return ctx.getCacheDir();
    }

    static File workDir(Context ctx) {
        return new File(cache(ctx), WORK_DIR);
    }

    static File assembled(Context ctx) {
        return new File(workDir(ctx), ASSEMBLED);
    }

    static File finalApk(Context ctx) {
        return new File(cache(ctx), FINAL);
    }

    static File inWork(Context ctx, String name) {
        return new File(workDir(ctx), name);
    }

    private UpdatePaths() {}
}
