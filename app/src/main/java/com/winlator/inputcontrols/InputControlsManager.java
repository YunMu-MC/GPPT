package com.winlator.inputcontrols;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.util.JsonReader;

import androidx.preference.PreferenceManager;

import com.winlator.core.AppUtils;
import com.winlator.core.FileUtils;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;

public class InputControlsManager {
    private final Context context;
    private ArrayList<ControlsProfile> profiles;
    private int maxProfileId;
    private boolean profilesLoaded = false;

    public InputControlsManager(Context context) {
        this.context = context;
    }

    public static File getProfilesDir(Context context) {
        File profilesDir = new File(context.getFilesDir(), "profiles");
        if (!profilesDir.isDirectory()) profilesDir.mkdir();
        return profilesDir;
    }

    public ArrayList<ControlsProfile> getProfiles() {
        return getProfiles(false);
    }

    public ArrayList<ControlsProfile> getProfiles(boolean ignoreTemplates) {
        if (!profilesLoaded) loadProfiles(ignoreTemplates);
        return profiles;
    }

    private void copyAssetProfilesIfNeeded() {
        File profilesDir = InputControlsManager.getProfilesDir(context);
        if (FileUtils.isEmpty(profilesDir)) {
            FileUtils.copy(context, "inputcontrols/profiles", profilesDir);
            return;
        }

        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);

        int newVersion = AppUtils.getVersionCode(context);
        int oldVersion = preferences.getInt("inputcontrols_app_version", 0);
        if (oldVersion == newVersion) return;
        preferences.edit().putInt("inputcontrols_app_version", newVersion).apply();

        File[] files = profilesDir.listFiles();
        if (files == null) return;

        try {
            AssetManager assetManager = context.getAssets();
            String[] assetFiles = assetManager.list("inputcontrols/profiles");
            for (String assetFile : assetFiles) {
                String assetPath = "inputcontrols/profiles/"+assetFile;
                ControlsProfile originProfile = loadProfile(context, assetManager.open(assetPath));

                File targetFile = null;
                for (File file : files) {
                    ControlsProfile targetProfile = loadProfile(context, file);
                    if (originProfile.id == targetProfile.id && originProfile.getName().equals(targetProfile.getName())) {
                        targetFile = file;
                        break;
                    }
                }

                if (targetFile != null) {
                    FileUtils.copy(context, assetPath, targetFile);
                }
            }
        }
        catch (IOException e) {}
    }

    /**
     * 内置虚拟按键布局版本。改动 assets/inputcontrols/profiles 里的布局时 +1。
     *
     * 为什么不用 copyAssetProfilesIfNeeded 那套 versionCode 机制：
     * 它在覆盖循环之前就把 inputcontrols_app_version 写成了新版本，而循环体
     * 只 catch IOException（JSONException 会直接中断）。一旦某个 profile 解析
     * 失败，后面的文件不会再被覆盖，但偏好已经落盘，等于**永远不再重试**，
     * 玩家升级后看到的还是旧布局。
     *
     * 这里用独立版本号，只在布局真有变更时推一次，之后玩家自己调的布局不会被冲掉。
     */
    private static final int BUILTIN_LAYOUT_VERSION = 8;

    /**
     * 内置 RTS 虚拟按键布局（19 个控件）。
     *
     * 左侧：ESC/DEL/TAB、CTRL/ALT/SHIFT、移动圆盘（4 个相切圆组成十字）
     * 右侧：建造模式方向键（4 个分离圆）、独立鼠标左右键、SPACE/ENTER/BKSP
     *
     * 硬编码而非读 assets，具体原因见 forceUpdateBuiltinLayoutIfNeeded 里的注释。
     */
    private static final String BUILTIN_RTS_LAYOUT = "{\"id\":1,\"name\":\"RTS\",\"cursorSpeed\":1,\"elements\":[{\"type\":\"BUTTON\",\"shape\":\"SQUARE\",\"bindings\":[\"KEY_ESC\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1,\"x\":0.05,\"y\":0.16,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"SQUARE\",\"bindings\":[\"KEY_SHIFT_L\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1.15,\"x\":0.21,\"y\":0.16,\"toggleSwitch\":false,\"text\":\"SHIFT\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_UP\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.8,\"x\":0.13,\"y\":0.604,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_LEFT\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.8,\"x\":0.082,\"y\":0.66,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_RIGHT\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.8,\"x\":0.178,\"y\":0.66,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_DOWN\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.8,\"x\":0.13,\"y\":0.716,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_R\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.9,\"x\":0.66,\"y\":0.64,\"toggleSwitch\":false,\"text\":\"R\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_BKSP\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":0.9,\"x\":0.76,\"y\":0.64,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"MOUSE_LEFT_BUTTON\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1.1,\"x\":0.865,\"y\":0.64,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"MOUSE_RIGHT_BUTTON\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1.1,\"x\":0.945,\"y\":0.64,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_SPACE\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1.1,\"x\":0.865,\"y\":0.8,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0},{\"type\":\"BUTTON\",\"shape\":\"CIRCLE\",\"bindings\":[\"KEY_ENTER\",\"NONE\",\"NONE\",\"NONE\"],\"scale\":1.1,\"x\":0.945,\"y\":0.8,\"toggleSwitch\":false,\"text\":\"\",\"iconId\":0}]}";

    /**
     * 清掉 profiles 目录里不合规的文件（*.bak、*.orig、副本等）。
     *
     * loadProfiles 会把目录下**每一个文件**都当成方案解析，不管扩展名。
     * 早期版本我把 controls-1.icp 备份成 controls-1.icp.bak 放进过 assets，
     * 它被复制到设备后就成了第二个 id=1、name=RTS 的方案 —— 内容是原始布局。
     * getProfile(1) 遍历时命中哪个不确定，于是出现「新按键和最早那套同时存在」。
     */
    private void cleanProfilesDir() {
        File dir = InputControlsManager.getProfilesDir(context);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            // 只清同 id 的备份（controls-1.icp.bak / .orig / 副本），
            // 不动玩家自己新建的方案文件。
            if (name.startsWith("controls-1.icp") && !name.equals("controls-1.icp")) {
                boolean deleted = f.delete();
                android.util.Log.e("PAInput", "清理重复方案文件: " + name
                        + " (" + f.length() + " 字节) -> " + (deleted ? "已删除" : "删除失败"));
            }
        }
    }

    private void forceUpdateBuiltinLayoutIfNeeded() {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        int applied = prefs.getInt("pa_builtin_layout_version", 0);
        if (applied >= BUILTIN_LAYOUT_VERSION) return;

        File target = new File(InputControlsManager.getProfilesDir(context), "controls-1.icp");
        try {
            // 直接写代码里的常量，**不再从 assets 复制**。
            //
            // 原因：assets 走云端增量补丁下发，而补丁只保证 classes.dex /
            // AndroidManifest 被替换，assets 里的小文件可能没同步。之前几版
            // 就是「代码更新了、assets 还是旧的」—— 强制推送执行成功，
            // 但推过去的内容还是旧布局，从外面看就是怎么改都没变化。
            // 代码一定跟着 dex 走，所以把布局本身写进代码，绕开这条链路。
            try (java.io.OutputStream out = new java.io.FileOutputStream(target)) {
                out.write(BUILTIN_RTS_LAYOUT.getBytes("UTF-8"));
            }
            // FileUtils.copy 不返回成败，必须自己确认落盘了再记版本号，
            // 否则复制失败也会被记成「已推送」，下次不再重试。
            if (!target.isFile() || target.length() == 0) {
                android.util.Log.w("PAInput", "内置 RTS 布局复制后文件不存在或为空: " + target.getAbsolutePath());
                return;
            }
            prefs.edit().putInt("pa_builtin_layout_version", BUILTIN_LAYOUT_VERSION).apply();
            android.util.Log.e("PAInput", "内置 RTS 布局已推送到 v" + BUILTIN_LAYOUT_VERSION
                    + " (" + target.length() + " 字节) -> " + target.getAbsolutePath());
        }
        catch (Throwable t) {
            android.util.Log.w("PAInput", "推送内置 RTS 布局失败: " + t);
        }
    }

    public void loadProfiles(boolean ignoreTemplates) {
        File profilesDir = InputControlsManager.getProfilesDir(context);
        copyAssetProfilesIfNeeded();
        // 先清掉会解析成重复方案的多余文件，再决定是否推送内置布局
        cleanProfilesDir();
        forceUpdateBuiltinLayoutIfNeeded();

        ArrayList<ControlsProfile> profiles = new ArrayList<>();
        File[] files = profilesDir.listFiles();
        if (files != null) {
            for (File file : files) {
                ControlsProfile profile = loadProfile(context, file);
                if (!(ignoreTemplates && profile.isTemplate())) profiles.add(profile);
                maxProfileId = Math.max(maxProfileId, profile.id);
            }
        }

        Collections.sort(profiles);
        this.profiles = profiles;
        profilesLoaded = true;
    }

    public ControlsProfile createProfile(String name) {
        ControlsProfile profile = new ControlsProfile(context, ++maxProfileId);
        profile.setName(name);
        profile.save();
        profiles.add(profile);
        return profile;
    }

    public ControlsProfile duplicateProfile(ControlsProfile source) {
        String newName;
        for (int i = 1;;i++) {
            newName = source.getName() + " ("+i+")";
            boolean found = false;
            for (ControlsProfile profile : profiles) {
                if (profile.getName().equals(newName)) {
                    found = true;
                    break;
                }
            }
            if (!found) break;
        }

        int newId = ++maxProfileId;
        File newFile = ControlsProfile.getProfileFile(context, newId);

        try {
            JSONObject data = new JSONObject(FileUtils.readString(ControlsProfile.getProfileFile(context, source.id)));
            data.put("id", newId);
            data.put("name", newName);
            if (data.has("template")) data.remove("template");
            FileUtils.writeString(newFile, data.toString());
        }
        catch (JSONException e) {}

        ControlsProfile profile = loadProfile(context, newFile);
        profiles.add(profile);
        return profile;
    }

    public void removeProfile(ControlsProfile profile) {
        File file = ControlsProfile.getProfileFile(context, profile.id);
        if (file.isFile() && file.delete()) profiles.remove(profile);
    }

    public ControlsProfile importProfile(JSONObject data) {
        try {
            if (!data.has("id") || !data.has("name")) return null;
            int newId = ++maxProfileId;
            File newFile = ControlsProfile.getProfileFile(context, newId);
            data.put("id", newId);
            FileUtils.writeString(newFile, data.toString());
            ControlsProfile newProfile = loadProfile(context, newFile);

            int foundIndex = -1;
            for (int i = 0; i < profiles.size(); i++) {
                ControlsProfile profile = profiles.get(i);
                if (profile.getName().equals(newProfile.getName())) {
                    foundIndex = i;
                    break;
                }
            }

            if (foundIndex != -1) {
                profiles.set(foundIndex, newProfile);
            }
            else profiles.add(newProfile);
            return newProfile;
        }
        catch (JSONException e) {
            return null;
        }
    }

    public File exportProfile(ControlsProfile profile) {
        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File destination = new File(downloadsDir, "Winlator/profiles/"+profile.getName()+".icp");
        FileUtils.copy(ControlsProfile.getProfileFile(context, profile.id), destination);
        MediaScannerConnection.scanFile(context, new String[]{destination.getAbsolutePath()}, null, null);
        return destination.isFile() ? destination : null;
    }

    public static ControlsProfile loadProfile(Context context, File file) {
        try {
            return loadProfile(context, new FileInputStream(file));
        }
        catch (FileNotFoundException e) {
            return null;
        }
    }

    public static ControlsProfile loadProfile(Context context, InputStream inStream) {
        try (JsonReader reader = new JsonReader(new InputStreamReader(inStream, StandardCharsets.UTF_8))) {
            int profileId = 0;
            String profileName = null;
            float cursorSpeed = Float.NaN;
            boolean disableMouseInput = false;
            int fieldsRead = 0;
            final byte numFieldsToBreak = 4;

            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();

                if (name.equals("id")) {
                    profileId = reader.nextInt();
                    fieldsRead++;
                }
                else if (name.equals("name")) {
                    profileName = reader.nextString();
                    fieldsRead++;
                }
                else if (name.equals("cursorSpeed")) {
                    cursorSpeed = (float)reader.nextDouble();
                    fieldsRead++;
                }
                else if (name.equals("disableMouseInput")) {
                    disableMouseInput = reader.nextBoolean();
                    fieldsRead++;
                }
                else {
                    if (fieldsRead == numFieldsToBreak) break;
                    reader.skipValue();
                }
            }

            ControlsProfile profile = new ControlsProfile(context, profileId);
            profile.setName(profileName);
            profile.setCursorSpeed(cursorSpeed);
            profile.setDisableMouseInput(disableMouseInput);
            return profile;
        }
        catch (IOException e) {
            return null;
        }
    }

    public ControlsProfile getProfile(int id) {
        for (ControlsProfile profile : getProfiles()) if (profile.id == id) return profile;
        return null;
    }
}
