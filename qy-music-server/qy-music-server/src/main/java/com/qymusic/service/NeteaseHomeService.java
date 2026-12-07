package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.qymusic.api.NetEaseService;
import com.qymusic.entity.Music;
import com.qymusic.entity.PlayList;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** 每次先验证当前账号，再获取同一 Cookie 的首页；无共享缓存、无匿名推荐回退。 */
@Slf4j
@Service
public class NeteaseHomeService {
    @Resource private NetEaseService api;
    @Resource private NeteaseCatalogService catalog;
    @Resource private NeteaseUserService users;

    public NeteaseHomeFeed load(String cookie, long expectedUserId, boolean refresh) {
        if (!StringUtils.hasText(cookie) || cookie.length() > 16384 || expectedUserId <= 0) {
            return empty("expired", "请重新登录网易云后查看个人推荐");
        }
        final long userId;
        try {
            JsonNode account = api.account(cookie);
            if (account == null) return empty("unavailable", "账号验证暂不可用，请稍后重试");
            int code = account.path("code").asInt(200);
            if (code == 301 || code == 401 || code == 200 && account.path("profile").path("userId").asLong() <= 0) {
                return empty("expired", "网易云登录已失效，请重新登录");
            }
            if (code != 200) return empty("unavailable", "账号验证暂不可用，请稍后重试");
            userId = account.path("profile").path("userId").asLong();
            if (userId != expectedUserId) return empty("expired", "网易云账号已变更，请重新登录");
        } catch (Exception e) {
            log.warn("网易云首页账号验证失败: {}", e.getClass().getSimpleName());
            return empty("unavailable", "暂时无法连接网易云，点击重试");
        }

        List<NeteaseHomeFeed.Section> sections = new ArrayList<>();
        boolean partial = false;
        try {
            JsonNode daily = api.recommendSongs(cookie);
            if (!ok(daily)) partial = true;
            else {
                List<Music> songs = new ArrayList<>();
                for (JsonNode song : daily.path("data").path("dailySongs")) {
                    Music model = catalog.toMusic(song);
                    if (model != null && StringUtils.hasText(model.getName())) songs.add(model);
                    if (songs.size() >= 30) break;
                }
                if (!songs.isEmpty()) sections.add(NeteaseHomeFeed.Section.songs("daily", "每日推荐", songs));
            }
        } catch (Exception e) { partial = true; }
        try {
            JsonNode home = api.homepage(cookie, refresh, System.currentTimeMillis());
            if (!ok(home) || !home.path("data").path("blocks").isArray()) partial = true;
            else sections.addAll(parseBlocks(home.path("data").path("blocks")));
        } catch (Exception e) { partial = true; }

        // 首页分区受上游版本/地区限制时，仅尝试同账号推荐歌单，绝不请求公开推荐。
        if (sections.stream().noneMatch(s -> !s.playlists().isEmpty())) {
            var playlists = users.recommendPlaylists(cookie);
            if (playlists.getCode() == 200 && playlists.getData() != null && !playlists.getData().isEmpty()) {
                sections.add(NeteaseHomeFeed.Section.playlists("account_playlists", "为你推荐的歌单",
                        playlists.getData().stream().filter(p -> p.getId() != null && p.getId() > 0).limit(18).toList()));
            } else partial = true;
        }
        if (sections.isEmpty()) return new NeteaseHomeFeed(userId, "unavailable", "个人推荐暂不可用，点击重试", List.of());
        return new NeteaseHomeFeed(userId, partial ? "partial" : "ready",
                partial ? "部分推荐暂未加载，点击重试" : "", sections);
    }

    /** 只接受支持的歌曲/音频歌单资源；未知块、视频、播客和广告不会生成不可用卡片。 */
    List<NeteaseHomeFeed.Section> parseBlocks(JsonNode blocks) {
        List<NeteaseHomeFeed.Section> sections = new ArrayList<>();
        for (JsonNode block : blocks) {
            String id = block.path("blockCode").asText("");
            if (id.contains("VIDEO") || id.contains("ADVERTISE") || id.contains("BANNER")) continue;
            String title = title(block.path("uiElement"), "subTitle");
            if (title.isBlank()) title = title(block.path("uiElement"), "mainTitle");
            if (title.isBlank()) continue;
            var songs = new LinkedHashMap<Long, Music>();
            var playlists = new LinkedHashMap<Long, PlayList>();
            for (JsonNode creative : block.path("creatives")) {
                for (JsonNode resource : creative.path("resources")) {
                    if (resource.hasNonNull("valid") && !resource.path("valid").asBoolean()) continue;
                    String type = resource.path("resourceType").asText("").toLowerCase(Locale.ROOT);
                    JsonNode ext = resource.path("resourceExtInfo");
                    if (type.equals("song") && songs.size() < 30) {
                        Music song = catalog.toMusic(ext.path("songData"));
                        if (song != null && StringUtils.hasText(song.getName())) songs.putIfAbsent(song.getId(), song);
                    } else if ((type.equals("list") || type.equals("playlist")) && playlists.size() < 18) {
                        long playlistId = resource.path("resourceId").asLong();
                        String name = title(resource.path("uiElement"), "mainTitle");
                        if (playlistId <= 0 || name.isBlank()) continue;
                        PlayList playlist = new PlayList();
                        playlist.setId(playlistId);
                        playlist.setName(name);
                        String cover = resource.path("uiElement").path("image").path("imageUrl").asText("");
                        playlist.setImg(cover);
                        playlist.setImg700(cover);
                        playlist.setDesc(title(resource.path("uiElement"), "subTitle"));
                        playlist.setListencnt(ext.path("playCount").asLong());
                        playlists.putIfAbsent(playlistId, playlist);
                    }
                }
            }
            if (!songs.isEmpty()) sections.add(NeteaseHomeFeed.Section.songs(id + ":songs", title, new ArrayList<>(songs.values())));
            if (!playlists.isEmpty()) sections.add(NeteaseHomeFeed.Section.playlists(id + ":lists", title, new ArrayList<>(playlists.values())));
            if (sections.size() >= 18) break;
        }
        return sections.stream().limit(18).toList();
    }

    private String title(JsonNode ui, String key) { return ui.path(key).path("title").asText("").strip(); }
    private boolean ok(JsonNode node) { return node != null && node.path("code").asInt() == 200; }
    private NeteaseHomeFeed empty(String state, String message) { return new NeteaseHomeFeed(0, state, message, List.of()); }
}
