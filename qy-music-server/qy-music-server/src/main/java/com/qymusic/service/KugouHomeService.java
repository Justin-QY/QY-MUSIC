package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qymusic.api.KugouClient;
import com.qymusic.entity.Music;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class KugouHomeService {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Resource private KugouClient api;
    @Resource private KugouCatalogService catalog;

    public NeteaseHomeFeed load(String cookie, long userId) {
        String uid = CookieIdentity.value(cookie, "userid");
        if (uid.isBlank()) uid = CookieIdentity.value(cookie, "KugooID");
        if (!CookieIdentity.matches(uid, userId) || CookieIdentity.value(cookie, "token").isBlank()) {
            return empty("expired", "请重新登录酷狗音乐");
        }
        // 云歌单为账号私有接口，先确认 token 有效；仅有 userid 不能证明已登录。
        var verify = JSON.createObjectNode().put("userid", userId).put("token", CookieIdentity.value(cookie, "token"))
                .put("total_ver", 979).put("type", 2).put("page", 1).put("pagesize", 1);
        JsonNode account = api.gatewayPost("/v7/get_all_list", verify, Map.of("plat", "1"), cookie, "cloudlist.service.kugou.com");
        if (!ok(account)) return empty("unavailable", "酷狗登录验证失败，请检查登录状态后重试");

        List<NeteaseHomeFeed.Section> sections = new ArrayList<>();
        boolean partial = false;
        try {
            JsonNode daily = api.gatewayPost("/everyday_song_recommend", null, Map.of("platform", "ios"),
                    cookie, "everydayrec.service.kugou.com");
            var songs = songs(daily);
            if (!songs.isEmpty()) sections.add(NeteaseHomeFeed.Section.songs("daily", "每日推荐", songs));
            else partial = true;
        } catch (Exception ignored) { partial = true; }
        // 使用账号签名的个人卡片接口，标题完全采用服务端下发 card_title。
        for (int id : new int[]{3001, 3014, 3004}) {
            try {
                var body = JSON.createObjectNode().put("source_mixsong", "").put("tagid", "").put("u_info", "");
                var params = Map.of("area_code", "1", "platform", "android", "clientver", "11621",
                        "ver", "v2", "module_id", "1", "card_id", String.valueOf(id), "pagesize", "12");
                JsonNode card = api.gatewayPost("/youth/v1/song/single_card_recommend", body, params, cookie, null);
                var songs = songs(card);
                String title = card == null ? "" : card.path("data").path("card_info").path("card_title").asText("");
                if (!songs.isEmpty() && !title.isBlank()) sections.add(NeteaseHomeFeed.Section.songs("kg_" + id, title, songs));
                else partial = true;
            } catch (Exception ignored) { partial = true; }
        }
        if (sections.isEmpty()) return empty("unavailable", "酷狗个人推荐暂不可用，点击重试");
        return new NeteaseHomeFeed(userId, partial ? "partial" : "ready", partial ? "部分推荐暂未加载，点击重试" : "", sections);
    }

    private List<Music> songs(JsonNode root) {
        if (!ok(root)) return List.of();
        var songs = new LinkedHashMap<String, Music>();
        collect(root.path("data"), songs, 0);
        return new ArrayList<>(songs.values());
    }
    void collect(JsonNode node, Map<String, Music> out, int depth) {
        if (node == null || depth > 12 || out.size() >= 30) return;
        if (node.isObject()) {
            Music song = catalog.toMusic(node);
            if (song != null && song.getName() != null && !song.getName().isBlank()) {
                out.putIfAbsent(song.getSourceId(), song);
                return;
            }
        }
        if (node.isContainerNode()) node.forEach(child -> collect(child, out, depth + 1));
    }
    private boolean ok(JsonNode root) {
        return root != null && root.path("status").asInt() == 1
                && root.path("error_code").asInt(root.path("errcode").asInt(0)) == 0;
    }
    private NeteaseHomeFeed empty(String state, String message) { return new NeteaseHomeFeed(0, state, message, List.of()); }
}
