package com.qymusic.service;

import com.qymusic.entity.Music;
import com.qymusic.entity.PlayList;
import java.util.List;

/** 客户端首页的稳定结构；不转发第三方跳转 URL、广告或账号凭据。 */
public record NeteaseHomeFeed(long userId, String status, String message, List<Section> sections) {
    public record Section(String id, String title, String kind,
                          List<Music> songs, List<PlayList> playlists) {
        static Section songs(String id, String title, List<Music> songs) {
            return new Section(id, title, "songs", songs, List.of());
        }
        static Section playlists(String id, String title, List<PlayList> playlists) {
            return new Section(id, title, "playlists", List.of(), playlists);
        }
    }
}
