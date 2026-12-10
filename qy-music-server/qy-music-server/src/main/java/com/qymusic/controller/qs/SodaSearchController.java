package com.qymusic.controller.qs;

import com.qymusic.annotation.RateLimit;
import com.qymusic.enums.RateLimitType;
import com.qymusic.result.Result;
import com.qymusic.service.SodaCatalogService;
import com.qymusic.vo.SearchMusicResultVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 汽水音乐搜索。
 *
 * <p>服务端通过火山公开内容检索接口查询汽水曲目，客户端只请求本服务的稳定代理接口，
 * 不直接依赖会返回空响应的未签名 PC 搜索端点。</p>
 */
@RestController
@RequestMapping("/qs/search")
@Tag(name = "搜索（汽水音乐）")
public class SodaSearchController {

    @Resource
    private SodaCatalogService sodaCatalogService;

    @Operation(summary = "搜索歌曲（汽水音乐）")
    @GetMapping
    @RateLimit(time = 60, count = 60, limitType = RateLimitType.IP)
    public Result<SearchMusicResultVO> searchMusic(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String key,
            @RequestParam(defaultValue = "1") int pageNo,
            @RequestParam(defaultValue = "20") int pageSize) {
        return sodaCatalogService.searchMusic(
                keyword == null || keyword.isBlank() ? key : keyword,
                pageNo,
                pageSize);
    }
}
