package com.airesume.server.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

public final class PromptTemplates {
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();

    private PromptTemplates() {}

    public static String load(String name) {
        return CACHE.computeIfAbsent(name, PromptTemplates::read);
    }

    private static String read(String name) {
        String path = "/prompts/" + name + ".txt";
        try (InputStream stream = PromptTemplates.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IllegalStateException("缺少提示词模板 " + path);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词模板失败 " + path, e);
        }
    }
}
