package com.qymusic.service;

import com.qymusic.entity.Music;
import com.qymusic.vo.SearchMusicResultVO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SodaCatalogServiceTest {

    private final SodaCatalogService service = new SodaCatalogService();

    @Test
    void parsesPublicSearchWithoutNativeSigner() throws Exception {
        String body = """
                {
                  "data": {
                    "has_more": true,
                    "list": [
                      {
                        "item_id": "7706108032708036627",
                        "title": "发如雪",
                        "media_type": "music",
                        "author_info": {"name": "周杰伦"},
                        "collection_name": "十一月的萧邦",
                        "cover_url": "//p3-luna.douyinpic.com/cover.jpeg",
                        "duration": 292
                      },
                      {
                        "item_id": "7706108032708036627",
                        "title": "重复项",
                        "media_type": "music"
                      },
                      {
                        "item_id": "video-id",
                        "title": "非歌曲",
                        "media_type": "video"
                      }
                    ]
                  },
                  "errno": 0,
                  "msg": "success"
                }
                """;

        SearchMusicResultVO page = service.parsePublicPage(body, 20);

        assertEquals(22, page.getTotal());
        assertEquals(1, page.getData().size());
        Music music = page.getData().get(0);
        assertEquals("qs", music.getSource());
        assertEquals("7706108032708036627", music.getSourceId());
        assertEquals("发如雪", music.getName());
        assertEquals("周杰伦", music.getArtist());
        assertEquals("十一月的萧邦", music.getAlbum());
        assertEquals(292, music.getDuration());
        assertEquals("https://p3-luna.douyinpic.com/cover.jpeg", music.getPic());
        assertFalse(music.getSourceId().startsWith("video"));
    }

    @Test
    void reportsPublicSearchFailure() {
        assertThrows(
                IllegalStateException.class,
                () -> service.parsePublicPage(
                        "{\"errno\":500,\"msg\":\"upstream failed\",\"data\":{\"list\":[]}}",
                        0));
    }
}
