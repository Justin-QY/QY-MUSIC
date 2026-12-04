package com.qymusic.controller.qq;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.qymusic.entity.Music;
import com.qymusic.entity.PlayList;
import com.qymusic.result.Result;
import com.qymusic.service.QqUserService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/qq/user")
@Tag(name = "QQ音乐账号")
public class QqUserController {

    @Resource
    private QqUserService qqUserService;

    @Operation(summary = "QQ 账号信息")
    @GetMapping("/account")
    public Result<Map<String, Object>> account(@RequestParam String cookie) {
        return qqUserService.account(cookie);
    }

    @Operation(summary = "QQ 收藏歌单")
    @GetMapping("/playlists")
    public Result<List<PlayList>> playlists(@RequestParam String cookie) {
        return qqUserService.playlists(cookie);
    }

    @Operation(summary = "QQ 我喜欢的音乐")
    @GetMapping("/liked")
    public Result<List<Music>> liked(@RequestParam String cookie,
                                     @RequestParam(defaultValue = "30") int limit) {
        return qqUserService.liked(cookie, limit);
    }

    @Operation(summary = "QQ 每日推荐歌曲（系统推荐）")
    @GetMapping("/recommend/songs")
    public Result<List<Music>> recommendSongs(@RequestParam String cookie,
                                              @RequestParam(defaultValue = "20") int limit) {
        return qqUserService.recommendSongs(cookie, limit);
    }

    @Operation(summary = "QQ 推荐歌单（系统推荐）")
    @GetMapping("/recommend/playlists")
    public Result<List<PlayList>> recommendPlaylists(@RequestParam String cookie,
                                                     @RequestParam(defaultValue = "6") int limit) {
        return qqUserService.recommendPlaylists(cookie, limit);
    }
}
