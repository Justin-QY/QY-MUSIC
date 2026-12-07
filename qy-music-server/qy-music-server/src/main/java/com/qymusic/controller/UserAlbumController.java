package com.qymusic.controller;

import com.qymusic.result.Result;
import com.qymusic.service.UserAlbumService;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

/** 平台账号的收藏 / 已购专辑。Cookie 只放在 POST body 中，避免进入访问日志和 URL。 */
@RestController
public class UserAlbumController {
    @Resource private UserAlbumService albums;

    public record AlbumRequest(String cookie, long userId) {}

    @PostMapping("/{platform}/user/albums")
    public Result<UserAlbumService.AlbumShelf> albums(@PathVariable String platform, @RequestBody AlbumRequest request,
                                                      HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return switch (platform) {
            case "netease" -> Result.success(albums.netease(request.cookie(), request.userId()));
            case "qq" -> Result.success(albums.qq(request.cookie(), request.userId()));
            case "kugou" -> Result.success(albums.kugou(request.cookie(), request.userId()));
            default -> Result.error("不支持的平台");
        };
    }

    @GetMapping("/album/detail")
    public Result<UserAlbumService.AlbumDetail> detail(@RequestParam String platform, @RequestParam String id) {
        try {
            return Result.success(albums.detail(platform, id));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Result.error(e.getMessage());
        }
    }
}
