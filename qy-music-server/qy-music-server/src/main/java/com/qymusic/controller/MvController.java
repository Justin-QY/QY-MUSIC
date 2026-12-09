package com.qymusic.controller;

import com.qymusic.entity.MvInfo;
import com.qymusic.result.Result;
import com.qymusic.service.MvResolveService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/mv")
@Tag(name = "MV")
public class MvController {

    @Resource
    private MvResolveService mvResolveService;

    @GetMapping("/info")
    @Operation(summary = "解析当前歌曲的 MV")
    public Result<MvInfo> info(
            @RequestParam(defaultValue = "wy") String source,
            @RequestParam(required = false) Long musicId,
            @RequestParam(required = false) String sourceId,
            @RequestParam(required = false) String mvId,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String artist,
            @RequestParam(required = false) String cover,
            @RequestParam(required = false) String qqCookie,
            @RequestParam(required = false) String kgCookie) {
        return mvResolveService.resolve(source, musicId, sourceId, mvId,
                name, artist, cover, qqCookie, kgCookie);
    }
}
