package com.winlator.game;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.winlator.R;

import java.io.File;
import java.io.InputStream;
import java.util.List;

/**
 * MOD 管理页：导入压缩包、一键启用/停用、移除。
 *
 * 这里只管 mods/ 目录里有什么；游戏内的勾选由游戏写 preferences.txt，互不干扰。
 */
public class ModManagerActivity extends Activity {

    private static final int REQ_PICK_ZIP = 1001;

    private LinearLayout modList;
    private LinearLayout emptyBox;
    private TextView modCount;
    private TextView modPath;
    private TextView importBtn;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mod_manager);

        modList = findViewById(R.id.LLModList);
        emptyBox = findViewById(R.id.LLModEmpty);
        modCount = findViewById(R.id.TVModCount);
        modPath = findViewById(R.id.TVModPath);
        importBtn = findViewById(R.id.BtnImportMod);

        findViewById(R.id.TVBack).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        importBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (!busy) pickZip(); }
        });

        loadModsAsync();
    }

    // ------------------------------------------------------------ 列表

    private void loadModsAsync() {
        final File dir = ModManager.modsDir(this);
        if (dir == null) {
            modPath.setText("还没装好游戏，找不到 MOD 目录");
            modList.setVisibility(View.GONE);
            emptyBox.setVisibility(View.VISIBLE);
            ((TextView) findViewById(R.id.TVModEmptyHint))
                    .setText("先把游戏装好再回来");
            modCount.setText("已安装的 MOD");
            return;
        }
        modPath.setText(dir.getAbsolutePath());

        new Thread(new Runnable() {
            @Override public void run() {
                final List<ModManager.ModItem> items = ModManager.list(ModManagerActivity.this);
                ui.post(new Runnable() {
                    @Override public void run() { render(items); }
                });
            }
        }, "mod-list").start();
    }

    private void render(List<ModManager.ModItem> items) {
        modList.removeAllViews();
        int enabled = 0;
        for (ModManager.ModItem it : items) if (it.enabled) enabled++;

        modCount.setText(items.isEmpty()
                ? "已安装的 MOD"
                : "已安装 " + items.size() + " 个 · 启用 " + enabled + " 个");

        boolean empty = items.isEmpty();
        emptyBox.setVisibility(empty ? View.VISIBLE : View.GONE);
        modList.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) return;

        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < items.size(); i++) {
            final ModManager.ModItem it = items.get(i);

            View row = inflater.inflate(R.layout.item_mod, modList, false);
            TextView name = row.findViewById(R.id.TVModName);
            TextView meta = row.findViewById(R.id.TVModMeta);
            Switch sw = row.findViewById(R.id.SWModEnabled);
            TextView del = row.findViewById(R.id.BtnModDelete);

            name.setText(it.name);
            meta.setText(buildMeta(it));

            // setChecked 会回调，先摘掉监听再设状态
            sw.setOnCheckedChangeListener(null);
            sw.setChecked(it.enabled);
            sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    if (busy) return;
                    toggle(it, checked);
                }
            });

            del.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDelete(it); }
            });

            modList.addView(row);

            if (i < items.size() - 1) {
                View line = new View(this);
                line.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
                line.setBackgroundColor(getResources().getColor(R.color.cloud_outline_subtle));
                modList.addView(line);
            }
        }
    }

    private String buildMeta(ModManager.ModItem it) {
        StringBuilder sb = new StringBuilder();
        sb.append(it.enabled ? "已启用" : "已停用");
        sb.append(" · ").append(it.sizeText());
        if (!it.hasManifest) sb.append(" · 缺 manifest.txt，打开开关会自动补");
        else if (!it.looksLikeMod) sb.append(" · 没看到 data/ 目录，游戏可能不认");
        return sb.toString();
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    // ------------------------------------------------------------ 启停

    private void toggle(ModManager.ModItem it, boolean enable) {
        busy = true;
        ModManager.Result r = ModManager.setEnabled(this, it, enable);
        busy = false;
        toast(r.message);
        loadModsAsync();
    }

    // ------------------------------------------------------------ 删除

    private void confirmDelete(final ModManager.ModItem it) {
        new AlertDialog.Builder(this)
                .setTitle("移除 MOD")
                .setMessage("把「" + it.name + "」整个目录删掉？这个操作不可撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        ModManager.Result r = ModManager.delete(ModManagerActivity.this, it);
                        toast(r.message);
                        loadModsAsync();
                    }
                })
                .show();
    }

    // ------------------------------------------------------------ 导入

    private void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // zip 的 mime 各家不一，放开类型，靠后缀和内容判断
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_PICK_ZIP);
        }
        catch (Throwable th) {
            toast("打不开文件选择器：" + th.getClass().getSimpleName());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ZIP || resultCode != RESULT_OK) return;
        if (data == null || data.getData() == null) return;

        final Uri uri = data.getData();
        final String display = queryDisplayName(uri);

        busy = true;
        importBtn.setText("导入中…");
        modCount.setText("正在解压 " + (display == null ? "" : display));

        new Thread(new Runnable() {
            @Override public void run() {
                ModManager.Result r;
                InputStream in = null;
                try {
                    in = getContentResolver().openInputStream(uri);
                    if (in == null) {
                        r = new ModManager.Result();
                        r.message = "读不到这个文件";
                    }
                    else {
                        r = ModManager.importZip(ModManagerActivity.this, in, display);
                    }
                }
                catch (Throwable th) {
                    r = new ModManager.Result();
                    r.message = "读取失败：" + th.getClass().getSimpleName();
                }
                finally {
                    if (in != null) try { in.close(); } catch (Throwable ignored) {}
                }

                final ModManager.Result fr = r;
                ui.post(new Runnable() {
                    @Override public void run() {
                        busy = false;
                        importBtn.setText("导入");
                        toast(fr.message == null || fr.message.isEmpty() ? "完成" : fr.message);
                        loadModsAsync();
                    }
                });
            }
        }, "mod-import").start();
    }

    /** 从 Uri 里取原始文件名（多数网盘和文件管理器会给） */
    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        }
        catch (Throwable ignored) {
        }
        finally {
            if (c != null) c.close();
        }
        String p = uri.getLastPathSegment();
        return p == null ? "" : p;
    }

    private void toast(String s) {
        if (s != null && !s.isEmpty()) Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}