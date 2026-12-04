package com.winlator.game;

public class GameInfo {
    public final String id;
    public String title;
    public String subtitle;
    public String version;
    public int coverResId;
    public String coverUrl;
    public String exePath;
    public int containerId;
    public boolean installed;
    public boolean ready;
    public int progress;
    public String statusText;
    public String[] tags;

    public GameInfo(String id, String title, String subtitle, String version, int coverResId, boolean installed, boolean ready, String statusText, String[] tags) {
        this.id = id;
        this.title = title;
        this.subtitle = subtitle;
        this.version = version;
        this.coverResId = coverResId;
        this.installed = installed;
        this.ready = ready;
        this.progress = ready ? 100 : 0;
        this.statusText = statusText;
        this.tags = tags != null ? tags : new String[0];
    }
}
