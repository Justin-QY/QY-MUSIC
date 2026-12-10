package com.qymusic.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qymusic.entity.Music;
import com.qymusic.result.Result;
import com.qymusic.vo.SearchMusicResultVO;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 汽水搜索代理。
 *
 * <p>搜索使用火山公开内容检索接口，不需要客户端原生签名。返回的
 * {@code item_id} 会作为汽水歌曲源 ID 交给客户端播放与歌词接口。</p>
 */
@Slf4j
@Service
public class SodaCatalogService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PUBLIC_SEARCH_URL =
            "https://api-vehicle.volcengine.com/v2/search/type";
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .build();

    public Result<SearchMusicResultVO> searchMusic(String keyword, int pageNo, int pageSize) {
        String query = keyword == null ? "" : keyword.trim();
        if (query.isEmpty()) {
            return Result.success(emptyPage());
        }
        try {
            return Result.success(searchPublic(
                    query,
                    Math.max(1, pageNo),
                    Math.max(1, Math.min(pageSize, 30))));
        } catch (Exception error) {
            log.warn("汽水搜索失败: {}", error.getMessage());
            return Result.error(error.getMessage() == null ? "汽水搜索暂时不可用" : error.getMessage());
        }
    }

    private SearchMusicResultVO searchPublic(String keyword, int pageNo, int pageSize)
            throws Exception {
        int offset = (pageNo - 1) * pageSize;
        Request request = new Request.Builder()
                .url(searchUrl(keyword, offset, pageSize))
                .header("Accept", "application/json")
                .header("User-Agent", "QYMusic/1.0.58")
                .get()
                .build();

        String body;
        try (Response response = CLIENT.newCall(request).execute()) {
            body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException("汽水搜索返回 HTTP " + response.code());
            }
        }
        if (body.isBlank()) {
            throw new IllegalStateException("汽水搜索返回空数据，请稍后重试");
        }

        return parsePublicPage(body, offset);
    }

    SearchMusicResultVO parsePublicPage(String body, int offset) throws Exception {
        JsonNode root = MAPPER.readTree(body);
        if (root.path("errno").asInt(0) != 0) {
            throw new IllegalStateException(
                    root.path("msg").asText("汽水公共同步搜索失败"));
        }
        JsonNode data = root.path("data");
        JsonNode list = data.path("list");
        SearchMusicResultVO page = new SearchMusicResultVO();
        List<Music> songs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode item : list) {
            String mediaType = item.path("media_type").asText("");
            if (!mediaType.isEmpty() && !"music".equals(mediaType)) {
                continue;
            }
            Music music = toMusic(item);
            if (music == null || !seen.add(music.getSourceId())) {
                continue;
            }
            songs.add(music);
        }
        page.setData(songs);
        // 公共接口返回 has_more，但不提供准确总数；保留下一页信号供客户端继续加载。
        page.setTotal(offset + songs.size() + (data.path("has_more").asBoolean(false) ? 1 : 0));
        return page;
    }

    private String searchUrl(String keyword, int offset, int count) {
        HttpUrl.Builder builder =
                Objects.requireNonNull(HttpUrl.parse(PUBLIC_SEARCH_URL)).newBuilder();
        builder.addQueryParameter("keyword", keyword);
        builder.addQueryParameter("search_type", "music");
        builder.addQueryParameter("limit", Integer.toString(count));
        builder.addQueryParameter("real_offset", Integer.toString(offset));
        builder.addQueryParameter("search_source", "qishui");
        return builder.build().toString();
    }

    private Music toMusic(JsonNode item) {
        String id = item.path("item_id").asText("").trim();
        String name = item.path("title").asText("").trim();
        long numericId;
        try {
            numericId = Long.parseLong(id);
        } catch (NumberFormatException error) {
            return null;
        }
        if (name.isEmpty()) {
            return null;
        }

        String artist = item.path("author_info").path("name").asText("").trim();
        if (artist.isEmpty()) {
            artist = "未知歌手";
        }
        String cover = secureUrl(item.path("cover_url").asText("").trim());
        long duration = item.path("duration").asLong(0L);
        int durationSeconds = (int) Math.max(0L,
                duration > 1_000L ? duration / 1_000L : duration);

        return new Music()
                .setId(numericId)
                .setSourceId(id)
                .setSource("qs")
                .setName(name)
                .setFullName(name)
                .setArtist(artist)
                .setAlbum(item.path("collection_name").asText(""))
                .setPic(cover)
                .setPic120(cover)
                .setAlbumPic(cover)
                .setDuration(durationSeconds)
                .setHasLossless(false)
                .setHasMv(0);
    }

    private String secureUrl(String value) {
        if (value.isEmpty()) {
            return "";
        }
        if (value.startsWith("//")) {
            return "https:" + value;
        }
        if (value.startsWith("http://")) {
            return "https://" + value.substring(7);
        }
        return value;
    }

    private SearchMusicResultVO emptyPage() {
        SearchMusicResultVO page = new SearchMusicResultVO();
        page.setData(new ArrayList<>());
        page.setTotal(0);
        return page;
    }
}
