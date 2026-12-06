package com.winlator.core;

import androidx.annotation.NonNull;

import java.util.Iterator;
import java.util.LinkedHashMap;

public class EnvVars implements Iterable<String> {
    private final LinkedHashMap<String, String> data = new LinkedHashMap<>();

    public EnvVars() {}

    public EnvVars(String values) {
        putAll(values);
    }

    public EnvVars put(String name, Object value) {
        data.put(name, String.valueOf(value));
        return this;
    }

    /**
     * 解析形如 {"A=1", "B=2"} 的数组。
     *
     * 必须容忍残缺片段：上游可能写出双空格、末尾空格、甚至没有 '=' 的垃圾。
     * 以前这里对空片段直接 item.substring(0, -1)，抛
     *   StringIndexOutOfBoundsException: begin 0, end -1, length 0
     * 而这个异常发生在 XServerDisplayActivity.setupXEnvironment 里，
     * 表现是进游戏黑屏、guest 进程从未启动，日志里完全看不出和环境变量有关。
     */
    public void putAll(String[] items) {
        if (items == null) return;
        for (String item : items) {
            if (item == null) continue;
            String token = item.trim();
            if (token.isEmpty()) continue;          // 双空格切出来的空片段
            int index = token.indexOf("=");
            if (index <= 0) continue;               // 没有 '=' 或名字为空：跳过而不是崩
            data.put(token.substring(0, index), token.substring(index+1));
        }
    }

    public void putAll(String values) {
        if (values == null) return;
        String trimmed = values.trim();
        if (trimmed.isEmpty()) return;
        // \\s+ 而不是 " "：连续空格、制表符、换行都只切一次，不产生空片段
        putAll(trimmed.split("\\s+"));
    }

    public void putAll(EnvVars envVars) {
        data.putAll(envVars.data);
    }

    public String get(String name) {
        return data.getOrDefault(name, "");
    }

    public void remove(String name) {
        data.remove(name);
    }

    public boolean has(String name) {
        return data.containsKey(name);
    }

    public void clear() {
        data.clear();
    }

    public boolean isEmpty() {
        return data.isEmpty();
    }

    @NonNull
    @Override
    public String toString() {
        return String.join(" ", toStringArray());
    }

    public String toEscapedString() {
        String result = "";
        for (String key : data.keySet()) {
            if (!result.isEmpty()) result += " ";
            String value = data.get(key);
            result += key+"="+value.replace(" ", "\\ ");
        }
        return result;
    }

    public String[] toStringArray() {
        String[] stringArray = new String[data.size()];
        int index = 0;
        for (String key : data.keySet()) stringArray[index++] = key+"="+data.get(key);
        return stringArray;
    }

    @NonNull
    @Override
    public Iterator<String> iterator() {
        return data.keySet().iterator();
    }
}
