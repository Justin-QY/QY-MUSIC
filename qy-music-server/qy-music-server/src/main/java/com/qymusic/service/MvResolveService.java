package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.qymusic.api.KugouClient;
import com.qymusic.api.NetEaseService;
import com.qymusic.api.QqMusicClient;
import com.qymusic.entity.MvInfo;
import com.qymusic.entity.MvVariant;
import com.qymusic.result.Result;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 把三个曲库的 MV 统一解析成浏览器可直接播放的 MP4/MKV 地址。
 */
@Slf4j
@Service
public class MvResolveService {

    @Resource
    private NetEaseService netEaseService;

    @Resource
    private QqMusicClient qqMusicClient;

    @Resource
    private KugouClient kugouClient;

    public Result<MvInfo> resolve(String source, Long musicId, String sourceId, String mvId,
                                  String name, String artist, String cover,
                                  String qqCookie, String kgCookie) {
        String normalizedSource = source == null ? "wy" : source.trim().toLowerCase(Locale.ROOT);
        try {
            return switch (normalizedSource) {
                case "qq" -> resolveQq(sourceId, mvId, name, artist, cover, qqCookie);
                case "kg" -> resolveKugou(sourceId, mvId, name, artist, cover, kgCookie);
                default -> resolveNetease(musicId, mvId, name, artist, cover);
            };
        } catch (Exception error) {
            log.warn("MV 解析失败 source={} musicId={} sourceId={} mvId={} error={}",
                    normalizedSource, musicId, sourceId, mvId, error.getMessage());
            return Result.error("MV 解析失败，请稍后重试");
        }
    }

    private Result<MvInfo> resolveNetease(Long musicId, String mvId, String name,
                                           String artist, String cover) {
        long id = parseLong(mvId);
        if (id <= 0 && musicId != null && musicId > 0) {
            JsonNode detail = netEaseService.songDetail("[" + musicId + "]");
            JsonNode songs = detail == null ? null : detail.path("songs");
            if (songs != null && songs.isArray() && !songs.isEmpty()) {
                id = songs.get(0).path("mv").asLong(0);
            }
        }
        if (id <= 0) {
            return Result.error("当前歌曲没有可用 MV");
        }

        JsonNode root = netEaseService.mvDetail(id);
        JsonNode data = root == null ? null : root.path("data");
        if (data == null || data.isMissingNode() || data.isNull()) {
            return Result.error("网易云暂未返回该 MV");
        }
        List<MvVariant> variants = new ArrayList<>();
        JsonNode brs = data.path("brs");
        if (brs.isObject()) {
            brs.fields().forEachRemaining(entry -> {
                String url = secureUrl(entry.getValue().asText(""));
                if (!url.isBlank()) {
                    long quality = parseLong(entry.getKey());
                    variants.add(new MvVariant()
                            .setLabel(quality > 0 ? quality + "P" : "默认")
                            .setUrl(url)
                            .setFormat("mp4"));
                }
            });
        }
        sortVariants(variants);
        if (variants.isEmpty()) {
            return Result.error("该 MV 当前受版权或会员限制");
        }
        long durationMs = data.path("duration").asLong(0);
        MvInfo info = new MvInfo()
                .setSource("wy")
                .setMvId(String.valueOf(id))
                .setTitle(firstNonBlank(name, data.path("name").asText("")))
                .setArtist(firstNonBlank(artist, data.path("artistName").asText("")))
                .setCover(firstNonBlank(secureUrl(data.path("cover").asText("")), cover))
                .setDuration(durationMs > 0 ? (int) Math.round(durationMs / 1000.0) : 0)
                .setVariants(variants);
        return Result.success(info);
    }

    /**
     * QQ 音乐海外/机房网络会返回空 MV 地址。QQ MV 的 vid 同时属于腾讯视频，
     * 改用腾讯视频公共接口取得同一视频的 HTTPS MP4 地址。
     */
    private void addTencentVideoVariants(String vid, List<MvVariant> variants) {
        Set<String> resolutions = new HashSet<>();
        for (String definition : new String[]{"uhd", "fhd", "shd", "hd", "sd"}) {
            JsonNode video = qqMusicClient.mvVideoInfo(vid, definition);
            if (video == null || video.isMissingNode()) {
                continue;
            }
            int height = video.path("vh").asInt(0);
            String label = height > 0 ? height + "P" : definition.toUpperCase(Locale.ROOT);
            if (!resolutions.add(label)) {
                continue;
            }
            String fileName = video.path("fn").asText("");
            String vkey = video.path("fvkey").asText("");
            if (fileName.isBlank() || vkey.isBlank()) {
                continue;
            }
            variants.add(new MvVariant()
                    .setLabel(label)
                    .setUrl("https://omex.tc.qq.com/" + fileName + "?vkey=" + vkey)
                    .setFormat("mp4")
                    .setSize(video.path("fs").asLong(0)));
        }
    }

    private Result<MvInfo> resolveQq(String sourceId, String mvId, String name,
                                     String artist, String cover, String cookie) {
        String vid = mvId == null ? "" : mvId.trim();
        JsonNode song = null;
        if (vid.isBlank() && sourceId != null && !sourceId.isBlank()) {
            song = qqMusicClient.songByMidWeb(sourceId);
            vid = song == null ? "" : song.path("mv").path("vid").asText("");
        }
        if (vid.isBlank()) {
            JsonNode search = qqMusicClient.mvSearch(
                    (name == null ? "" : name) + " " + (artist == null ? "" : artist), 1, 10);
            JsonNode list = search == null ? null : search.path("body").path("mv").path("list");
            if (list != null && list.isArray()) {
                JsonNode best = bestQqMv(list, name, artist);
                if (best != null) {
                    vid = best.path("v_id").asText("");
                }
            }
        }
        if (vid.isBlank()) {
            return Result.error("当前歌曲没有可用 MV");
        }

        JsonNode result = qqMusicClient.mvUrls(vid, cookie);
        if (result == null || result.isMissingNode()) {
            return Result.error("QQ 音乐暂未返回该 MV");
        }
        List<MvVariant> variants = new ArrayList<>();
        JsonNode mp4 = result.path("mp4");
        if (mp4.isArray()) {
            for (JsonNode item : mp4) {
                if (item.path("code").asInt(-1) != 0) {
                    continue;
                }
                String url = firstHttpsUrl(item.path("freeflow_url"));
                if (url.isBlank()) {
                    url = firstHttpsUrl(item.path("comm_url"));
                }
                if (url.isBlank()) {
                    continue;
                }
                int fileType = item.path("filetype").asInt(0);
                String label = switch (fileType) {
                    case 30 -> "720P";
                    case 20 -> "480P";
                    case 10 -> "240P";
                    default -> fileType > 0 ? fileType + "P" : "默认";
                };
                variants.add(new MvVariant()
                        .setLabel(label)
                        .setUrl(url)
                        .setFormat("mp4")
                        .setSize(item.path("fileSize").asLong(0)));
            }
        }
        sortVariants(variants);
        if (variants.isEmpty()) {
            addTencentVideoVariants(vid, variants);
            if (variants.isEmpty()) {
                return Result.error("该 MV 当前受版权或会员限制");
            }
        }
        MvInfo info = new MvInfo()
                .setSource("qq")
                .setMvId(vid)
                .setTitle(firstNonBlank(name,
                        song == null ? "" : song.path("title").asText("")))
                .setArtist(firstNonBlank(artist,
                        song == null ? "" : song.path("singer").path(0).path("name").asText("")))
                .setCover(cover)
                .setDuration(song == null ? 0 : song.path("interval").asInt(0))
                .setVariants(variants);
        return Result.success(info);
    }

    private JsonNode bestQqMv(JsonNode list, String name, String artist) {
        JsonNode best = null;
        int bestScore = Integer.MIN_VALUE;
        for (JsonNode item : list) {
            int score = matchScore(item.path("mv_name").asText(""),
                    item.path("singer_name").asText(""), name, artist);
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return bestScore >= 0 ? best : null;
    }

    private Result<MvInfo> resolveKugou(String sourceId, String mvId, String name,
                                       String artist, String cover, String cookie) {
        String hash = mvId == null ? "" : mvId.trim().toLowerCase(Locale.ROOT);
        JsonNode selected = null;
        if (!hash.matches("[0-9a-f]{32}")) {
            JsonNode root = kugouClient.mvSearch(
                    (name == null ? "" : name) + " " + (artist == null ? "" : artist), 1, 10);
            JsonNode list = root == null ? null : root.path("data").path("lists");
            if (list != null && list.isArray()) {
                int bestScore = Integer.MIN_VALUE;
                for (JsonNode item : list) {
                    int score = matchScore(item.path("MvName").asText(""),
                            item.path("SingerName").asText(""), name, artist);
                    if (score > bestScore) {
                        bestScore = score;
                        selected = item;
                        hash = item.path("MvHash").asText("").toLowerCase(Locale.ROOT);
                    }
                }
                if (bestScore < 0) {
                    selected = null;
                    hash = "";
                }
            }
        }
        if (!hash.matches("[0-9a-f]{32}")) {
            return Result.error("当前歌曲没有可用 MV");
        }
        JsonNode result = kugouClient.mvUrl(hash);
        String url = result == null ? "" : result.path("url").asText("");
        if (url.isBlank()) {
            return Result.error("酷狗暂未返回该 MV");
        }
        String label = selected == null ? "默认"
                : firstNonBlank(selected.path("MvHashMark").asText(""), "默认");
        MvVariant variant = new MvVariant()
                .setLabel(label)
                .setUrl(url)
                .setFormat(extension(url, "mkv"))
                .setSize(result.path("fileSize").asLong(0));
        MvInfo info = new MvInfo()
                .setSource("kg")
                .setMvId(hash)
                .setTitle(firstNonBlank(name,
                        selected == null ? "" : selected.path("MvName").asText("")))
                .setArtist(firstNonBlank(artist,
                        selected == null ? "" : selected.path("SingerName").asText("")))
                .setCover(cover)
                .setDuration(selected == null ? 0 : selected.path("Duration").asInt(0))
                .setVariants(List.of(variant));
        return Result.success(info);
    }

    private int matchScore(String candidateName, String candidateArtist,
                           String requestedName, String requestedArtist) {
        String cn = normalize(candidateName);
        String ca = normalize(candidateArtist);
        String rn = normalize(requestedName);
        String ra = normalize(requestedArtist);
        int score = 0;
        if (!rn.isBlank() && cn.equals(rn)) {
            score += 100;
        } else if (!rn.isBlank() && (cn.contains(rn) || rn.contains(cn))) {
            score += 60;
        } else {
            score -= 40;
        }
        if (!ra.isBlank() && (ca.contains(ra) || ra.contains(ca))) {
            score += 50;
        } else if (!ra.isBlank() && !ca.isBlank()) {
            score -= 20;
        }
        return score;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s·._()（）\\[\\]【】-]", "");
    }

    private static void sortVariants(List<MvVariant> variants) {
        variants.sort(Comparator.comparingInt((MvVariant item) -> quality(item.getLabel()))
                .thenComparing(item -> item.getSize() == null ? 0L : item.getSize())
                .reversed());
    }

    private static int quality(String label) {
        if (label == null) {
            return 0;
        }
        String digits = label.replaceAll("\\D", "");
        try {
            return digits.isBlank() ? 0 : Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String firstHttpsUrl(JsonNode urls) {
        if (urls == null || !urls.isArray()) {
            return "";
        }
        String fallback = "";
        for (JsonNode node : urls) {
            String value = node.asText("").trim();
            if (value.startsWith("https://")) {
                return value;
            }
            if (fallback.isBlank() && value.startsWith("http://")) {
                fallback = value;
            }
        }
        return fallback;
    }

    private static String secureUrl(String value) {
        if (value == null) {
            return "";
        }
        return value.startsWith("http://") ? "https://" + value.substring(7) : value;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value == null ? "" : value.replaceAll("\\D", ""));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String extension(String url, String fallback) {
        try {
            String path = URI.create(url).getPath();
            int dot = path.lastIndexOf('.');
            return dot >= 0 ? path.substring(dot + 1).toLowerCase(Locale.ROOT) : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
