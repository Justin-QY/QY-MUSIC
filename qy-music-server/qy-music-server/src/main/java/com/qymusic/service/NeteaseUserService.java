package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import com.qymusic.api.NetEaseService;
import com.qymusic.entity.Artist;
import com.qymusic.entity.Music;
import com.qymusic.entity.PlayList;
import com.qymusic.result.Result;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网易云登录用户数据：账号信息、收藏歌单、收藏歌手、我喜欢的音乐。
 *
 * <p>Cookie 由客户端登录后本地保存，每次请求随参数传入，服务端不落地保存。</p>
 */
@Slf4j
@Service
public class NeteaseUserService {

    @Resource
    private NetEaseService netEaseService;

    @Resource
    private NeteaseCatalogService catalogService;

    /**
     * 当前账号信息
     */
    public Result<Map<String, Object>> account(String cookie) {
        if (!StringUtils.hasText(cookie)) {
            return Result.error("请先登录网易云账号");
        }
        try {
            JsonNode root = netEaseService.account(cookie);
            JsonNode profile = root == null ? null : root.path("profile");
            if (profile == null || profile.isMissingNode() || profile.isNull()) {
                return Result.error("登录已失效，请重新登录");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("userId", profile.path("userId").asLong(0));
            data.put("nickname", profile.path("nickname").asText(""));
            data.put("avatarUrl", profile.path("avatarUrl").asText(""));
            data.put("signature", profile.path("signature").asText(""));
            return Result.success(data);
        } catch (Exception e) {
            log.warn("获取网易云账号失败: {}", e.getMessage());
            return Result.error("登录已失效，请重新登录");
        }
    }

    /**
     * 收藏的歌单
     */
    public Result<List<PlayList>> playlists(String cookie, long uid) {
        if (!StringUtils.hasText(cookie) || uid <= 0) {
            return Result.error("请先登录网易云账号");
        }
        try {
            JsonNode root = netEaseService.userPlaylists(cookie, uid, 1000, 0);
            JsonNode array = root == null ? null : root.path("playlist");
            List<PlayList> list = new ArrayList<>();
            if (array != null && array.isArray()) {
                for (JsonNode node : array) {
                    list.add(toPlayList(node));
                }
            }
            return Result.success(list);
        } catch (Exception e) {
            log.warn("获取收藏歌单失败: {}", e.getMessage());
            return Result.error("获取歌单失败，请稍后重试");
        }
    }

    /**
     * 收藏的歌手
     */
    public Result<List<Artist>> artists(String cookie) {
        if (!StringUtils.hasText(cookie)) {
            return Result.error("请先登录网易云账号");
        }
        try {
            JsonNode root = netEaseService.artistSublist(cookie, csrfToken(cookie), 1000, 0, true);
            int code = root == null ? -1 : root.path("code").asInt(200);
            if (code != 200) {
                log.warn("获取收藏歌手失败 code={}", code);
                return Result.error("登录已失效，请重新登录网易云");
            }
            JsonNode array = root.path("data");
            List<Artist> list = new ArrayList<>();
            if (array != null && array.isArray()) {
                for (JsonNode node : array) {
                    list.add(toArtist(node));
                }
            }
            return Result.success(list);
        } catch (Exception e) {
            log.warn("获取收藏歌手失败: {}", e.getMessage());
            return Result.error("获取歌手失败，请稍后重试");
        }
    }

    /**
     * 我喜欢的音乐（分页）
     */
    public Result<List<Music>> liked(String cookie, long uid, int pageNo, int pageSize) {
        if (!StringUtils.hasText(cookie) || uid <= 0) {
            return Result.error("请先登录网易云账号");
        }
        try {
            JsonNode root = netEaseService.likedIds(cookie, csrfToken(cookie), uid);
            int code = root == null ? -1 : root.path("code").asInt(200);
            if (code != 200) {
                log.warn("获取喜欢的音乐失败 code={}", code);
                return Result.error("登录已失效，请重新登录网易云");
            }
            JsonNode idsNode = root.path("ids");
            if (idsNode == null || !idsNode.isArray()) {
                return Result.success(List.of());
            }
            List<Long> all = new ArrayList<>();
            for (JsonNode id : idsNode) {
                all.add(id.asLong(0));
            }
            int from = Math.max(0, (pageNo - 1) * pageSize);
            int to = Math.min(all.size(), from + pageSize);
            if (from >= to) {
                return Result.success(List.of());
            }
            return Result.success(catalogService.songsByIds(all.subList(from, to)));
        } catch (Exception e) {
            log.warn("获取喜欢的音乐失败: {}", e.getMessage());
            return Result.error("获取喜欢的音乐失败，请稍后重试");
        }
    }

    /**
     * 账号每日推荐歌曲（首页「我的云端」使用）
     */
    public Result<List<Music>> recommendSongs(String cookie) {
        if (!StringUtils.hasText(cookie)) {
            return Result.error("请先登录网易云账号");
        }
        try {
            JsonNode root = netEaseService.recommendSongs(cookie);
            int code = root == null ? -1 : root.path("code").asInt(200);
            if (code != 200) {
                log.warn("获取每日推荐歌曲失败 code={}", code);
                return Result.error("登录已失效，请重新登录网易云");
            }
            JsonNode daily = root.path("data").path("dailySongs");
            List<Long> ids = new ArrayList<>();
            if (daily.isArray()) {
                for (JsonNode song : daily) {
                    long id = song.path("id").asLong(0);
                    if (id > 0) {
                        ids.add(id);
                    }
                }
            }
            List<Music> songs = catalogService.songsByIds(ids);
            log.info("每日推荐歌曲 {} 首，详情返回 {} 首", ids.size(), songs.size());
            return Result.success(songs);
        } catch (Exception e) {
            log.warn("获取每日推荐歌曲失败: {}", e.getMessage());
            return Result.error("获取每日推荐失败，请稍后重试");
        }
    }

    /**
     * 账号每日推荐歌单（首页「我的云端」使用）
     */
    public Result<List<PlayList>> recommendPlaylists(String cookie) {
        if (!StringUtils.hasText(cookie)) {
            return Result.error("请先登录网易云账号");
        }
        try {
            // 账号每日推荐接口偶尔会返回 301（登录态风控 / 海外 IP 限制），
            // 这时回退到公开推荐歌单，保证首页至少能展示内容。
            JsonNode root = netEaseService.recommendPlaylists(cookie, csrfToken(cookie));
            int code = root == null ? -1 : root.path("code").asInt(200);
            if (code != 200) {
                log.warn("获取每日推荐歌单失败 code={}，回退到公开推荐歌单", code);
                root = netEaseService.personalizedPlaylists(9);
                code = root == null ? -1 : root.path("code").asInt(200);
                if (code != 200) {
                    log.warn("获取公开推荐歌单失败 code={}", code);
                    return Result.error("获取每日推荐失败，请稍后重试");
                }
            }
            // 账号接口的数组字段是 recommend，公开接口是 result
            JsonNode array = root.path("recommend");
            if (!array.isArray()) {
                array = root.path("result");
            }
            List<PlayList> list = new ArrayList<>();
            if (array.isArray()) {
                for (JsonNode node : array) {
                    PlayList playlist = toPlayList(node);
                    if (!StringUtils.hasText(playlist.getImg())) {
                        String cover = node.path("picUrl").asText("");
                        playlist.setImg(cover);
                        playlist.setImg700(cover);
                    }
                    if (playlist.getTotal() == null || playlist.getTotal() == 0) {
                        playlist.setTotal(node.path("trackCount").asInt(0));
                    }
                    list.add(playlist);
                }
            }
            log.info("推荐歌单返回 {} 个", list.size());
            return Result.success(list);
        } catch (Exception e) {
            log.warn("获取每日推荐歌单失败: {}", e.getMessage());
            return Result.error("获取每日推荐失败，请稍后重试");
        }
    }

    /** 从 Cookie 中取 __csrf，网易云私有接口要求 body 里的 csrf_token 与之一致 */
    private String csrfToken(String cookie) {
        if (cookie == null) {
            return "";
        }
        for (String part : cookie.split(";")) {
            int index = part.indexOf('=');
            if (index > 0 && "__csrf".equals(part.substring(0, index).trim())) {
                return part.substring(index + 1).trim();
            }
        }
        return "";
    }

    private PlayList toPlayList(JsonNode node) {
        PlayList playlist = new PlayList();
        playlist.setId(node.path("id").asLong(0));
        playlist.setName(node.path("name").asText(""));
        String cover = node.path("coverImgUrl").asText("");
        if (!StringUtils.hasText(cover)) {
            cover = node.path("picUrl").asText("");
        }
        playlist.setImg(cover);
        playlist.setImg700(cover);
        playlist.setTotal(node.path("trackCount").asInt(0));
        // 每日推荐歌单接口的字段是小写 playcount，收藏歌单接口是 playCount
        long playCount = node.path("playCount").asLong(0);
        if (playCount == 0) {
            playCount = node.path("playcount").asLong(0);
        }
        playlist.setListencnt(playCount);
        playlist.setUname(node.path("creator").path("nickname").asText(""));
        String desc = node.path("description").asText("");
        if (!StringUtils.hasText(desc)) {
            desc = node.path("copywriter").asText("");
        }
        playlist.setDesc(desc);
        playlist.setTag("");
        return playlist;
    }

    private Artist toArtist(JsonNode node) {
        Artist artist = new Artist();
        long id = node.path("id").asLong(0);
        artist.setId((int) Math.min(id, Integer.MAX_VALUE));
        artist.setName(node.path("name").asText(""));
        String pic = node.path("picUrl").asText("");
        artist.setPic(pic);
        artist.setPic120(pic);
        artist.setPic300(pic);
        artist.setAlbumNum(node.path("albumSize").asInt(0));
        artist.setMusicNum(node.path("musicSize").asInt(0));
        artist.setArtistFans(node.path("fansCount").asInt(0));
        return artist;
    }
}
