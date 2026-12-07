package com.qymusic.service;

import com.qymusic.api.QqMusicClient;
import com.qymusic.entity.Music;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

@Service
public class QqHomeService {
    @Resource private QqMusicClient api;
    @Resource private QqUserService users;

    public NeteaseHomeFeed load(String cookie, long userId) {
        String uin = CookieIdentity.value(cookie, "uin").replaceFirst("^o0*", "");
        boolean hasKey = !CookieIdentity.value(cookie, "qqmusic_key").isBlank()
                || !CookieIdentity.value(cookie, "qm_keyst").isBlank() || !CookieIdentity.value(cookie, "musickey").isBlank();
        if (!CookieIdentity.matches(uin, userId) || !hasKey) return empty("expired", "请重新登录 QQ 音乐");
        try {
            if (api.loginUser(cookie) == null) return empty("unavailable", "QQ 登录验证失败，请检查登录状态后重试");
            List<NeteaseHomeFeed.Section> sections = new ArrayList<>();
            boolean partial = false;
            var feed = api.recommendFeed(cookie, 1, 30);
            if (feed == null || feed.path("retcode").asInt(0) != 0) partial = true;
            else for (var shelf : feed.path("v_shelf")) {
                String title = shelf.path("title_content").asText("");
                if (title.isBlank()) continue;
                List<Music> songs = new ArrayList<>();
                users.collectRecommendedSongs(shelf.path("v_niche"), songs, new LinkedHashSet<>(), 30);
                if (!songs.isEmpty()) sections.add(NeteaseHomeFeed.Section.songs("qq_" + shelf.path("id").asText(), title, songs));
                if (sections.size() == 8) break;
            }
            var guess = api.guessRecommend(cookie);
            List<Music> songs = new ArrayList<>();
            users.collectRecommendedSongs(guess, songs, new LinkedHashSet<>(), 30);
            if (!songs.isEmpty()) sections.add(0, NeteaseHomeFeed.Section.songs("guess", "猜你喜欢", songs));
            else partial = true;
            var lists = users.recommendPlaylists(cookie, 18);
            if (lists.getCode() == 200 && lists.getData() != null && !lists.getData().isEmpty()) {
                sections.add(NeteaseHomeFeed.Section.playlists("qq_playlists", "为你推荐的歌单", lists.getData()));
            } else partial = true;
            if (sections.isEmpty()) return empty("unavailable", "QQ 音乐个人推荐暂不可用，点击重试");
            return new NeteaseHomeFeed(userId, partial ? "partial" : "ready", partial ? "部分推荐暂未加载，点击重试" : "", sections);
        } catch (Exception ignored) {
            return empty("unavailable", "QQ 音乐个人推荐暂不可用，点击重试");
        }
    }
    private NeteaseHomeFeed empty(String state, String message) { return new NeteaseHomeFeed(0, state, message, List.of()); }
}
