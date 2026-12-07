package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.qymusic.api.KugouClient;
import com.qymusic.api.NetEaseService;
import com.qymusic.api.QqMusicClient;
import com.qymusic.entity.Music;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/** 登录账号的收藏专辑、已购专辑与专辑曲目。只返回账号数据，失败时返回明确状态，不使用公开数据补位。 */
@Slf4j
@Service
public class UserAlbumService {
    @Resource private NetEaseService netease;
    @Resource private NeteaseCatalogService neteaseCatalog;
    @Resource private QqMusicClient qq;
    @Resource private QqCatalogService qqCatalog;
    @Resource private KugouClient kugou;
    @Resource private KugouCatalogService kugouCatalog;

    public record AlbumShelf(String status, String message, List<AlbumItem> favorites, List<AlbumItem> purchased,
                             boolean favoritesSupported, boolean purchasedSupported) {}
    public record AlbumItem(String platform, String id, String name, String artist, String pic,
                            String releaseDate, int songCount) {}
    public record AlbumDetail(AlbumItem album, String desc, List<Music> songs) {}

    public AlbumShelf netease(String cookie, long userId) {
        if (blank(cookie) || userId <= 0 || CookieIdentity.value(cookie, "MUSIC_U").isBlank()) {
            return failed("expired", "请重新登录网易云音乐");
        }
        JsonNode account = safe(() -> netease.account(cookie));
        if (account == null) return failed("unavailable", "账号验证暂不可用，请稍后重试");
        if (account.path("profile").path("userId").asLong() != userId) return failed("expired", "网易云登录已失效，请重新登录");
        String csrf = CookieIdentity.value(cookie, "__csrf");
        JsonNode fav = safe(() -> netease.albumSublist(cookie, csrf, 500, 0, true));
        if (fav == null || fav.path("code").asInt(-1) != 200) {
            return failed(fav != null && fav.path("code").asInt() == 301 ? "expired" : "unavailable",
                    fav != null && fav.path("code").asInt() == 301 ? "网易云登录已失效，请重新登录" : "收藏专辑读取失败，请稍后重试");
        }
        List<AlbumItem> favorites = new ArrayList<>();
        for (JsonNode node : fav.path("data")) favorites.add(neteaseItem(node));
        JsonNode paid = safe(() -> netease.albumPurchased(cookie, csrf, 500, 0, true));
        List<AlbumItem> purchased = new ArrayList<>();
        boolean paidOk = paid != null && paid.path("code").asInt(-1) == 200;
        if (paidOk) {
            JsonNode list = paid.path("paidAlbums").isArray() ? paid.path("paidAlbums") : paid.path("data");
            for (JsonNode node : list) purchased.add(neteaseItem(node.has("album") ? node.path("album") : node));
        }
        return new AlbumShelf(paidOk ? "ready" : "partial", paidOk ? "" : "已购专辑暂时无法读取",
                favorites, purchased, true, true);
    }

    public AlbumShelf qq(String cookie, long userId) {
        String uin = CookieIdentity.value(cookie, "uin").replaceFirst("^o0*", "");
        boolean hasKey = !CookieIdentity.value(cookie, "qqmusic_key").isBlank()
                || !CookieIdentity.value(cookie, "qm_keyst").isBlank() || !CookieIdentity.value(cookie, "musickey").isBlank();
        if (!CookieIdentity.matches(uin, userId) || !hasKey) return failed("expired", "请重新登录 QQ 音乐");
        JsonNode user = safe(() -> qq.loginUser(cookie));
        if (user == null) return failed("unavailable", "QQ 登录验证失败，请检查登录状态后重试");
        String euin = firstNonBlank(CookieIdentity.value(cookie, "encryptUin"),
                CookieIdentity.value(cookie, "encrypt_uin"),
                CookieIdentity.value(cookie, "euin"));
        if (euin.isBlank()) euin = firstText(user, "encrypt_uin", "euin", "encryptUin");
        if (euin.isBlank()) euin = firstText(user.path("info"), "encrypt_uin", "euin", "encryptUin");
        if (euin.isBlank()) euin = firstText(user.path("creator"), "encrypt_uin", "euin", "encryptUin");
        if (euin.isBlank()) return failed("unavailable", "QQ 账号标识读取失败，暂时无法读取收藏专辑");
        String finalEuin = euin;
        JsonNode data = safe(() -> qq.favoriteAlbums(cookie, finalEuin, 0, 100));
        if (data == null) return failed("unavailable", "QQ 收藏专辑读取失败，请稍后重试");
        List<AlbumItem> favorites = new ArrayList<>();
        for (JsonNode node : data.path("v_list")) {
            String mid = firstText(node, "mid", "albummid", "album_mid");
            if (mid.isBlank()) continue;
            String singer = joinNames(node.path("v_singer"), "name");
            favorites.add(new AlbumItem("qq", mid, firstText(node, "name", "albumname"), singer,
                    "https://y.gtimg.cn/music/photo_new/T002R500x500M000" + mid + ".jpg",
                    firstText(node, "pubtime", "publish_date"), node.path("songnum").asInt(node.path("song_num").asInt(0))));
        }
        return new AlbumShelf("ready", "QQ 音乐暂不提供已购专辑读取", favorites, List.of(), true, false);
    }

    public AlbumShelf kugou(String cookie, long userId) {
        String uid = CookieIdentity.value(cookie, "userid");
        if (uid.isBlank()) uid = CookieIdentity.value(cookie, "KugooID");
        String token = CookieIdentity.value(cookie, "token");
        if (!CookieIdentity.matches(uid, userId) || token.isBlank()) return failed("expired", "请重新登录酷狗音乐");
        JsonNode root = safe(() -> kugou.gatewayGet("/openapi/v1/copyright/get_album_goods",
                Map.of("page", "1", "pagesize", "100", "deleted", "0"), cookie, "openapi.kugou.com"));
        if (root == null || root.path("status").asInt(0) != 1) {
            return failed("unavailable", "酷狗已购专辑读取失败，请检查登录状态后重试");
        }
        JsonNode list = root.path("data").path("info").isArray() ? root.path("data").path("info") : root.path("data").path("list");
        List<AlbumItem> purchased = new ArrayList<>();
        for (JsonNode node : list) {
            long id = node.path("album_id").asLong(node.path("albumid").asLong(0));
            if (id <= 0) continue;
            purchased.add(new AlbumItem("kg", String.valueOf(id), firstText(node, "album_name", "albumname"),
                    firstText(node, "singer_name", "singername", "author_name"),
                    kugouPic(firstText(node, "img", "imgurl", "sizable_cover")), firstText(node, "publish_date", "publishtime"),
                    node.path("song_count").asInt(0)));
        }
        return new AlbumShelf("ready", "酷狗音乐暂不提供收藏专辑读取", List.of(), purchased, false, true);
    }

    public AlbumDetail detail(String platform, String id) {
        if (blank(id) || id.length() > 64) throw new IllegalArgumentException("专辑不存在");
        List<Music> songs = new ArrayList<>();
        switch (platform == null ? "" : platform) {
            case "qq" -> {
                if (!id.matches("[0-9A-Za-z]+")) throw new IllegalArgumentException("专辑不存在");
                JsonNode info = safe(() -> qq.albumDetail(id));
                JsonNode list = safe(() -> qq.albumSongs(id, 0, 100));
                if (info == null && list == null) throw new IllegalStateException("专辑读取失败，请稍后重试");
                if (list != null) for (JsonNode raw : list.path("songList")) {
                    JsonNode node = raw.has("songInfo") ? raw.path("songInfo") : raw;
                    Music music = qqCatalog.mapSong(node);
                    if (music != null) songs.add(music);
                }
                JsonNode basic = info == null ? null : info.path("basicInfo");
                String singer = info == null ? "" : joinNames(info.path("singer").path("singerList"), "name");
                AlbumItem item = new AlbumItem("qq", id, basic == null ? "" : basic.path("albumName").asText(""), singer,
                        "https://y.gtimg.cn/music/photo_new/T002R500x500M000" + id + ".jpg",
                        basic == null ? "" : basic.path("publishDate").asText(""), songs.size());
                return new AlbumDetail(item, basic == null ? "" : basic.path("desc").asText(""), songs);
            }
            case "kg" -> {
                long albumId = parseId(id);
                JsonNode info = safe(() -> kugou.albumInfo(albumId));
                JsonNode list = safe(() -> kugou.albumSongs(albumId, 1, 100));
                if (list != null) for (JsonNode node : list.path("data").path("info")) {
                    Music music = kugouCatalog.toMusic(node);
                    if (music != null) songs.add(music);
                }
                JsonNode data = info == null ? null : info.path("data");
                if ((data == null || data.isMissingNode()) && songs.isEmpty()) throw new IllegalStateException("专辑读取失败，请稍后重试");
                AlbumItem item = new AlbumItem("kg", id, data == null ? "" : data.path("albumname").asText(""),
                        data == null ? "" : data.path("singername").asText(""), kugouPic(data == null ? "" : data.path("imgurl").asText("")),
                        data == null ? "" : data.path("publishtime").asText("").replaceFirst(" .*", ""), songs.size());
                return new AlbumDetail(item, data == null ? "" : data.path("intro").asText(""), songs);
            }
            default -> {
                long albumId = parseId(id);
                JsonNode root = safe(() -> netease.albumDetail(albumId));
                if (root == null || root.path("code").asInt(200) != 200) throw new IllegalStateException("专辑读取失败，请稍后重试");
                for (JsonNode node : root.path("songs")) {
                    Music music = neteaseCatalog.toMusic(node);
                    if (music != null) songs.add(music);
                }
                JsonNode album = root.path("album");
                AlbumItem item = neteaseItem(album);
                return new AlbumDetail(new AlbumItem("netease", item.id(), item.name(), item.artist(), item.pic(),
                        item.releaseDate(), songs.size()), album.path("description").asText(""), songs);
            }
        }
    }

    private AlbumItem neteaseItem(JsonNode node) {
        long publish = node.path("publishTime").asLong(0);
        return new AlbumItem("netease", String.valueOf(node.path("id").asLong(node.path("albumId").asLong(0))),
                firstText(node, "name", "albumName"), joinNames(node.path("artists").isArray() ? node.path("artists") : node.path("ar"), "name"),
                firstText(node, "picUrl", "coverUrl", "cover"),
                publish > 0 ? new SimpleDateFormat("yyyy-MM-dd").format(new Date(publish)) : "", node.path("size").asInt(0));
    }

    private static String kugouPic(String url) {
        if (url == null) return "";
        return url.replace("{size}", "400").replaceFirst("^http://", "https://");
    }

    private static long parseId(String id) {
        try { long value = Long.parseLong(id); if (value > 0) return value; } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("专辑不存在");
    }

    private static String joinNames(JsonNode array, String field) {
        List<String> names = new ArrayList<>();
        if (array != null && array.isArray()) for (JsonNode node : array) {
            String name = node.path(field).asText("");
            if (!name.isBlank()) names.add(name);
        }
        return String.join(" / ", names);
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null) return "";
        for (String key : keys) {
            JsonNode value = node.path(key);
            if (value.isValueNode() && !value.asText("").isBlank()) return value.asText("");
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private interface Call { JsonNode run() throws Exception; }

    private static JsonNode safe(Call call) {
        try { return call.run(); } catch (Exception e) { log.warn("专辑接口请求失败: {}", e.getMessage()); return null; }
    }

    private static boolean blank(String value) { return value == null || value.isBlank() || value.length() > 16384; }

    private static AlbumShelf failed(String status, String message) {
        return new AlbumShelf(status, message, List.of(), List.of(), false, false);
    }
}
